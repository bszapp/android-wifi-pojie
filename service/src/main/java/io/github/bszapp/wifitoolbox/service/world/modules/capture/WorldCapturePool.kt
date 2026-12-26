package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.service.*

import android.net.wifi.WifiConfiguration
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.atomic.AtomicBoolean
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
    private val recorders = mutableMapOf<Long, CaptureRecorder>()
    private val scans = mutableSetOf<Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessions = mutableMapOf<Pair<Long, String>, InputSession>()
    private val fileErrors = mutableMapOf<Long, String>()
    private var available = true
    private val lock = Any()
    private val diagnostics = CaptureLockDiagnostics()
    private val recordingLock = Any()
    private val frameLock = Any()
    private val scanChanged = AtomicBoolean()
    private var lastScanNotice = 0L
    private class RecordingReader(val input: MonitorInput, val job: Deferred<Unit>) {
        @Volatile var stopping = false
    }

    private class InputSession(
        val module: Long,
        val inputSourceId: String,
        val source: Long,
        val input: MonitorInput,
        val control: WorldMonitorCaptureControl,
    ) {
        var scanJob: Deferred<Unit>? = null
        var reader: RecordingReader? = null
        val active: Boolean get() = scanJob != null || reader != null
        var error: String? = null
        var readerError: String? = null
    }

    fun activitySummary(): String? = synchronized(lock) {
        recorders.filterValues { it.recording }.keys.takeIf { it.isNotEmpty() }?.joinToString("，") { "监听模式（$it）录制中" }
    }

    fun setContainerAvailable(value: Boolean) = synchronized(recordingLock) {
        if (!value) runCatching { stopRecording() }.onFailure { reportError("结束监听录制", it) }
        synchronized(lock) {
            available = value
            if (!value) {
                scans.clear()
                sessions.keys.toList().forEach(::closeSession)
                recorders.keys.toList().forEach(::dispose)
            }
        }
        if (!value) finalizers.submit {}.get()
        Unit
    }
    private val executor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "world-monitor-capture").apply { isDaemon = true }
    }

    fun start() {
        diagnostics.start(module, scope)
        executor.scheduleWithFixedDelay({
            try {
                val notify = diagnostics.pump.measure(lock) {
                    if (!available) return@measure false
                    pump()
                    val now = android.os.SystemClock.elapsedRealtime()
                    if ((module !in scans || now - lastScanNotice >= 250L) && scanChanged.getAndSet(false)) {
                        lastScanNotice = now
                        true
                    } else false
                }
                if (notify) onChanged()
            } catch (error: Exception) { reportError("刷新监听流", error) }
        }, 0, 60, TimeUnit.MILLISECONDS)
        scope.launch {
            while (isActive) {
                // 页面从同一原生会话读取当前事务。定时提交独立于页面刷新，停止和导出仍立即提交。
                delay(500)
                val recorder = synchronized(lock) { recorders[module] } ?: continue
                try { recorder.flush() } catch (error: Exception) { failRecording(recorder, error) }
            }
        }
    }

    fun refresh() = synchronized(recordingLock) { synchronized(lock) { refreshLocked() } }

    private fun refreshLocked() {
        if (!available) return
        if (recorders.isEmpty() && sessions.isEmpty() && scans.isEmpty()) return
        val inputs = inputSourceIds()
        // 录制文件和解析状态属于监听模块自身。MONITOR输出可能在网卡切换模式或
        // 管理会话重建期间瞬时消失，此时只撤下输入会话，保留模块的录制器和数据。
        pump()
        val valid = inputs.map { module to it }.toSet()
        (sessions.keys - valid).forEach(::closeSession)
        valid.forEach { (_, inputSourceId) ->
            val input = session(inputSourceId)
            recorders[module]?.takeIf { it.recording }?.let { startReader(input, it) }
        }
    }

    private fun inputSourceIds(): List<String> = flows.inputs(CaptureInputPort.id)
        .filter { it.type == FlowType.MONITOR }
        .map { it.id }

    private fun inputLabel(inputSourceId: String): String {
        val index = inputSourceIds().indexOf(inputSourceId)
        return "输入${index + 1}"
    }

    private fun inputSourceNumber(inputSourceId: String): Long =
        (inputSourceIds().indexOf(inputSourceId).takeIf { it >= 0 } ?: 0).toLong() + 1L

    private fun session(inputSourceId: String): InputSession {
        val key = module to inputSourceId
        sessions[key]?.let { return it }
        val input = flows.monitorFlow(CaptureInputPort.id, inputSourceId).open()
        lateinit var created: InputSession
        val control = WorldMonitorCaptureControl(input) { enabled ->
            if (enabled) {
                val result = runBlocking { input.setReceiving(true) }
                check(result.success) { result.message ?: "监听收包控制失败" }
                created.scanJob = scope.async {
                    input.packets.collect { record ->
                        if (created.control.accept(record)) scanChanged.set(true)
                    }
                }
            } else {
                val job = created.scanJob
                created.scanJob = null
                scanChanged.set(true)
                if (job != null) {
                    try {
                        val result = runBlocking { input.setReceiving(false) }
                        runBlocking { job.await() }
                        check(result.success) { result.message ?: "停止扫描收包失败" }
                    } finally {
                        job.cancel()
                    }
                }
            }
        }
        created = InputSession(module, inputSourceId, inputSourceNumber(inputSourceId), input, control)
        sessions[key] = created
        return created
    }

    private fun startReader(session: InputSession, recorder: CaptureRecorder) {
        if (session.reader != null) return
        val input = flows.monitorFlow(CaptureInputPort.id, session.inputSourceId).open()
        try {
            val result = runBlocking { input.setReceiving(true) }
            check(result.success) { result.message ?: "监听收包控制失败" }
        } catch (failure: Throwable) {
            input.close()
            throw failure
        }
        val job = scope.async {
            input.packets.collect { record ->
                diagnostics.frame.measure(frameLock) {
                    recorder.acceptFrame(session.source, record.header, record.bytes, 0, record.bytes.size)
                }
            }
        }
        val reader = RecordingReader(input, job)
        session.reader = reader
        session.readerError = null
        job.invokeOnCompletion { cause ->
            if (!reader.stopping && cause !is CancellationException) scope.launch {
                if (cause != null && runCatching { input.state.value }.isSuccess) {
                    failRecording(recorder, cause, reader)
                } else {
                    readerEnded(session, reader, recorder)
                }
            }
        }
    }

    // 网卡管理器重建包源时，旧文件也会读到末尾。只替换当前订阅，不能复活已停止的录制。
    private fun readerEnded(session: InputSession, reader: RecordingReader, recorder: CaptureRecorder) {
        val failure = synchronized(recordingLock) {
            synchronized(lock) {
                if (!available || session.reader !== reader || !recorder.recording || recorders[module] !== recorder) return
                session.reader = null
                reader.input.close()
                runCatching {
                    if (session.inputSourceId in inputSourceIds()) startReader(session, recorder)
                }.exceptionOrNull()?.also { session.readerError = it.message ?: "重新接入监听输入失败" }
            }
        }
        if (failure != null) reportError("重新接入监听输入", failure)
        onChanged()
    }

    private fun closeSession(key: Pair<Long, String>) {
        val input = sessions.remove(key) ?: return
        input.reader?.let { reader ->
            input.reader = null
            reader.stopping = true
            reader.job.cancel()
            reader.input.close()
        }
        runCatching { input.control.close() }
        runCatching { input.input.close() }
    }

    private fun failRecording(recorder: CaptureRecorder, error: Throwable, reader: RecordingReader? = null) {
        synchronized(recordingLock) {
            synchronized(lock) {
                if (recorders[module] !== recorder || !recorder.recording) return
                if (reader != null && sessions.values.none { it.reader === reader }) return
                fileErrors[module] = error.message ?: "录制写入失败"
            }
            runCatching { stopRecording() }
        }
        reportError("录制写入失败", error)
        onChanged()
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
        if (module in scans && sessions.values.none { it.scanJob != null }) {
            scans.remove(module)
            scanChanged.set(true)
        }
    }

    fun setRecording(enabled: Boolean) = synchronized(recordingLock) {
        if (!enabled) {
            stopRecording()
            return@synchronized
        }
        try {
            synchronized(lock) {
                check(available) { "容器维护中" }
                val recorder = recorders.getOrPut(module) {
                    val library = terminalManager.resolveTerminalBinaryForContainerManager().resolveSibling("libpcapparser.so")
                    val cacheRoot = if (android.os.Process.myUid() == 0) {
                        java.io.File(terminalManager.rootfsPathForFifo(), "tmp")
                    } else java.io.File("/data/local/tmp")
                    try {
                        NativeWorldCaptureRecorder(module, library, cacheRoot, savedNetworks, reportError, onChanged)
                    } catch (error: LinkageError) {
                        throw IllegalStateException("加载原生监听解析器失败", error)
                    }
                }
                recorder.start()
                fileErrors.remove(module)
                inputSourceIds().forEach {
                    val input = session(it)
                    startReader(input, recorder)
                    input.control.recordingStarted()
                }
                refreshLocked()
            }
        } catch (error: Exception) {
            runCatching { stopRecording() }.onFailure { error.addSuppressed(it) }
            throw error
        }
    }

    // 先固定全部输入的截止位置，再等待消费。等待期间扫描调度和状态查询仍能使用会话锁。
    private fun stopRecording() {
        val recorder = synchronized(lock) { recorders[module] } ?: return
        val readers = synchronized(lock) {
            sessions.values.mapNotNull { it.reader }.onEach { it.stopping = true }
        }
        var failure: Throwable? = null
        fun failed(error: Throwable) {
            val previous = failure
            if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
        }
        for (reader in readers) {
            try {
                val result = runBlocking { reader.input.setReceiving(false) }
                // 后端在停止命令失败时也会固定文件边界，仍要读完再报告异常。
                if (!result.success) failed(IllegalStateException(result.message ?: "停止监听收包失败"))
            } catch (error: Exception) {
                failed(error)
                runCatching { reader.input.close() }.onFailure(::failed)
            }
        }
        for (reader in readers) {
            runCatching { runBlocking { reader.job.await() } }.onFailure(::failed)
            runCatching { reader.input.close() }.onFailure(::failed)
        }
        runCatching { recorder.stop() }.onFailure(::failed)
        synchronized(lock) {
            sessions.values.forEach {
                it.reader = null
                it.readerError = null
            }
            failure?.let { fileErrors[module] = it.message ?: "录制写入失败" }
        }
        failure?.let { throw it }
    }

    fun clear(action: WorldAction, argument: String) = synchronized(recordingLock) {
        val recorder = requireRecorder()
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

    fun state(): WorldCaptureState {
        val recorder = synchronized(lock) { recorders[module] }
        val range = recorder?.range()
        val entityCounts = recorder?.entityCounts()
        val bytes = recorder?.bytes() ?: 0L
        return diagnostics.state.measure(lock) {
            val inputs = inputSourceIds()
            val names = inputs.map(::inputLabel)
            val states = inputs.associateWith { runCatching { session(it).control.state() }.getOrNull() }
            WorldCaptureState(
                recording = recorder?.recording == true,
                clearProgress = recorder?.clearProgress(),
                bytes = bytes,
                sources = names,
                activeSources = inputs.filter { sessions[module to it]?.active == true }.map(::inputLabel),
                errors = buildMap {
                    fileErrors[module]?.let { put("录制", it) }
                    recorder?.analysisError?.let { put("解析", it) }
                    for (inputSourceId in inputs) {
                        val input = sessions[module to inputSourceId]
                        (input?.readerError ?: input?.error ?: states[inputSourceId]?.error)
                            ?.let { put(inputLabel(inputSourceId), it) }
                    }
                },
                communicationSession = range?.sessionGeneration ?: 0L,
                latestCommunicationId = range?.latestId ?: 0L,
                accessPointCount = entityCounts?.first ?: 0,
                disconnectionCount = entityCounts?.second ?: 0,
                metadataRevision = entityCounts?.third ?: 0L,
                channels = inputs.associate { inputLabel(it) to states[it]?.channels.orEmpty() },
                frequencies = inputs.mapNotNull { source ->
                    states[source]?.frequency?.let { inputLabel(source) to it }
                }.toMap(),
                hopping = inputs.filter { states[it]?.hopping == true }.map(::inputLabel),
                scanning = states.values.any { it?.scanning == true },
                networks = states.values.flatMap { it?.networks.orEmpty() }
                    .groupBy { it.bssid to it.frequency }.values.map { rows -> rows.maxBy { it.level } },
            )
        }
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

    private fun requireRecorder() = diagnostics.lookup.measure(lock) {
        requireNotNull(recorders[module]) { "该模块尚未录制" }
    }

    fun exportRecord(bssid: String, device: String, handshake: String, disconnection: String, subtypes: Array<String>) =
        requireRecorder().exportRecord(bssid, device, handshake, disconnection, subtypes)

    fun export(): ParcelFileDescriptor = requireRecorder().export()

    private fun dispose(id: Long) {
        fileErrors.remove(id)
        val recorder = recorders.remove(id) ?: return
        finalizers.execute {
            try { recorder.close() } catch (error: Exception) { reportError("结束监听模块$id", error) }
        }
    }

    override fun close() {
        try {
            setContainerAvailable(false)
        } finally {
            executor.shutdownNow()
            finalizers.shutdown()
            scope.cancel()
        }
    }
}
