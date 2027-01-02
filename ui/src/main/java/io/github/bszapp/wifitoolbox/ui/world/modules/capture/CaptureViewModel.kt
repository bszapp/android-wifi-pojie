package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import io.github.bszapp.wifitoolbox.contract.AppControllerProvider
import io.github.bszapp.wifitoolbox.contract.wifilist.*
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 只请求可见行和附近的缓冲区，打开筛选面板后再读可选项。 */
class CaptureViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    data class Filters(val accessPoint: String = "", val device: String = "", val keyword: String = "",
        val protocols: Set<String> = emptySet(), val contentKinds: Set<String> = emptySet(), val statusGroups: Set<Int> = emptySet())
    data class Display(val session: Long? = null, val count: Int = 0, val rows: Map<Int, MonitorCommunicationRecord> = emptyMap(),
        val error: String? = null, val viewed: Set<String> = emptySet(),
        val available: MonitorCommunicationAvailability = MonitorCommunicationAvailability())

    private val worldController by lazy { AppControllerProvider.get().world }
    private var module: Long? = null
    private var localTool: PcapToolViewModel? = null
    private var reader: CaptureReader? = null
    private var updates: Job? = null
    private val capture = MutableStateFlow<io.github.bszapp.wifitoolbox.contract.world.modules.capture.WorldCaptureState?>(null)
    val worldCapture = capture.asStateFlow()
    private val pointSummaries = MutableStateFlow<List<MonitorAccessPointSummary>>(emptyList())
    val accessPoints = pointSummaries.asStateFlow()
    private val mutableFilters = MutableStateFlow(Filters(saved["ap"] ?: "", saved["device"] ?: "",
        saved["keyword"] ?: "", saved.get<ArrayList<String>>("protocols")?.toSet() ?: saved.get<String>("type")?.let(::setOf).orEmpty(),
        saved.get<ArrayList<String>>("contents")?.toSet().orEmpty(), saved.get<ArrayList<Int>>("statuses")?.toSet().orEmpty()))
    val filters = mutableFilters.asStateFlow()
    private val mutable = MutableStateFlow(Display())
    val state = mutable.asStateFlow()
    private val window = MutableStateFlow(0 to 32)
    private val showOptions = MutableStateFlow(false)

    fun filterSheet(visible: Boolean) { showOptions.value = visible }

    private fun startUpdates(client: CaptureReader) {
        updates = viewModelScope.launch {
            launch {
                // 清理进度跟随模块变化，滚动列表无需重查录制状态。
                client.changes.onStart { emit(Unit) }.conflate().collect {
                    try { capture.value = client.state() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "读取录制状态失败") } }
                }
            }
            val changes = if (client is CaptureClient) capture.filterNotNull()
                .map { it.communicationSession to it.recordsVersion }.distinctUntilChanged().map { Unit }
            else client.changes.onStart { emit(Unit) }.conflate()
            combine(changes, filters, window, showOptions) { _, filter, visible, options ->
                Triple(filter, visible, options)
            }.conflate().collect { (filter, visible, options) ->
                try {
                    val query = MonitorCommunicationQuery(filter.accessPoint, filter.device, filter.keyword,
                        filter.protocols, filter.contentKinds, filter.statusGroups, includeOptions = options)
                    val value = client.window(query, visible.first, visible.second)
                    if (filter != filters.value || visible != window.value || options != showOptions.value) return@collect
                    mutable.value = Display(value.session, value.count, value.rows, viewed = value.viewed, available = value.available)
                    if (options) pointSummaries.value = client.accessPoints(value.session ?: 0L)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "读取失败") } }
            }
        }
    }

    internal fun open(bssid: String, deviceMac: String, instance: Long?, local: PcapToolViewModel?) {
        if (updates == null || module != instance || localTool !== local) {
            updates?.cancel()
            module = instance
            localTool = local
            local?.open()
            val client = local?.reader ?: CaptureClient(worldController, requireNotNull(instance), getApplication())
            reader = client
            startUpdates(client)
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
        val begin = first.coerceAtLeast(0) / 16 * 16
        window.value = begin to maxOf(begin + 16, last / 16 * 16 + 16)
    }
    fun prepareDetail(record: MonitorCommunicationRecord): String? {
        val session = state.value.session ?: return null
        val client = reader ?: return null
        val token = client.prepareDetail(session, record)
        viewModelScope.launch {
            try {
                client.markViewed(session, record.id)
                mutable.update { current ->
                    if (reader === client && current.session == session && current.rows.values.any { it.id == record.id })
                        current.copy(viewed = current.viewed + record.id) else current
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                mutable.update { it.copy(error = error.message ?: "保存已读状态失败") }
            }
        }
        return token
    }
    private fun command(action: io.github.bszapp.wifitoolbox.contract.world.WorldAction, argument: String = "") {
        val id = module ?: return
        viewModelScope.launch {
            try { worldController.action(id, action, argument) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "操作失败") } }
        }
    }
    internal fun configureParser(options: CaptureParserOptions) {
        val local = localTool
        if (local != null) return local.configure(options)
        val client = reader as? CaptureClient ?: return
        viewModelScope.launch {
            try {
                val updated = client.configure(options)
                if (reader === client) capture.value = updated
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutable.update { it.copy(error = error.message ?: "无法更新解析设置") }
            }
        }
    }

    fun clearNonHandshakeData() {
        val tool = localTool
        if (tool != null) tool.clear(handshakesOnly = true)
        else command(io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearNonHandshakeAction)
    }
    fun interruptClear(operationId: Long) {
        command(io.github.bszapp.wifitoolbox.contract.world.modules.capture.InterruptClearAction, operationId.toString())
    }
}

