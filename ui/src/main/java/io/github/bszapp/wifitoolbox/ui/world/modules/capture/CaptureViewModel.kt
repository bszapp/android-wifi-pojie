package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.github.bszapp.wifitoolbox.contract.AppControllerProvider
import io.github.bszapp.wifitoolbox.contract.wifilist.*
import io.github.bszapp.wifitoolbox.ui.model.MonitorHandshakeUiState
import io.github.bszapp.wifitoolbox.ui.model.MonitorHandshakeTestUiState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** ViewModel 只记录筛选、可见窗口及导航准备；通信索引由 App 常驻同步器持有。 */
class CaptureViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    data class Filters(val accessPoint: String = "", val device: String = "", val keyword: String = "",
        val protocols: Set<String> = emptySet(), val contentKinds: Set<String> = emptySet(), val statusGroups: Set<Int> = emptySet())
    data class Display(val session: Long? = null, val count: Int = 0, val rows: Map<Int, MonitorCommunicationRecord> = emptyMap(),
        val error: String? = null, val viewed: Set<String> = emptySet(),
        val available: MonitorCommunicationAvailability = MonitorCommunicationAvailability())
    data class Opening(val operationId: Long, val session: Long, val recordId: String, val bytes: Long = 0,
        val total: Long = 0, val snapshotId: String? = null)

    private val controller by lazy { AppControllerProvider.get().wifiList }
    fun legacyModeState() = controller.modeState
    private val worldController = AppControllerProvider.get().world
    private var owner: String? = null
    private var module: Long = 0
    private var worldClient: CaptureClient? = null
    private var updates: Job? = null
    private val capture = MutableStateFlow<io.github.bszapp.wifitoolbox.contract.world.modules.capture.WorldCaptureState?>(null)
    val worldCapture = capture.asStateFlow()
    private val mutableFilters = MutableStateFlow(Filters(saved["ap"] ?: "", saved["device"] ?: "",
        saved["keyword"] ?: "", saved.get<ArrayList<String>>("protocols")?.toSet() ?: saved.get<String>("type")?.let(::setOf).orEmpty(),
        saved.get<ArrayList<String>>("contents")?.toSet().orEmpty(), saved.get<ArrayList<Int>>("statuses")?.toSet().orEmpty()))
    val filters = mutableFilters.asStateFlow()
    private val mutable = MutableStateFlow(Display())
    val state = mutable.asStateFlow()
    private val mutableOpening = MutableStateFlow<Opening?>(null)
    val opening = mutableOpening.asStateFlow()
    private var openingJob: Job? = null
    private val window = MutableStateFlow(0 to 32)

    private fun startUpdates() {
        val world = owner
        updates = viewModelScope.launch {
            if (world != null) {
                combine(filters, window) { filter, visible -> filter to visible }.collectLatest { (filter, visible) ->
                    while (isActive) {
                        try {
                            refreshWindow(filter, visible)
                            capture.value = requireNotNull(worldClient).state()
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "读取失败") } }
                        delay(750)
                    }
                }
                return@launch
            }
            combine(filters, window, controller.monitorCommunicationUpdates,
                legacyModeState().map { it?.monitorStatistics?.sessionGeneration }.distinctUntilChanged()) { filter, visible, _, _ ->
                filter to visible
            }.collectLatest { (filter, visible) ->
                try { refreshWindow(filter, visible) }
                catch (error: CancellationException) { throw error }
                catch (error: Throwable) { mutable.update { it.copy(error = error.message ?: "读取失败") } }
            }
        }
    }

    private suspend fun refreshWindow(filter: Filters = filters.value, visible: Pair<Int, Int> = window.value) {
        val query = MonitorCommunicationQuery(filter.accessPoint, filter.device, filter.keyword,
            filter.protocols, filter.contentKinds, filter.statusGroups)
        val value = owner?.let { requireNotNull(worldClient).window(query, visible.first, visible.second) }
            ?: controller.monitorCommunicationWindow(query, visible.first, visible.second)
        mutable.value = Display(value.session, value.count, value.rows, viewed = value.viewed, available = value.available)
    }

    fun open(bssid: String, deviceMac: String, world: String?, instance: Long) {
        if (updates == null || world != owner || module != instance) {
            updates?.cancel()
            owner = world
            module = instance
            worldClient = world?.let {
                CaptureClient(worldController, it, instance, getApplication())
            }
            startUpdates()
        }
        if (saved.get<Boolean>("initialized") == true) return
        saved["initialized"] = true
        updateFilters(filters.value.copy(accessPoint = bssid, device = deviceMac))
    }
    fun updateFilters(value: Filters) {
        mutableFilters.value = value
        saved["ap"] = value.accessPoint; saved["device"] = value.device; saved["keyword"] = value.keyword
        saved["protocols"] = ArrayList(value.protocols); saved["contents"] = ArrayList(value.contentKinds)
        saved["statuses"] = ArrayList(value.statusGroups)
    }
    fun visibleWindow(first: Int, last: Int) {
        window.value = first.coerceAtLeast(0) to last.coerceAtLeast(first.coerceAtLeast(0))
    }
    fun prepareDetail(record: MonitorCommunicationRecord) {
        val session = state.value.session ?: return
        cancelOpening()
        val operationId = SystemClock.elapsedRealtimeNanos()
        mutableOpening.value = Opening(operationId, session, record.id)
        openingJob = viewModelScope.launch {
            var token: String? = null
            try {
                val progress: (Long, Long) -> Unit = { bytes, total ->
                    mutableOpening.update { current ->
                        if (current?.operationId == operationId) current.copy(bytes = bytes, total = total) else current
                    }
                }
                token = owner?.let { requireNotNull(worldClient).prepareDetail(session, record, progress) }
                    ?: controller.prepareMonitorCommunicationDetail(session, record.bssid, record.deviceMac, record.id, progress)
                ensureActive()
                mutableOpening.update { current ->
                    if (current?.operationId == operationId) current.copy(snapshotId = token) else current
                }
            } catch (error: CancellationException) {
                token?.let(::releaseToken)
                throw error
            } catch (error: Throwable) {
                token?.let(::releaseToken)
                ensureActive()
                if (mutableOpening.value?.operationId == operationId) {
                    mutableOpening.value = null
                    mutable.update { it.copy(error = error.message ?: "获取完整详情失败") }
                }
            }
        }
    }
    fun takePreparedDetail(): String? {
        val value = opening.value ?: return null
        val token = value.snapshotId ?: return null
        mutableOpening.value = null
        viewModelScope.launch {
            if (owner == null) controller.markMonitorCommunicationViewed(value.session, value.recordId)
            refreshWindow()
        }
        return token
    }
    fun cancelOpening() {
        openingJob?.cancel(); openingJob = null
        mutableOpening.value?.snapshotId?.let(::releaseToken)
        mutableOpening.value = null
    }
    private fun releaseToken(token: String) {
        if (owner != null) requireNotNull(worldClient).releaseDetail(token)
        else controller.releasePreparedMonitorCommunication(token)
    }
    private fun command(action: io.github.bszapp.wifitoolbox.contract.world.WorldAction, argument: String = "") {
        val world = owner ?: return
        viewModelScope.launch {
            try { worldController.action(world, module, action, argument) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "操作失败") } }
        }
    }
    fun clearNonHandshakeData() {
        if (owner == null) controller.clearMonitorCapture(true)
        else command(io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearNonHandshakeAction)
    }
    fun interruptClear(operationId: Long) {
        if (owner == null) controller.interruptMonitorClear(operationId)
        else command(io.github.bszapp.wifitoolbox.contract.world.modules.capture.InterruptClearAction, operationId.toString())
    }
    override fun onCleared() { cancelOpening(); super.onCleared() }
}

