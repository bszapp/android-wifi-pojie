package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.service.*

import android.net.wifi.WifiConfiguration
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.WorldCaptureState
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class WorldCapturePool(
    private val router: WorldRouter,
    private val flows: WorldFlowManager,
    private val terminalManager: TerminalManager,
    private val savedNetworks: () -> List<WifiConfiguration>,
    private val reportError: (String, Throwable) -> Unit,
) : AutoCloseable {
    private val finalizers = Executors.newSingleThreadExecutor { task ->
        Thread(task, "world-capture-close").apply { isDaemon = true }
    }
    private val recorders = mutableMapOf<Long, WorldCaptureRecorder>()
    private val scans = mutableSetOf<Long>()
    private var lastRevision = -1L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = mutableMapOf<Pair<Long, String>, InputSession>()
    private val fileErrors = mutableMapOf<Long, String>()
    private var available = true
    private val lock = Any()

    private class InputSession(
        val module: Long,
        val connectionUuid: String,
        val input: MonitorInput,
        val control: WorldMonitorCaptureControl,
    ) {
        var collector: Job? = null
        var scanReceiving = false
        var active = false
        var error: String? = null
    }

    fun activitySummary(): String? = synchronized(lock) {
        recorders.filterValues { it.recording }.keys.takeIf { it.isNotEmpty() }?.joinToString("，") { "监听模式（$it）录制中" }
    }

    fun setContainerAvailable(value: Boolean) = synchronized(lock) {
        available = value
        if (!value) {
            scans.clear()
            pump()
            sessions.keys.toList().forEach(::closeSession)
            recorders.keys.toList().forEach { id ->
                dispose(id)
            }
            finalizers.submit {}.get()
        }
    }
    private val executor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "world-monitor-capture").apply { isDaemon = true }
    }

    fun start() {
        executor.scheduleWithFixedDelay({
            try { synchronized(lock) { if (available) pump() } } catch (error: Exception) { reportError("刷新监听流", error) }
        }, 0, 60, TimeUnit.MILLISECONDS)
    }

    fun refresh() = synchronized(lock) {
        if (!available) return@synchronized
        if (recorders.isEmpty() && sessions.isEmpty() && scans.isEmpty()) return@synchronized
        for ((id, recorder) in recorders) {
            try { recorder.settleClear() } catch (error: Exception) { writeFailed(id, error) }
        }
        val world = router.snapshot()
        for (module in scans.toList()) {
            val inputs = runCatching { inputUuids(world.worldId, module) }.getOrElse { emptyList() }
            if (inputs.none { runCatching { session(module, it).control.state().scanning }.getOrDefault(false) }) {
                scans.remove(module)
            }
        }
        // 录制文件和解析状态属于监听模块自身。MONITOR输出可能在网卡切换模式或
        // 管理会话重建期间瞬时消失，此时只撤下输入会话，保留模块的录制器和数据。
        val ids = world.modules.filter {
            it.kind == io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureKind
        }.mapTo(hashSetOf()) { it.id }
        pump()
        (recorders.keys - ids).forEach(::dispose)
        val valid = ids.flatMap { module ->
            runCatching { inputUuids(world.worldId, module) }.getOrDefault(emptyList()).map { module to it }
        }.toSet()
        (sessions.keys - valid).forEach(::closeSession)
        valid.forEach { (module, connectionUuid) ->
            val input = session(module, connectionUuid)
            updateReceiving(input)
        }
        lastRevision = world.revision
    }

    private fun inputUuids(worldId: String, module: Long): List<String> {
        val current = router.snapshot()
        require(current.worldId == worldId && current.modules.any {
            it.id == module &&
                it.kind == io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureKind
        }) { "监听模块已移除" }
        return flows.inputUuids(worldId, module, FlowType.MONITOR)
    }

    private fun inputLabel(module: Long, connectionUuid: String): String {
        val index = inputUuids(router.id, module).indexOf(connectionUuid)
        return "输入${index + 1}"
    }

    private fun session(module: Long, connectionUuid: String): InputSession {
        val key = module to connectionUuid
        sessions[key]?.let { return it }
        val input = flows.monitorFlow(router.id, module, connectionUuid).open()
        lateinit var created: InputSession
        val control = WorldMonitorCaptureControl(input) { enabled ->
            synchronized(lock) {
                created.scanReceiving = enabled
                updateReceiving(created)
            }
        }
        created = InputSession(module, connectionUuid, input, control)
        created.collector = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            input.packets.collect { record ->
                synchronized(lock) {
                    if (sessions[key] !== created) return@synchronized
                    created.control.accept(record)
                    val recorder = recorders[module]?.takeIf { it.recording } ?: return@synchronized
                    try {
                        recorder.acceptFrame(record.header, record.bytes, 0, record.bytes.size)
                    } catch (error: Exception) {
                        writeFailed(module, error)
                    }
                }
            }
        }
        sessions[key] = created
        return created
    }

    private fun updateReceiving(input: InputSession) {
        val enabled = available && (input.scanReceiving || recorders[input.module]?.recording == true)
        if (input.active == enabled) return
        val result = runBlocking { input.input.setReceiving(enabled) }
        if (result.success) {
            input.active = enabled
            input.error = null
        } else {
            input.error = result.message ?: "监听收包控制失败"
            if (enabled) throw IllegalStateException(input.error)
        }
    }

    private fun closeSession(key: Pair<Long, String>) {
        val input = sessions.remove(key) ?: return
        input.collector?.cancel()
        runCatching { input.control.close() }
        runCatching { input.input.close() }
    }

    private fun writeFailed(module: Long, error: Exception) {
        lastRevision = -1
        fileErrors[module] = error.message ?: "录制写入失败"
        runCatching { recorders[module]?.stop() }
        reportError("录制写入失败", error)
    }

    private fun pump() {
        if (available) {
            for (input in sessions.values) {
                try {
                    input.control.tick()
                    input.error = null
                } catch (error: Exception) {
                    input.error = error.message ?: "监听信道调度失败"
                }
            }
        }
        for ((module, recorder) in recorders) {
            try { recorder.flush() } catch (error: Exception) { writeFailed(module, error) }
        }
    }

    fun setRecording(worldId: String, id: Long, enabled: Boolean) = synchronized(lock) {
        val inputs = inputUuids(worldId, id)
        lastRevision = -1
        if (enabled) {
            check(available) { "容器维护中" }
            val recorder = recorders.getOrPut(id) { WorldCaptureRecorder(id, terminalManager, savedNetworks, reportError) }
            recorder.start()
            fileErrors.remove(id)
        } else {
            pump()
            recorders[id]?.stop()
        }
        inputs.forEach {
            val input = session(id, it)
            updateReceiving(input)
            if (enabled) input.control.recordingStarted()
        }
        refresh()
    }

    fun clear(worldId: String, id: Long, action: WorldAction, argument: String) = synchronized(lock) {
        val recorder = requireRecorder(worldId, id)
        pump()
        when (action) {
            io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearCaptureAction, io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearNonHandshakeAction -> recorder.clear(action == io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearNonHandshakeAction)
            io.github.bszapp.wifitoolbox.contract.world.modules.capture.InterruptClearAction -> recorder.interruptClear(argument.toLong())
            else -> error("未知的清理操作")
        }
    }

    fun scan(worldId: String, module: Long) = synchronized(lock) {
        check(available) { "容器维护中" }
        val inputs = inputUuids(worldId, module)
        require(inputs.isNotEmpty()) { "没有有效监听输入" }
        scans.add(module)
        var failure: Exception? = null
        for (connectionUuid in inputs) {
            try { session(module, connectionUuid).control.startScan() } catch (error: Exception) { failure = error }
        }
        failure?.let { throw it }
    }

    fun initializeChannels(worldId: String, module: Long, label: String) = synchronized(lock) {
        selectedControl(worldId, module, label).initialize()
    }

    fun setHopping(worldId: String, module: Long, label: String, enabled: Boolean) = synchronized(lock) {
        selectedControl(worldId, module, label).setHopping(enabled)
    }

    fun setFrequency(worldId: String, module: Long, label: String, frequency: Int) = synchronized(lock) {
        selectedControl(worldId, module, label).setFixedFrequency(frequency)
    }

    private fun selectedControl(worldId: String, module: Long, label: String): WorldMonitorCaptureControl {
        val connectionUuid = inputUuids(worldId, module).firstOrNull { inputLabel(module, it) == label }
            ?: error("该监听输入已失效")
        return session(module, connectionUuid).control
    }

    fun recording(module: Long) = synchronized(lock) { recorders[module]?.recording == true }
    fun recordingError(module: Long) = synchronized(lock) { fileErrors[module] }
    fun clearProgress(module: Long) = synchronized(lock) { recorders[module]?.clearProgress() }

    fun scanning(module: Long): Boolean = synchronized(lock) { module in scans }

    fun state(worldId: String, id: Long): WorldCaptureState = synchronized(lock) {
        val inputs = inputUuids(worldId, id)
        val names = inputs.map { inputLabel(id, it) }
        val recorder = recorders[id]
        val range = recorder?.range()
        WorldCaptureState(
            recording = recorder?.recording == true,
            clearProgress = recorder?.clearProgress(),
            bytes = recorder?.bytes() ?: 0L,
            sources = names,
            activeSources = inputs.filter { sessions[id to it]?.active == true }.map { inputLabel(id, it) },
            errors = buildMap {
                fileErrors[id]?.let { put("录制", it) }
                recorder?.analysisError?.let { put("解析", it) }
                for (connectionUuid in inputs) {
                    val input = session(id, connectionUuid)
                    (input.error ?: runCatching { input.control.state().error }.getOrNull())
                        ?.let { put(inputLabel(id, connectionUuid), it) }
                }
            },
            communicationSession = range?.sessionGeneration ?: 0L,
            latestCommunicationId = range?.latestId ?: 0L,
            accessPoints = recorder?.accessPoints().orEmpty(),
            channels = inputs.associate { connectionUuid -> inputLabel(id, connectionUuid) to
                runCatching { session(id, connectionUuid).control.state().channels }.getOrDefault(emptyList()) },
            frequencies = inputs.mapNotNull { connectionUuid ->
                runCatching { session(id, connectionUuid).control.state().frequency }.getOrNull()
                    ?.let { inputLabel(id, connectionUuid) to it }
            }.toMap(),
            hopping = inputs.filter { runCatching { session(id, it).control.state().hopping }.getOrDefault(false) }
                .map { inputLabel(id, it) },
            scanning = inputs.any { runCatching { session(id, it).control.state().scanning }.getOrDefault(false) },
            networks = inputs.flatMap { runCatching { session(id, it).control.state().networks }.getOrDefault(emptyList()) }
                .groupBy { it.bssid to it.frequency }.values.map { rows -> rows.maxBy { it.level } },
        )
    }

    fun changes(worldId: String, id: Long, session: Long, revision: Long) =
        requireRecorder(worldId, id).changes(session, revision)

    fun nonHandshakeBytes(worldId: String, id: Long) =
        requireRecorder(worldId, id).nonHandshakeBytes()

    fun records(worldId: String, id: Long, session: Long, ranges: LongArray, filter: String) =
        requireRecorder(worldId, id).records(session, ranges, filter)
    fun search(worldId: String, id: Long, session: Long, keyword: String, after: Long, through: Long) =
        requireRecorder(worldId, id).search(session, keyword, after, through)
    fun updates(worldId: String, id: Long, after: Long) = requireRecorder(worldId, id).updates(after)

    fun detail(worldId: String, id: Long, session: Long, bssid: String, mac: String, record: String, cursor: Long, channel: String) =
        requireRecorder(worldId, id).detail(session, bssid, mac, record, cursor, channel)

    private fun requireRecorder(worldId: String, id: Long) = synchronized(lock) {
        inputUuids(worldId, id)
        requireNotNull(recorders[id]) { "该模块尚未录制" }
    }

    fun exportRecord(worldId: String, id: Long, bssid: String, device: String, handshake: String, disconnection: String, subtypes: Array<String>) =
        requireRecorder(worldId, id).exportRecord(bssid, device, handshake, disconnection, subtypes)

    fun export(worldId: String, id: Long): ParcelFileDescriptor = synchronized(lock) {
        inputUuids(worldId, id)
        requireNotNull(recorders[id]) { "该模块尚未录制" }.export()
    }

    private fun dispose(id: Long) {
        fileErrors.remove(id)
        val recorder = recorders.remove(id) ?: return
        finalizers.execute {
            try { recorder.close() } catch (error: Exception) { reportError("结束监听模块$id", error) }
        }
    }

    override fun close() {
        executor.shutdownNow()
        synchronized(lock) {
            available = false
            pump()
            sessions.keys.toList().forEach(::closeSession)
            recorders.keys.toList().forEach(::dispose)
        }
        try { finalizers.submit {}.get() } finally {
            finalizers.shutdown()
            scope.cancel()
        }
    }
}