/** 先展示列表元数据，正文只读取当前通道的可见块和相邻块。 */
class CaptureDetailViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    data class Display(val record: MonitorCommunicationRecord? = null, val totalBytes: Long = 0,
        val chunks: Map<Int, ByteArray> = emptyMap(), val error: String? = null, val exporting: Boolean = false,
        val lines: Map<Int, Long> = emptyMap(), val binary: Boolean = false, val packetRevision: Long = 0)
    private val world by lazy { AppControllerProvider.get().world }
    private var reader: CaptureReader? = null
    private fun currentReader() = reader ?: throw CaptureSessionReset()
    private val mutableHandshakeTest = MutableStateFlow(MonitorHandshakeTestUiState())
    val handshakeTest = mutableHandshakeTest.asStateFlow()

    suspend fun savedNetworks() = try {
        currentReader().savedNetworks()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        mutable.update { it.copy(error = failure.message ?: "读取已保存网络失败") }
        emptyList()
    }

    fun clearHandshakeTest() {
        mutableHandshakeTest.value = MonitorHandshakeTestUiState()
    }

    fun testHandshake(record: MonitorCommunicationRecord, password: String) {
        val handshake = requireNotNull(record.handshake)
        val requestId = java.util.UUID.randomUUID().toString()
        mutableHandshakeTest.value = MonitorHandshakeTestUiState(requestId = requestId)
        viewModelScope.launch {
            val outcome = try {
                currentReader().testHandshake(handshake, password)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update { it.copy(error = failure.message ?: "校验握手包失败") }
                MonitorHandshakeTestOutcome.FAILED
            }
            if (mutableHandshakeTest.value.requestId == requestId) {
                mutableHandshakeTest.value = MonitorHandshakeTestUiState(outcome = outcome)
            }
        }
    }

    fun saveHc22000(content: String, uri: Uri?) {
        if (uri == null) return
        viewModelScope.launch {
            try {
                currentReader().saveHc22000(content, uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update { it.copy(error = failure.message ?: "保存HC22000失败") }
            }
        }
    }
    private val mutable = MutableStateFlow(Display())
    val state = mutable.asStateFlow()
    private val channel = MutableStateFlow<MonitorCommunicationChannel?>(null)
    private var target: String? = null
    private var worker: Job? = null
    private val window = MutableStateFlow(0 to 0)
    val pendingExport: MonitorCommunicationChannel? get() = saved.get<String>("export")?.let(MonitorCommunicationChannel::valueOf)

    fun exportPcap(record: MonitorCommunicationRecord, uri: Uri?) {
        if (uri == null) return
        viewModelScope.launch {
            try {
                currentReader().exportRecord(record, uri)
            }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "导出失败") } }
        }
    }

    internal fun initialRecord(value: String, module: Long?, local: PcapToolViewModel?): MonitorCommunicationRecord? {
        val client = local?.reader ?: CaptureClient(world, requireNotNull(module), getApplication())
        return client.detailRecord(value)
    }

    internal suspend fun packetPage(cursor: Long, bytes: Boolean, stream: Boolean): MonitorCommunicationDetailPage {
        val client = reader ?: throw CaptureSessionReset()
        val token = target ?: throw CaptureSessionReset()
        return client.packetPage(token, cursor, bytes, stream)
    }

    internal fun open(value: String, moduleId: Long?, local: PcapToolViewModel?) {
        if (target == value) return
        worker?.cancel()
        target?.let { reader?.releaseDetail(it) }
        target = value
        val client = local?.reader ?: CaptureClient(world, requireNotNull(moduleId), getApplication())
        reader = client
        val record = client.detailRecord(value)
        if (record == null) {
            mutable.value = Display(error = "抓包数据已重置")
            return
        }
        mutable.value = Display(record = record)
        worker = viewModelScope.launch {
            val updates = client.changes
                .map { if (client is CaptureClient) client.state().let { it.communicationSession to it.recordsVersion } else null }
                .let { if (client is CaptureClient) it.distinctUntilChanged() else it }
                .conflate()
                .transform {
                    try {
                        if (client.refreshDetail(value)) {
                            mutable.update { it.copy(packetRevision = it.packetRevision + 1) }
                            emit(true)
                        }
                    } catch (error: CaptureSessionReset) {
                        emit(false)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        mutable.update { it.copy(error = error.message ?: "读取更新失败") }
                    }
                }
                .onStart { emit(true) }
            combine(channel, updates) { selected, valid -> selected to valid }.collectLatest { (selected, valid) ->
                val current = client.detailRecord(value)
                if (!valid || current == null) {
                    mutable.value = Display(error = "抓包数据已重置")
                    return@collectLatest
                }
                if (selected == null) {
                    mutable.update { it.copy(record = current, error = null) }
                    return@collectLatest
                }
                try {
                    fun publish(head: MonitorCommunicationDetailPage, chunks: Map<Int, ByteArray>, lines: Map<Int, Long>) {
                        if (target == value && selected == channel.value) mutable.update {
                            it.copy(record = head.record, totalBytes = head.totalBytes, chunks = chunks,
                                lines = lines, binary = head.binary, error = null)
                        }
                    }
                    val snapshot = client.readDetail(value, selected) { first ->
                        withContext(Dispatchers.Main.immediate) {
                            if (mutable.value.chunks.isEmpty()) {
                                publish(first, mapOf(0 to first.bytes), mapOf(0 to first.startLine))
                            }
                        }
                    }
                    val head = snapshot.head
                    // 滚动复用首块，优先取屏幕中的块，再取相邻块。
                    window.map { visible ->
                        val first = (visible.first / 16 - 1).coerceAtLeast(0)
                        first..(visible.second / 16 + 1).coerceAtMost(first + 6)
                    }.distinctUntilChanged().collectLatest windowRead@ { pages ->
                        val chunks = mutableMapOf(0 to head.bytes)
                        val lines = mutableMapOf(0 to head.startLine)
                        val anchor = window.value.first / 16
                        for (page in pages.sortedBy { kotlin.math.abs(it - anchor) }) {
                            val offset = page * 65536L
                            if (page > 0 && offset < head.totalBytes) {
                                val part = snapshot.read(offset) ?: return@windowRead
                                chunks[page] = part.bytes
                                lines[page] = part.startLine
                                if (page == anchor) publish(head, chunks.toMap(), lines.toMap())
                            }
                        }
                        publish(head, chunks, lines)
                    }
                } catch (error: CancellationException) { throw error }
                catch (error: CaptureSessionReset) { mutable.value = Display(error = error.message) }
                catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "读取失败") } }
            }
        }
    }

    fun selectChannel(value: MonitorCommunicationChannel?) {
        if (value == channel.value) return
        channel.value = value
        mutable.update { it.copy(chunks = emptyMap(), lines = emptyMap(), totalBytes = 0, binary = false,
            error = if (it.record == null) it.error else null) }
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
                requireNotNull(reader).saveDetail(current, value, uri)
            }
            catch (error: CancellationException) { throw error }
            catch (error: Throwable) { mutable.update { it.copy(error = error.message ?: "导出失败") } }
            finally { mutable.update { it.copy(exporting = false) } }
        }
    }

    override fun onCleared() {
        target?.let { reader?.releaseDetail(it) }
        super.onCleared()
    }
}
