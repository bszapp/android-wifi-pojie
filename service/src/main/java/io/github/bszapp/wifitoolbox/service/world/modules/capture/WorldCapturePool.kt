package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.service.*

import android.net.wifi.WifiConfiguration
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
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
    private val recorders = mutableMapOf<Long, NativeWorldCaptureRecorder>()
    private var parser: Deferred<NativeWorldCaptureRecorder>? = null
    private var receiving = false
    // 每个输入只保存最后一个待读完的任务。下一次录制立即写入文件，按原顺序解析。
    private val tails = mutableMapOf<String, Deferred<Unit>>()
    private val draining = mutableSetOf<RecordingReader>()
    private var parserOptions = CaptureParserOptions()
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
    private var channelWake: java.util.concurrent.ScheduledFuture<*>? = null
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
        if (receiving) "监听模式（$module）录制中" else null
    }

    fun setContainerAvailable(value: Boolean) = synchronized(recordingLock) {
        if (!value) runCatching { stopRecording() }.onFailure { reportError("结束监听录制", it) }
        synchronized(lock) {
            available = value
            if (!value) {
                scans.clear()
                sessions.keys.toList().forEach(::closeSession)
                dispose(module)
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
    }

    // Only schedule the next real channel change. With no active scan or hopping
    // the executor sleeps indefinitely.
    private fun scheduleChannels() {
        channelWake?.cancel(false)
        channelWake = null
        if (!available || executor.isShutdown) return
        val at = sessions.values.mapNotNull { it.control.nextDeadline() }.minOrNull() ?: return
        channelWake = executor.schedule({
            diagnostics.pump.measure(lock) {
                if (available) {
                    pump()
                    scheduleChannels()
                }
            }
            onChanged()
        }, (at - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
    }

    private fun scanNotice() {
        if (scanChanged.compareAndSet(false, true) && !executor.isShutdown) {
            executor.schedule({
                scanChanged.set(false)
                onChanged()
            }, 250, TimeUnit.MILLISECONDS)
        }
    }

    private fun sendInputState() = synchronized(lock) {
        val recorder = recorders[module] ?: return@synchronized
        val unread = sessions.values.sumOf { it.reader?.input?.unreadBytes ?: 0L } +
            draining.sumOf { it.input.unreadBytes }
        recorder.updateInput(inputState(), unread)
    }

    private fun parserChanged() {
        sendInputState()
        onChanged()
    }

    fun refresh() = synchronized(recordingLock) { synchronized(lock) { refreshLocked() } }

    private fun refreshLocked() {
        if (!available) return
        if (!receiving && recorders.isEmpty() && sessions.isEmpty() && scans.isEmpty()) return
        val inputs = inputSourceIds()
        // 录制文件和解析状态属于监听模块自身。MONITOR输出可能在网卡切换模式或
        // 管理会话重建期间瞬时消失，此时只撤下输入会话，保留模块的录制器和数据。
        val valid = inputs.map { module to it }.toSet()
        (sessions.keys - valid).forEach(::closeSession)
        valid.forEach { (_, inputSourceId) ->
            val input = session(inputSourceId)
            if (receiving) startReader(input, checkNotNull(parser))
        }
        if (channelWake == null) scheduleChannels()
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
                        if (created.control.accept(record)) scanNotice()
                    }
                }
            } else {
                val job = created.scanJob
                created.scanJob = null
                scanNotice()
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

    private fun startReader(session: InputSession, task: Deferred<NativeWorldCaptureRecorder>) {
        if (session.reader != null) return
        val input = flows.monitorFlow(CaptureInputPort.id, session.inputSourceId).open()
        try {
            val result = runBlocking { input.setReceiving(true) }
            check(result.success) { result.message ?: "监听收包控制失败" }
        } catch (failure: Throwable) {
            input.close()
            throw failure
        }
        val previous = tails[session.inputSourceId]
        val job = scope.async {
            previous?.join()
            val recorder = task.await()
            input.packets.collect { record ->
                diagnostics.frame.measure(frameLock) {
                    recorder.acceptFrame(session.source, record)
                }
            }
            recorder.flush()
        }
        val reader = RecordingReader(input, job)
        session.reader = reader
        session.readerError = null
        job.invokeOnCompletion { cause ->
            if (!reader.stopping && cause !is CancellationException) scope.launch {
                if (cause != null && runCatching { input.state.value }.isSuccess) {
                    failRecording(task, cause, reader)
                } else {
                    readerEnded(session, reader, task)
                }
            }
        }
    }

    // 网卡管理器重建包源时，旧文件也会读到末尾。只替换当前订阅，不能复活已停止的录制。
    private fun readerEnded(session: InputSession, reader: RecordingReader, task: Deferred<NativeWorldCaptureRecorder>) {
        val failure = synchronized(recordingLock) {
            synchronized(lock) {
                if (!available || session.reader !== reader || !receiving || parser !== task) return
                session.reader = null
                reader.input.close()
                runCatching {
                    if (session.inputSourceId in inputSourceIds()) startReader(session, task)
                }.exceptionOrNull()?.also { session.readerError = it.message ?: "重新接入监听输入失败" }
            }
        }
        if (failure != null) reportError("重新接入监听输入", failure)
        onChanged()
    }

    private fun closeSession(key: Pair<Long, String>) {
        val input = sessions.remove(key) ?: return
        detach(input)?.let { (id, reader) ->
            runCatching { freeze(id, reader) }.onFailure { reportError("结束监听输入", it) }
        }
        runCatching { input.control.close() }
        runCatching { input.input.close() }
    }

    private fun failRecording(task: Deferred<NativeWorldCaptureRecorder>, error: Throwable, reader: RecordingReader? = null) {
        synchronized(recordingLock) {
            synchronized(lock) {
                if (parser !== task || !receiving) return
                if (reader != null && sessions.values.none { it.reader === reader }) return
                fileErrors[module] = error.message ?: "录制写入失败"
                if (task.isCancelled) parser = null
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
            scanNotice()
        }
    }

    private fun inputState(): String = synchronized(lock) {
        when {
            tails.isNotEmpty() -> "backlog"
            !receiving -> "finished"
            sessions.values.any { (it.reader?.input?.unreadBytes ?: 0L) > 0L } -> "backlog"
            else -> "current"
        }
    }

    private fun prepareParser(): Deferred<NativeWorldCaptureRecorder> {
        parser?.takeUnless { it.isCancelled }?.let { return it }
        val task = scope.async(start = CoroutineStart.LAZY) {
            val library = terminalManager.resolveTerminalBinaryForContainerManager().resolveSibling("libpcapparser.so")
            val cacheRoot = if (android.os.Process.myUid() == 0) {
                java.io.File(terminalManager.rootfsPathForFifo(), "tmp")
            } else java.io.File("/data/local/tmp")
            val recorder = try {
                NativeWorldCaptureRecorder(module, library, cacheRoot, savedNetworks, reportError, ::parserChanged, ::inputState)
            } catch (error: LinkageError) {
                throw IllegalStateException("加载原生监听解析器失败", error)
            }
            synchronized(lock) {
                if (available) {
                    if (parserOptions != CaptureParserOptions()) recorder.configure(parserOptions)
                    recorders[module] = recorder
                    if (receiving) recorder.start()
                    sendInputState()
                }
            }
            recorder
        }
        parser = task
        task.invokeOnCompletion { error ->
            if (error != null && error !is CancellationException) scope.launch { failRecording(task, error) }
        }
        task.start()
        return task
    }

    fun setRecording(enabled: Boolean) = synchronized(recordingLock) {
        if (!enabled) {
            stopRecording()
            return@synchronized
        }
        try {
            synchronized(lock) {
                check(available) { "容器维护中" }
                receiving = true
                val task = prepareParser()
                recorders[module]?.start()
                fileErrors.remove(module)
                inputSourceIds().forEach {
                    val input = session(it)
                    startReader(input, task)
                    input.control.recordingStarted()
                }
                refreshLocked()
                sendInputState()
            }
        } catch (error: Exception) {
            runCatching { stopRecording() }.onFailure { error.addSuppressed(it) }
            throw error
        }
    }

    private fun detach(session: InputSession): Pair<String, RecordingReader>? {
        val reader = session.reader ?: return null
        reader.stopping = true
        session.reader = null
        session.readerError = null
        tails[session.inputSourceId] = reader.job
        draining.add(reader)
        return session.inputSourceId to reader
    }

    private fun freeze(id: String, reader: RecordingReader) {
        try {
            val result = runBlocking { reader.input.setReceiving(false) }
            check(result.success) { result.message ?: "停止监听收包失败" }
        } finally {
            // 旧任务只能回收自己的句柄，失败也不能停止已经重开的录制。
            reader.job.invokeOnCompletion { error ->
                synchronized(lock) { draining.remove(reader) }
                runCatching { reader.input.close() }.onFailure { reportError("关闭监听输入", it) }
                synchronized(lock) { if (tails[id] === reader.job) tails.remove(id) }
                sendInputState()
                if (error != null && error !is CancellationException) reportError("读取监听积压数据", error)
            }
        }
    }

    // 控制路径只等待收包源固定文件边界，解析、提交和关闭读者都由后台完成。
    private fun stopRecording() {
        val readers = synchronized(lock) {
            receiving = false
            recorders[module]?.stop()
            sessions.values.mapNotNull(::detach)
        }
        var failure: Throwable? = null
        fun failed(error: Throwable) {
            val previous = failure
            if (previous == null) failure = error else if (previous !== error) previous.addSuppressed(error)
        }
        sendInputState()
        for ((id, reader) in readers) runCatching { freeze(id, reader) }.onFailure(::failed)
        synchronized(lock) {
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
        scheduleChannels()
        failure?.let { throw it }
    }

    fun initializeChannels(label: String) = synchronized(lock) {
        selectedControl(label).initialize()
    }

    fun setHopping(label: String, enabled: Boolean) = synchronized(lock) {
        selectedControl(label).setHopping(enabled)
        scheduleChannels()
    }

    fun disableHopping(inputSourceId: String) = synchronized(lock) {
        sessions[module to inputSourceId]?.control?.setHopping(false)
    }

    fun setFrequency(label: String, frequency: Int) = synchronized(lock) {
        selectedControl(label).setFixedFrequency(frequency)
        scheduleChannels()
    }

    private fun selectedControl(label: String): WorldMonitorCaptureControl {
        val inputSourceId = inputSourceIds().firstOrNull { inputLabel(it) == label }
            ?: error("该监听输入已失效")
        return session(inputSourceId).control
    }

    fun recording(module: Long) = synchronized(lock) { module == this.module && receiving }
    fun recordingError(module: Long) = synchronized(lock) { fileErrors[module] }
    fun clearProgress(module: Long) = synchronized(lock) { recorders[module]?.clearProgress() }

    fun scanning(module: Long): Boolean = synchronized(lock) { module in scans }

    fun configure(options: CaptureParserOptions) {
        synchronized(lock) {
            recorders[module]?.configure(options)
            parserOptions = options
        }
        onChanged()
    }

    fun state(): WorldCaptureState {
        return diagnostics.state.measure(lock) {
            val recorder = recorders[module]
            val snapshot = recorder?.snapshot
            val inputs = inputSourceIds()
            val names = inputs.map(::inputLabel)
            val states = inputs.associateWith { runCatching { session(it).control.state() }.getOrNull() }
            WorldCaptureState(
                recording = receiving,
                parserOptions = parserOptions,
                backlogBytes = snapshot?.backlogBytes ?: 0L,
                frameBytes = snapshot?.frameBytes.orEmpty(),
                skippedBytes = snapshot?.skippedBytes ?: 0L,
                pointsVersion = snapshot?.pointsVersion ?: 0L,
                devicesVersion = snapshot?.devicesVersion ?: 0L,
                recordsVersion = snapshot?.recordsVersion ?: 0L,
                handshakesVersion = snapshot?.handshakesVersion ?: 0L,
                disconnectionsVersion = snapshot?.disconnectionsVersion ?: 0L,
                clearProgress = recorder?.clearProgress(),
                bytes = snapshot?.bytes ?: 0L,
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
                communicationSession = snapshot?.session ?: 0L,
                latestCommunicationId = snapshot?.latestId ?: 0L,
                accessPointCount = snapshot?.accessPoints ?: 0,
                disconnectionCount = snapshot?.disconnections ?: 0,
                metadataRevision = snapshot?.revision ?: 0L,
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

    fun window(request: CaptureReadWindow) = requireRecorder().window(request)
    fun options(request: CaptureReadOptions) = requireRecorder().options(request)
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
        recorders.remove(id)
        val task = parser
        parser = null
        val pending = tails.values.toList()
        finalizers.execute {
            try {
                runBlocking {
                    pending.forEach { it.join() }
                    task?.await()?.close()
                }
            } catch (error: Exception) { reportError("结束监听模块$id", error) }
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