/** 页面只读已完整预取的 App 磁盘快照；正文显示仍使用有界本地窗口。 */
class CaptureDetailViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    data class Display(val record: MonitorCommunicationRecord? = null, val totalBytes: Long = 0,
        val chunks: Map<Int, ByteArray> = emptyMap(), val error: String? = null, val exporting: Boolean = false,
        val lines: Map<Int, Long> = emptyMap())
    private val world = AppControllerProvider.get().world
    private var worldId: String? = null
    private var moduleId = 0L
    private fun worldClient(owner: String) = CaptureClient(world, owner, moduleId, getApplication())
    private val controller by lazy { AppControllerProvider.get().wifiList }
    private var legacyHandshakeActions: MonitorHandshakeUiState? = null
    fun legacySavedWifiList() = controller.savedWifiList
    fun legacyHandshakeActions() = legacyHandshakeActions
        ?: MonitorHandshakeUiState(controller, viewModelScope).also { legacyHandshakeActions = it }
    private val mutableWorldHandshakeTest = MutableStateFlow(MonitorHandshakeTestUiState())
    val worldHandshakeTest = mutableWorldHandshakeTest.asStateFlow()
    fun legacyPcapExports() = controller.monitorPcapExports
    private val exportRequests = mutableSetOf<String>()
    fun exportHandshake(record: MonitorCommunicationRecord): String = controller.exportMonitorHandshakePcap(
        record.bssid, record.deviceMac, requireNotNull(record.handshake).id,
    ).also { exportRequests.add(it) }
    fun ownsExport(requestId: String) = exportRequests.remove(requestId)
    fun savePcap(path: String, uri: Uri?) {
        if (uri == null) controller.releaseMonitorPcapExport(path) else controller.saveMonitorPcapExport(path, uri)
    }
    fun usesWorldCapture() = worldId != null

    suspend fun worldSavedNetworks() = if (worldId == null) emptyList() else try {
        worldClient(requireNotNull(worldId)).savedNetworks()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        mutable.update { it.copy(error = failure.message ?: "读取已保存网络失败") }
        emptyList()
    }

    fun clearHandshakeTest() {
        if (worldId == null) legacyHandshakeActions().clear()
        else mutableWorldHandshakeTest.value = MonitorHandshakeTestUiState()
    }

    fun testHandshake(record: MonitorCommunicationRecord, password: String) {
        val handshake = requireNotNull(record.handshake)
        val owner = worldId
        if (owner == null) {
            legacyHandshakeActions().test(record.bssid, record.deviceMac, handshake.id, password)
            return
        }
        val requestId = java.util.UUID.randomUUID().toString()
        mutableWorldHandshakeTest.value = MonitorHandshakeTestUiState(requestId = requestId)
        viewModelScope.launch {
            val outcome = try {
                worldClient(owner).testHandshake(handshake, password)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update { it.copy(error = failure.message ?: "校验握手包失败") }
                MonitorHandshakeTestOutcome.FAILED
            }
            if (mutableWorldHandshakeTest.value.requestId == requestId) {
                mutableWorldHandshakeTest.value = MonitorHandshakeTestUiState(outcome = outcome)
            }
        }
    }

    fun saveHc22000(content: String, uri: Uri?) {
        if (uri == null) return
        val owner = worldId
        if (owner == null) controller.saveMonitorHc22000(content, uri)
        else viewModelScope.launch {
            try {
                worldClient(owner).saveHc22000(content, uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update { it.copy(error = failure.message ?: "保存HC22000失败") }
            }
        }
    }
    private val mutable = MutableStateFlow(Display())
    val state = mutable.asStateFlow()
    private val mutableChannel = MutableStateFlow(saved.get<String>("channel")?.let(MonitorCommunicationChannel::valueOf) ?: MonitorCommunicationChannel.DETAIL)
    val channel = mutableChannel.asStateFlow()
    private var target: String? = null
    private var worker: Job? = null
    private val window = MutableStateFlow(0 to 0)
    val pendingExport: MonitorCommunicationChannel? get() = saved.get<String>("export")?.let(MonitorCommunicationChannel::valueOf)

    fun exportWorldPcap(record: MonitorCommunicationRecord, uri: Uri?) {
        val id = worldId ?: return
        if (uri == null) return
        viewModelScope.launch {
            try {
                worldClient(id).exportSelection(
                    record.bssid,
                    record.deviceMac,
                    record.handshake?.id.orEmpty(),
                    "",
                    emptyList(),
                    uri,
                )
            }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "导出失败") } }
        }
    }

    private suspend fun read(value: String, offset: Long, channel: MonitorCommunicationChannel) =
        if (worldId != null) worldClient(requireNotNull(worldId)).readDetail(value, offset, channel)
        else controller.readPreparedMonitorCommunicationDetail(value, offset, channel)

    fun open(value: String, worldId: String?, moduleId: Long) {
        this.worldId = worldId
        this.moduleId = moduleId
        if (target == value) return
        worker?.cancel(); target = value
        worker = viewModelScope.launch {
            val updates = if (worldId == null) controller.monitorCommunicationUpdates else flow {
                var revision = 0L
                emit(revision)
                while (currentCoroutineContext().isActive) {
                    delay(1000)
                    try { if (worldClient(worldId).refreshDetail(value)) emit(++revision) }
                    catch (error: CancellationException) { throw error }
                    catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "读取更新失败") } }
                }
            }
            combine(channel, window, updates) { selected, visible, _ -> selected to visible }
                .collectLatest { (currentChannel, visible) ->
                try {
                    val head = read(value, 0, currentChannel)
                    val chunks = mutableMapOf(0 to head.bytes)
                    val lines = mutableMapOf(0 to head.startLine)
                    val firstPage = (visible.first / 16 - 1).coerceAtLeast(0)
                    val lastPage = (visible.second / 16 + 1).coerceAtMost(firstPage + 6)
                    for (page in firstPage..lastPage) {
                        val offset = page * 65536L
                        if (page > 0 && offset < head.totalBytes) {
                            val part = read(value, offset, currentChannel)
                            chunks[page] = part.bytes; lines[page] = part.startLine
                        }
                    }
                    if (currentChannel == channel.value) mutable.update { it.copy(record = head.record, totalBytes = head.totalBytes, chunks = chunks, lines = lines, error = null) }
                } catch (error: CancellationException) { throw error }
                catch (error: Throwable) { mutable.update { it.copy(error = error.message ?: "读取失败") } }
            }
        }
    }

    fun selectChannel(value: MonitorCommunicationChannel) {
        if (value == channel.value) return
        saved["channel"] = value.name; mutableChannel.value = value
        mutable.update { it.copy(chunks = emptyMap(), lines = emptyMap(), totalBytes = 0) }
        window.value = 0 to 0
    }
    fun visibleWindow(first: Int, last: Int) { window.value = first.coerceAtLeast(0) to last.coerceAtLeast(first.coerceAtLeast(0)) }
    fun prepareExport(value: MonitorCommunicationChannel) { saved["export"] = value.name }
    fun export(uri: Uri?) {
        val value = pendingExport ?: return
        saved["export"] = null
        val current = target ?: return
        if (uri == null) return
        viewModelScope.launch {
            mutable.update { it.copy(exporting = true) }
            try {
                if (worldId != null) worldClient(requireNotNull(worldId)).saveDetail(current, value, uri)
                else controller.savePreparedMonitorCommunication(current, value, uri)
            }
            catch (error: CancellationException) { throw error }
            catch (error: Throwable) { mutable.update { it.copy(error = error.message ?: "导出失败") } }
            finally { mutable.update { it.copy(exporting = false) } }
        }
    }

    override fun onCleared() {
        target?.let {
            if (worldId != null) worldClient(requireNotNull(worldId)).releaseDetail(it)
            else controller.releasePreparedMonitorCommunication(it)
        }
        super.onCleared()
    }
}
