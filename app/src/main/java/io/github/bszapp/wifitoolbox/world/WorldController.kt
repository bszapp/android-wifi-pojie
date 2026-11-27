package io.github.bszapp.wifitoolbox.world

import io.github.bszapp.wifitoolbox.contract.world.WorldTransport
import io.github.bszapp.wifitoolbox.contract.world.WorldConnectionStart
import io.github.bszapp.wifitoolbox.contract.world.WorldWpsStart
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskList
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskState
import android.net.Uri
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.WorldCaptureState
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationChannel
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationDetailPage
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationPage
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationRecord
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeRecord
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeTestOutcome
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.service.IMainService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import io.github.bszapp.wifitoolbox.wifilist.MonitorMirror
import io.github.bszapp.wifitoolbox.wifilist.Hc22000Validator
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorChangesPage
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class WorldController(
    private val scope: CoroutineScope,
    private val context: android.content.Context,
    private val settings: io.github.bszapp.wifitoolbox.contract.settings.ISettingsManager,
    private val reportError: (Throwable) -> Unit,
) : IWorldController {
    private val auditControllers = java.util.concurrent.ConcurrentHashMap<Pair<String, Long>, WorldAuditTaskController>()
    private fun releaseAuditControllers(keep: (Pair<String, Long>) -> Boolean) {
        for ((key, controller) in auditControllers) if (!keep(key) && auditControllers.remove(key, controller)) {
            controller.close()
        }
    }
    private val indexes = java.util.concurrent.ConcurrentHashMap<Pair<String, Long>, WorldCommunicationIndex>()
    private fun releaseIndexes(keep: (Pair<String, Long>) -> Boolean) {
        for ((key, index) in indexes) if (!keep(key) && indexes.remove(key, index)) {
            scope.launch(Dispatchers.IO) { index.close() }
        }
    }
    private data class DetailOwner(val world: String, val module: Long, val session: Long, val record: MonitorCommunicationRecord,
        var versions: Map<String, Long> = emptyMap())
    private val detailOwners = java.util.concurrent.ConcurrentHashMap<String, DetailOwner>()
    private val resolver = context.contentResolver
    private val details = io.github.bszapp.wifitoolbox.wifilist.MonitorCommunicationDetailCache(context, "world-capture-details")
    private val mirrors = java.util.concurrent.ConcurrentHashMap<Pair<String, Long>, MonitorMirror>()
    private val state = MutableStateFlow<WorldSnapshot?>(null)
    override val snapshot = state.asStateFlow()
    @Volatile private var service: IMainService? = null
    private var subscription: Job? = null

    fun connect(remote: IMainService) {
        disconnect()
        service = remote
        subscription = scope.launch {
            var lastError: String? = null
            while (isActive) {
                try {
                    refresh(remote)
                    lastError = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val message = error.message ?: error.javaClass.name
                    if (message != lastError) {
                        reportError(error)
                        lastError = message
                    }
                }
                delay(650)
            }
        }
    }

    fun disconnect() {
        service = null
        subscription?.cancel()
        subscription = null
        releaseIndexes { false }
        mirrors.clear()
        auditControllers.values.forEach(WorldAuditTaskController::reset)
        state.value = null
    }

    override suspend fun add(worldId: String, kind: ModuleKind, x: Int, y: Int) =
        edit(worldId, 0, first = x.toLong(), firstPort = kind.ordinal, second = y.toLong())
    override suspend fun remove(worldId: String, id: Long) = edit(worldId, 1, first = id)
    override suspend fun wire(worldId: String, from: WorldPort, to: WorldPort) =
        edit(worldId, 2, from.moduleId, from.index, to.moduleId, to.index)
    override suspend fun unwire(worldId: String, id: Long) = edit(worldId, 3, first = id)
    override suspend fun move(worldId: String, id: Long, x: Int, y: Int) =
        edit(worldId, 4, first = id, firstPort = x, secondPort = y)

    private suspend fun edit(
        worldId: String, operation: Int, first: Long = 0L, firstPort: Int = 0, second: Long = 0L, secondPort: Int = 0,
    ) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        withContext(Dispatchers.IO) {
            remote.editWorld(worldId, operation, first, firstPort, second, secondPort)
        }
        refresh(remote)
    }

    private suspend fun refresh(remote: IMainService) {
        val known = state.value
        val updated = withContext(Dispatchers.IO) {
            remote.getWorldSnapshot(known?.worldId.orEmpty(), known?.revision ?: -1L)?.let(WorldTransport::readGraph)
        } ?: return
        if (service !== remote) return
        val previous = state.value
        if (previous?.worldId != updated.worldId || updated.revision > previous.revision) {
            val captureIds = updated.modules.filterTo(hashSetOf()) { it.recipe == WorldRecipe.CAPTURE }.mapTo(hashSetOf()) { it.id }
            val auditIds = updated.modules.filterTo(hashSetOf()) { it.recipe == WorldRecipe.AUDIT }.mapTo(hashSetOf()) { it.id }
            releaseIndexes { it.first == updated.worldId && it.second in captureIds }
            mirrors.keys.removeAll { it.first != updated.worldId || it.second !in captureIds }
            releaseAuditControllers { it.first == updated.worldId && it.second in auditIds }
            state.value = updated
        }
    }

    override suspend fun action(worldId: String, moduleId: Long, action: WorldAction, argument: String, value: String) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        withContext(Dispatchers.IO) { remote.worldAction(worldId, moduleId, action.ordinal, argument, value) }
        refresh(remote)
    }

    override suspend fun startConnection(worldId: String, moduleId: Long, input: WorldConnectionStart) = withContext(Dispatchers.IO) {
        requireNotNull(service) { "服务尚未连接" }.startWorldConnection(worldId, moduleId, input)
    }

    override suspend fun startWps(worldId: String, moduleId: Long, input: WorldWpsStart) = withContext(Dispatchers.IO) {
        requireNotNull(service) { "服务尚未连接" }.startWorldWps(worldId, moduleId, input)
    }

    override suspend fun moduleTasks(worldId: String, moduleId: Long) = withContext(Dispatchers.IO) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        PagedDataTransport.decode(remote.getWorldTasks(worldId, moduleId), WorldTaskList::class.java)
    }

    override suspend fun moduleTask(worldId: String, moduleId: Long, taskId: Long) = withContext(Dispatchers.IO) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        PagedDataTransport.decode(remote.getWorldTask(worldId, moduleId, taskId), WorldTaskState::class.java)
    }

    override suspend fun stopModuleTask(worldId: String, moduleId: Long, taskId: Long) = withContext(Dispatchers.IO) {
        requireNotNull(service) { "服务尚未连接" }.stopWorldTask(worldId, moduleId, taskId)
    }

    override suspend fun captureState(worldId: String, moduleId: Long): WorldCaptureState {
        val remote = requireNotNull(service) { "服务尚未连接" }
        return withContext(Dispatchers.IO) {
            val state = PagedDataTransport.decode(remote.getWorldCapture(worldId, moduleId), WorldCaptureState::class.java)
            if (state.communicationSession == 0L) return@withContext state
            val key = worldId to moduleId
            val mirror = mirrors.getOrPut(key) { MonitorMirror() }
            synchronized(mirror) {
                var page: MonitorChangesPage
                var target = -1L
                do {
                    page = PagedDataTransport.decode(
                        remote.getWorldCaptureChanges(worldId, moduleId, mirror.session, mirror.revision),
                        MonitorChangesPage::class.java,
                    )
                    if (target < 0L || page.header.sessionGeneration != mirror.session) target = page.header.revision
                    mirror.apply(page)
                } while (mirror.revision < target)
                val stats = mirror.snapshot(page.header)
                state.copy(accessPoints = stats.accessPoints, disconnections = stats.disconnections)
            }
        }
    }

    override suspend fun captureNonHandshakeBytes(worldId: String, moduleId: Long): Long =
        withContext(Dispatchers.IO) {
            requireNotNull(service) { "服务尚未连接" }
                .getWorldCaptureNonHandshakeBytes(worldId, moduleId)
        }

    override suspend fun testCaptureHandshake(
        worldId: String,
        moduleId: Long,
        record: MonitorHandshakeRecord,
        password: String,
    ): MonitorHandshakeTestOutcome {
        val current = captureState(worldId, moduleId)
        val stored = current.accessPoints.asSequence()
            .flatMap { point -> point.devices.asSequence() }
            .flatMap { device -> device.handshakes.asSequence() }
            .firstOrNull { it.id == record.id }
            ?: error("找不到指定的握手记录")
        val hc22000 = stored.hc22000?.takeIf(String::isNotBlank)
            ?: error("该握手记录缺少可校验的HC22000数据")
        return withContext(Dispatchers.Default) {
            if (Hc22000Validator.validate(hc22000, password)) {
                MonitorHandshakeTestOutcome.MATCHED
            } else {
                MonitorHandshakeTestOutcome.NOT_MATCHED
            }
        }
    }

    override suspend fun saveCaptureHc22000(
        worldId: String,
        moduleId: Long,
        content: String,
        destination: Uri,
    ) = withContext(Dispatchers.IO) {
        val current = snapshot.value
        require(current?.worldId == worldId && current.modules.any {
            it.id == moduleId && it.recipe == WorldRecipe.CAPTURE
        }) { "监听模块已移除" }
        try {
            val output = resolver.openOutputStream(destination, "wt")
                ?: throw java.io.IOException("无法打开HC22000文件写入流")
            output.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(content.trimEnd('\r', '\n'))
                writer.write("\n")
            }
        } catch (cancelled: CancellationException) {
            runCatching { resolver.delete(destination, null, null) }
            throw cancelled
        } catch (failure: Exception) {
            runCatching { resolver.delete(destination, null, null) }
            throw failure
        }
    }

    override suspend fun exportCapture(worldId: String, moduleId: Long, destination: Uri) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        withContext(Dispatchers.IO) {
            WorldTransport.copyPcap(remote.exportWorldCapture(worldId, moduleId)) {
                requireNotNull(resolver.openOutputStream(destination, "wt")) { "无法打开保存位置" }
            }
        }
    }

    override suspend fun exportCaptureRecord(
        worldId: String, moduleId: Long, record: MonitorCommunicationRecord, destination: Uri,
    ) = exportCaptureSelection(worldId, moduleId, record.bssid, record.deviceMac, record.handshake?.id.orEmpty(),
        "", emptyList(), destination)

    override suspend fun exportCaptureSelection(worldId: String, moduleId: Long, bssid: String, device: String,
        handshake: String, disconnection: String, subtypes: List<String>, destination: Uri) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        withContext(Dispatchers.IO) {
            val handle = remote.exportWorldCaptureRecord(worldId, moduleId, bssid, device, handshake, disconnection, subtypes.toTypedArray())
            WorldTransport.copyPcap(handle) {
                requireNotNull(resolver.openOutputStream(destination, "wt")) { "无法打开保存位置" }
            }
        }
    }

    override suspend fun captureWindow(world: String, module: Long,
        query: io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationQuery, first: Int, last: Int) = withContext(Dispatchers.IO) {
        val remote = requireNotNull(service)
        val key = world to module
        val cache = indexes.computeIfAbsent(key) { WorldCommunicationIndex(context, world, module) }
        cache.window(remote, query, first, last)
    }

    override suspend fun captureDetail(
        worldId: String, moduleId: Long, session: Long, record: MonitorCommunicationRecord,
        cursor: Long, channel: MonitorCommunicationChannel,
    ) = readCapturePage(MonitorCommunicationDetailPage::class.java) {
        it.getWorldCaptureDetail(worldId, moduleId, session, record.bssid, record.deviceMac, record.id, cursor, channel.name)
    }

    private suspend fun <T : android.os.Parcelable> readCapturePage(
        type: Class<T>, read: (IMainService) -> ParcelFileDescriptor,
    ): T {
        val remote = requireNotNull(service) { "服务尚未连接" }
        return withContext(Dispatchers.IO) { PagedDataTransport.decode(read(remote), type) }
    }

    override suspend fun prepareDetail(world: String, module: Long, session: Long, record: MonitorCommunicationRecord, progress: (Long, Long) -> Unit) =
        withContext(Dispatchers.IO) {
            val remote = requireNotNull(service)
            details.prepare(session, record.id, valid = { true }, read = { id, cursor, channel ->
                PagedDataTransport.decode(remote.getWorldCaptureDetail(world, module, session, record.bssid,
                    record.deviceMac, id, cursor, channel.name), MonitorCommunicationDetailPage::class.java)
            }, progress = progress).also { token ->
                detailOwners[token] = DetailOwner(world, module, session, record)
                indexes[world to module]?.markViewed(session, record.id)
            }
        }

    override suspend fun refreshDetail(token: String): Boolean = withContext(Dispatchers.IO) {
        val owner = detailOwners[token] ?: return@withContext false
        val remote = service ?: return@withContext false
        val current = snapshot.value ?: return@withContext false
        if (current.worldId != owner.world || current.modules.none { it.id == owner.module }) return@withContext false
        val ids = listOfNotNull(owner.record.id.toLong(), owner.record.tcpStreamId.toLongOrNull()).distinct()
        val ranges = LongArray(ids.size * 2) { ids[it / 2] }
        val page = PagedDataTransport.decode(remote.getWorldCaptureRecords(owner.world, owner.module, owner.session,
            ranges, ""), MonitorCommunicationPage::class.java)
        if (page.range.sessionGeneration != owner.session || page.processedIds.isEmpty()) return@withContext false
        val versions = page.records.associate { it.id to it.revision }
        if (versions == owner.versions || versions.isEmpty()) return@withContext false
        details.refresh(setOf(owner.record.id), token) { bssid, mac, id, offset, channel ->
            PagedDataTransport.decode(remote.getWorldCaptureDetail(owner.world, owner.module, owner.session,
                bssid, mac, id, offset, channel.name), MonitorCommunicationDetailPage::class.java)
        }
        owner.versions = versions
        true
    }

    override suspend fun readDetail(token: String, cursor: Long, channel: MonitorCommunicationChannel) =
        withContext(Dispatchers.IO) { details.read(token, cursor, channel) }

    override suspend fun saveDetail(token: String, channel: MonitorCommunicationChannel, destination: Uri) =
        withContext(Dispatchers.IO) { details.save(token, channel, destination) }

    override fun releaseDetail(token: String) {
        detailOwners.remove(token)
        scope.launch(Dispatchers.IO) { details.release(token) }
    }

    private fun systemApi() = io.github.bszapp.wifitoolbox.tools.AndroidApiClient(
        requireNotNull(service) { "服务尚未连接" },
    ) { _, error -> reportError(error) }

    override suspend fun savedNetworks() = withContext(Dispatchers.IO) {
        val bytes = systemApi().getSavedWifiList()
        val parcel = android.os.Parcel.obtain()
        try {
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            @Suppress("UNCHECKED_CAST")
            val creator = android.net.wifi.WifiConfiguration::class.java.getField("CREATOR").get(null)
                as android.os.Parcelable.Creator<android.net.wifi.WifiConfiguration>
            parcel.createTypedArrayList(creator).orEmpty().map { item ->
                val autoJoin = runCatching { item.javaClass.getField("allowAutojoin").getBoolean(item) }.getOrNull()
                io.github.bszapp.wifitoolbox.contract.world.WorldSavedNetwork(item.networkId,
                    item.SSID.orEmpty().removeSurrounding("\""), item.status != android.net.wifi.WifiConfiguration.Status.DISABLED, autoJoin, item)
            }
        } finally { parcel.recycle() }
    }

    override suspend fun saveNetwork(name: String, password: String, expectedId: Int) =
        withContext(Dispatchers.IO) { systemApi().saveNetwork(name, password, expectedId) }

    override suspend fun changeSavedNetwork(id: Int, patch: io.github.bszapp.wifitoolbox.contract.wifilist.WifiConfigPatch) =
        withContext(Dispatchers.IO) { systemApi().updateWifiConfig(id, patch) }

    override suspend fun forgetSavedNetwork(id: Int) = withContext(Dispatchers.IO) { systemApi().forgetNetwork(id) }

    override suspend fun scanState(worldId: String, moduleId: Long): WorldScan {
        val remote = requireNotNull(service) { "服务尚未连接" }
        return withContext(Dispatchers.IO) {
            PagedDataTransport.decode(remote.getWorldScan(worldId, moduleId), WorldScan::class.java)
        }
    }

    override suspend fun managedInputStates(worldId: String, moduleId: Long) = withContext(Dispatchers.IO) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        PagedDataTransport.decodeList(
            remote.getWorldManagedInputs(worldId, moduleId),
            io.github.bszapp.wifitoolbox.contract.world.WorldManagedInputState::class.java,
        )
    }

    override suspend fun requestScan(worldId: String, moduleId: Long): String? = withContext(Dispatchers.IO) {
        requireNotNull(service) { "服务尚未连接" }.requestWorldScan(worldId, moduleId)
    }

    override suspend fun isSystemWifiEnabled(): Boolean = withContext(Dispatchers.IO) {
        systemApi().isWifiEnabled()
    }

    override suspend fun setSystemWifiEnabled(enabled: Boolean) = withContext(Dispatchers.IO) {
        systemApi().setWifiEnabled(enabled)
    }

    override fun auditTasks(worldId: String, moduleId: Long) =
        auditControllers.computeIfAbsent(worldId to moduleId) {
            WorldAuditTaskController(context, settings, scope, worldId, moduleId, { service }, reportError)
        }
}
