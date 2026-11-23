package io.github.bszapp.wifitoolbox.service

import android.net.wifi.WifiConfiguration
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldCaptureState
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class WorldCapturePool(
    private val router: WorldRouter,
    private val monitors: WorldMonitorConnections,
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
    private val streams = mutableMapOf<MonitorRoute, AutoCloseable>()
    private val sourceErrors = mutableMapOf<MonitorRoute, String>()
    private val retryAt = mutableMapOf<MonitorRoute, Long>()
    private val fileErrors = mutableMapOf<Long, String>()
    private data class Subscription(val module: Long, val input: MonitorInput)
    private var subscriptions = emptyMap<MonitorRoute, List<Subscription>>()
    private var available = true
    private val lock = Any()

    fun activitySummary(): String? = synchronized(lock) {
        recorders.filterValues { it.recording }.keys.takeIf { it.isNotEmpty() }?.joinToString("，") { "监听模式（$it）录制中" }
    }

    fun setContainerAvailable(value: Boolean) = synchronized(lock) {
        available = value
        if (!value) {
            scans.clear()
            pump()
            streams.keys.toList().forEach(::closeStream)
            recorders.keys.toList().forEach { id ->
                dispose(id)
            }
            subscriptions = emptyMap()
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
        val failures = buildMap {
            putAll(fileErrors)
            for ((module, recorder) in recorders) recorder.analysisError?.let { put(module, it) }
            for ((source, targets) in subscriptions) {
                val message = sourceErrors[source] ?: runCatching { monitors.state(source).error }.getOrNull() ?: continue
                targets.forEach { putIfAbsent(it.module, it.input.label + "，" + message) }
            }
            for (module in scans) {
                router.captureInputs(router.id, module).forEach { input ->
                    runCatching { monitors.state(input.route).error }.getOrNull()?.let { putIfAbsent(module, it) }
                }
            }
        }
        router.captureFailures(failures)
        if (!available) return@synchronized
        if (recorders.isEmpty() && streams.isEmpty() && scans.isEmpty()) return@synchronized
        for ((id, recorder) in recorders) {
            try { recorder.settleClear() } catch (error: Exception) { writeFailed(id, error) }
        }
        val world = router.snapshot()
        for (module in scans.toList()) {
            val inputs = runCatching { router.captureInputs(world.worldId, module) }.getOrElse { emptyList() }
            if (inputs.none { runCatching { monitors.state(it.route).scanning }.getOrDefault(false) }) scans.remove(module)
        }
        val ids = world.modules.filter { it.recipe == WorldRecipe.CAPTURE }.mapTo(hashSetOf()) { it.id }
        // 交付已收到的旧路径数据，再整体替换订阅。下一批帧只经过新的线路。
        pump()
        (recorders.keys - ids).forEach(::dispose)
        val revision = router.snapshot().revision
        if (lastRevision == revision && retryAt.isEmpty()) return@synchronized
        lastRevision = revision
        val desired = recorders.filterValues { it.recording }.flatMap { (module, _) ->
            router.captureInputs(world.worldId, module).map { Subscription(module, it) }
        }.groupBy { it.input.route }
        subscriptions = desired
        (streams.keys - desired.keys).forEach(::closeStream)
        retryAt.keys.retainAll(desired.keys)
        sourceErrors.keys.retainAll(desired.keys)
        val now = android.os.SystemClock.elapsedRealtime()
        for (source in desired.keys) {
            if (source in streams || (retryAt[source] ?: 0L) > now) continue
            try {
                streams[source] = monitors.subscribe(source, object : WorldMonitorConnections.Sink {
                    override fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int) {
                        synchronized(lock) {
                            for (target in subscriptions[source].orEmpty()) {
                                val recorder = recorders[target.module]?.takeIf { it.recording } ?: continue
                                try { recorder.acceptFrame(header, bytes, offset, length) }
                                catch (error: Exception) { writeFailed(target.module, error) }
                            }
                        }
                    }
                })
                sourceErrors.remove(source)
                retryAt.remove(source)
            } catch (error: Exception) {
                sourceErrors[source] = error.message ?: "监听源启动失败"
                retryAt[source] = now + 3000
            }
        }
    }

    private fun closeStream(source: MonitorRoute) {
        try { streams.remove(source)?.close() } catch (error: Exception) { reportError("关闭监听流", error) }
    }

    private fun writeFailed(module: Long, error: Exception) {
        lastRevision = -1
        fileErrors[module] = error.message ?: "录制写入失败"
        runCatching { recorders[module]?.stop() }
        reportError("录制写入失败", error)
    }

    private fun pump() {
        for ((module, recorder) in recorders) {
            try { recorder.flush() } catch (error: Exception) { writeFailed(module, error) }
        }
    }

    fun setRecording(worldId: String, id: Long, enabled: Boolean) = synchronized(lock) {
        router.captureInputs(worldId, id)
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
        refresh()
    }

    fun clear(worldId: String, id: Long, action: WorldAction, argument: String) = synchronized(lock) {
        val recorder = requireRecorder(worldId, id)
        pump()
        when (action) {
            WorldAction.CLEAR_CAPTURE, WorldAction.CLEAR_NON_HANDSHAKE -> recorder.clear(action == WorldAction.CLEAR_NON_HANDSHAKE)
            WorldAction.INTERRUPT_CLEAR -> recorder.interruptClear(argument.toLong())
            else -> error("未知的清理操作")
        }
    }

    fun monitorCommand(worldId: String, module: Long, action: WorldAction, argument: String, label: String) = synchronized(lock) {
        check(available) { "容器维护中" }
        val inputs = router.captureInputs(worldId, module)
        if (action == WorldAction.MONITOR_SCAN) {
            require(inputs.isNotEmpty()) { "没有有效监听输入" }
            scans.add(module)
            var failure: Exception? = null
            for (input in inputs) {
                try { monitors.command(input.route, WorldAction.MONITOR_SCAN) } catch (error: Exception) { failure = error }
            }
            failure?.let { throw it }
        } else {
            val route = inputs.firstOrNull { it.label == label }?.route ?: error("该监听输入已失效")
            when (action) {
                WorldAction.MONITOR_CHANNELS, WorldAction.MONITOR_HOP, WorldAction.MONITOR_FREQUENCY ->
                    monitors.command(route, action, argument)
                else -> error("未知信道操作")
            }
        }
    }

    fun recording(module: Long) = synchronized(lock) { recorders[module]?.recording == true }
    fun recordingError(module: Long) = synchronized(lock) { fileErrors[module] }
    fun clearProgress(module: Long) = synchronized(lock) { recorders[module]?.clearProgress() }

    fun scanning(module: Long): Boolean = synchronized(lock) { module in scans }

    fun state(worldId: String, id: Long): WorldCaptureState = synchronized(lock) {
        val names = router.captureInputs(worldId, id)
        val recorder = recorders[id]
        val range = recorder?.range()
        WorldCaptureState(
            recording = recorder?.recording == true,
            clearProgress = recorder?.clearProgress(),
            bytes = recorder?.bytes() ?: 0L,
            sources = names.map { it.label },
            activeSources = names.filter { recorder?.recording == true && it.route in streams }.map { it.label },
            errors = buildMap {
                fileErrors[id]?.let { put("录制", it) }
                recorder?.analysisError?.let { put("解析", it) }
                for (input in names) (sourceErrors[input.route] ?: runCatching { monitors.state(input.route).error }.getOrNull())
                    ?.let { put(input.label, it) }
            },
            communicationSession = range?.sessionGeneration ?: 0L,
            latestCommunicationId = range?.latestId ?: 0L,
            accessPoints = emptyList(),
            channels = names.associate { it.label to runCatching { monitors.state(it.route).channels }.getOrDefault(emptyList()) },
            frequencies = names.mapNotNull { i -> runCatching { monitors.state(i.route).frequency }.getOrNull()?.let { i.label to it } }.toMap(),
            hopping = names.filter { runCatching { monitors.state(it.route).hopping }.getOrDefault(false) }.map { it.label },
            scanning = names.any { runCatching { monitors.state(it.route).scanning }.getOrDefault(false) },
            networks = names.flatMap { runCatching { monitors.state(it.route).networks }.getOrDefault(emptyList()) }
                .groupBy { it.bssid to it.frequency }.values.map { rows -> rows.maxBy { it.level } },
        )
    }

    fun changes(worldId: String, id: Long, session: Long, revision: Long) =
        requireRecorder(worldId, id).changes(session, revision)

    fun records(worldId: String, id: Long, session: Long, ranges: LongArray, filter: String) =
        requireRecorder(worldId, id).records(session, ranges, filter)
    fun search(worldId: String, id: Long, session: Long, keyword: String, after: Long, through: Long) =
        requireRecorder(worldId, id).search(session, keyword, after, through)
    fun updates(worldId: String, id: Long, after: Long) = requireRecorder(worldId, id).updates(after)

    fun detail(worldId: String, id: Long, session: Long, bssid: String, mac: String, record: String, cursor: Long, channel: String) =
        requireRecorder(worldId, id).detail(session, bssid, mac, record, cursor, channel)

    private fun requireRecorder(worldId: String, id: Long) = synchronized(lock) {
        router.captureInputs(worldId, id)
        requireNotNull(recorders[id]) { "该模块尚未录制" }
    }

    fun exportRecord(worldId: String, id: Long, bssid: String, device: String, handshake: String, disconnection: String, subtypes: Array<String>) =
        requireRecorder(worldId, id).exportRecord(bssid, device, handshake, disconnection, subtypes)

    fun export(worldId: String, id: Long): ParcelFileDescriptor = synchronized(lock) {
        router.captureInputs(worldId, id)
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
            pump()
            streams.keys.toList().forEach(::closeStream)
            recorders.keys.toList().forEach(::dispose)
        }
        try { finalizers.submit {}.get() } finally { finalizers.shutdown() }
    }
}
