package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.service.*

import android.net.wifi.WifiConfiguration
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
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
    private val flows: WorldModuleFlows,
    private val terminalManager: TerminalManager,
    private val savedNetworks: () -> List<WifiConfiguration>,
    private val reportError: (String, Throwable) -> Unit,
    private val module: Long,
    private val onChanged: () -> Unit,
) : AutoCloseable {
    private val finalizers = Executors.newSingleThreadExecutor { task ->
        Thread(task, "world-capture-close").apply { isDaemon = true }
    }
    private val recorders = mutableMapOf<Long, WorldCaptureRecorder>()
    private val scans = mutableSetOf<Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = mutableMapOf<Pair<Long, String>, InputSession>()
    private val fileErrors = mutableMapOf<Long, String>()
    private var available = true
    private val lock = Any()

    private class InputSession(
        val module: Long,
        val inputSourceId: String,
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
        val inputs = inputSourceIds()
        if (module in scans && inputs.none {
                runCatching { session(it).control.state().scanning }.getOrDefault(false)
            }) {
            scans.remove(module)
        }
        // 录制文件和解析状态属于监听模块自身。MONITOR输出可能在网卡切换模式或
        // 管理会话重建期间瞬时消失，此时只撤下输入会话，保留模块的录制器和数据。
        pump()
        val valid = inputs.map { module to it }.toSet()
        (sessions.keys - valid).forEach(::closeSession)
        valid.forEach { (_, inputSourceId) ->
            val input = session(inputSourceId)
            updateReceiving(input)
        }
    }

    private fun inputSourceIds(): List<String> = flows.inputs(CaptureInputPort.id)
        .filter { it.type == FlowType.MONITOR }
        .map { it.id }

    private fun inputLabel(inputSourceId: String): String {
        val index = inputSourceIds().indexOf(inputSourceId)
        return "输入${index + 1}"
    }

    private fun session(inputSourceId: String): InputSession {
        val key = module to inputSourceId
        sessions[key]?.let { return it }
        val input = flows.monitorFlow(CaptureInputPort.id, inputSourceId).open()
        lateinit var created: InputSession
        val control = WorldMonitorCaptureControl(input) { enabled ->
            synchronized(lock) {
                created.scanReceiving = enabled
                updateReceiving(created)
            }
        }
        created = InputSession(module, inputSourceId, input, control)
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

    fun setRecording(enabled: Boolean) = synchronized(lock) {
        val inputs = inputSourceIds()
        if (enabled) {
            check(available) { "容器维护中" }
            val recorder = recorders.getOrPut(module) {
                WorldCaptureRecorder(module, terminalManager, savedNetworks, reportError, onChanged)
            }
            recorder.start()
            fileErrors.remove(module)
        } else {
            pump()
            recorders[module]?.stop()
        }
        inputs.forEach {
            val input = session(it)
            updateReceiving(input)
            if (enabled) input.control.recordingStarted()
        }
        refresh()
    }

    fun clear(action: WorldAction, argument: String) = synchronized(lock) {
        val recorder = requireRecorder()
        pump()
        when (action) {
            io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearCaptureAction, io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearNonHandshakeAction -> recorder.clear(action == io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearNonHandshakeAction)
            io.github.bszapp.wifitoolbox.contract.world.modules.capture.InterruptClearAction -> recorder.interruptClear(argument.toLong())
            else -> error("未知的清理操作")
        }
    }

    fun scan() = synchronized(lock) {
        check(available) { "容器维护中" }
        val inputs = inputSourceIds()
        require(inputs.isNotEmpty()) { "没有有效监听输入" }
        scans.add(module)
        var failure: Exception? = null
        for (inputSourceId in inputs) {
            try { session(inputSourceId).control.startScan() } catch (error: Exception) { failure = error }
        }
        failure?.let { throw it }
    }

    fun initializeChannels(label: String) = synchronized(lock) {
        selectedControl(label).initialize()
    }

    fun setHopping(label: String, enabled: Boolean) = synchronized(lock) {
        selectedControl(label).setHopping(enabled)
    }

    fun setFrequency(label: String, frequency: Int) = synchronized(lock) {
        selectedControl(label).setFixedFrequency(frequency)
    }

    private fun selectedControl(label: String): WorldMonitorCaptureControl {
        val inputSourceId = inputSourceIds().firstOrNull { inputLabel(it) == label }
            ?: error("该监听输入已失效")
        return session(inputSourceId).control
    }

    fun recording(module: Long) = synchronized(lock) { recorders[module]?.recording == true }
    fun recordingError(module: Long) = synchronized(lock) { fileErrors[module] }
    fun clearProgress(module: Long) = synchronized(lock) { recorders[module]?.clearProgress() }

    fun scanning(module: Long): Boolean = synchronized(lock) { module in scans }

    fun state(): WorldCaptureState = synchronized(lock) {
        val inputs = inputSourceIds()
        val names = inputs.map(::inputLabel)
        val recorder = recorders[module]
        val range = recorder?.range()
        val entityCounts = recorder?.entityCounts()
        WorldCaptureState(
            recording = recorder?.recording == true,
            clearProgress = recorder?.clearProgress(),
            bytes = recorder?.bytes() ?: 0L,
            sources = names,
            activeSources = inputs.filter { sessions[module to it]?.active == true }.map(::inputLabel),
            errors = buildMap {
                fileErrors[module]?.let { put("录制", it) }
                recorder?.analysisError?.let { put("解析", it) }
                for (inputSourceId in inputs) {
                    val input = session(inputSourceId)
                    (input.error ?: runCatching { input.control.state().error }.getOrNull())
                        ?.let { put(inputLabel(inputSourceId), it) }
                }
            },
            communicationSession = range?.sessionGeneration ?: 0L,
            latestCommunicationId = range?.latestId ?: 0L,
            accessPointCount = entityCounts?.first ?: 0,
            disconnectionCount = entityCounts?.second ?: 0,
            metadataRevision = entityCounts?.third ?: 0L,
            channels = inputs.associate { inputSourceId -> inputLabel(inputSourceId) to
                runCatching { session(inputSourceId).control.state().channels }.getOrDefault(emptyList()) },
            frequencies = inputs.mapNotNull { inputSourceId ->
                runCatching { session(inputSourceId).control.state().frequency }.getOrNull()
                    ?.let { inputLabel(inputSourceId) to it }
            }.toMap(),
            hopping = inputs.filter { runCatching { session(it).control.state().hopping }.getOrDefault(false) }
                .map(::inputLabel),
            scanning = inputs.any { runCatching { session(it).control.state().scanning }.getOrDefault(false) },
            networks = inputs.flatMap { runCatching { session(it).control.state().networks }.getOrDefault(emptyList()) }
                .groupBy { it.bssid to it.frequency }.values.map { rows -> rows.maxBy { it.level } },
        )
    }

    fun changes(session: Long, revision: Long) = requireRecorder().changes(session, revision)

    fun accessPoints(session: Long, after: String?) = requireRecorder().accessPoints(session, after)
    fun devices(session: Long, bssid: String, after: String?) = requireRecorder().devices(session, bssid, after)
    fun handshakes(session: Long, bssid: String, mac: String, after: String?) =
        requireRecorder().handshakes(session, bssid, mac, after)
    fun disconnections(session: Long, after: String?) = requireRecorder().disconnections(session, after)

    fun nonHandshakeBytes() = requireRecorder().nonHandshakeBytes()

    fun records(session: Long, ranges: LongArray, filter: String) =
        requireRecorder().records(session, ranges, filter)
    fun search(session: Long, keyword: String, after: Long, through: Long) =
        requireRecorder().search(session, keyword, after, through)
    fun updates(after: Long) = requireRecorder().updates(after)

    fun detail(session: Long, bssid: String, mac: String, record: String, cursor: Long, channel: String) =
        requireRecorder().detail(session, bssid, mac, record, cursor, channel)

    private fun requireRecorder() = synchronized(lock) {
        requireNotNull(recorders[module]) { "该模块尚未录制" }
    }

    fun exportRecord(bssid: String, device: String, handshake: String, disconnection: String, subtypes: Array<String>) =
        requireRecorder().exportRecord(bssid, device, handshake, disconnection, subtypes)

    fun export(): ParcelFileDescriptor = synchronized(lock) { requireRecorder().export() }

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
