package io.github.bszapp.wifitoolbox.service

import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldScan
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 网卡管理器模块持有managed或monitor配方所需的唯一底层资源。 */
internal class WorldSupplicantPool(
    private val router: WorldRouter,
    private val terminals: TerminalManager,
    private val deviceName: () -> String,
) : AutoCloseable {
    internal interface MonitorFrameSink {
        fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int)
    }

    internal data class MonitorState(
        val channels: List<io.github.bszapp.wifitoolbox.contract.wifilist.MonitorChannel>,
        val frequency: Int?,
        val hopping: Boolean,
        val scanning: Boolean,
        val networks: List<io.github.bszapp.wifitoolbox.contract.world.WorldNetwork>,
        val error: String?,
        val active: Boolean,
    )

    private data class ManagedSession(
        val input: ManagerInput,
        val controller: ManagedCardSession,
        var state: WorldScan? = null,
    )

    private data class MonitorSession(
        val input: ManagerInput,
        val radio: WorldMonitorRadio,
        var stream: WorldMonitorStream? = null,
        val observers: LinkedHashSet<MonitorFrameSink> = linkedSetOf(),
    )

    private val lock = Any()
    private val managedSessions = mutableMapOf<Long, ManagedSession>()
    private val monitorSessions = mutableMapOf<Long, MonitorSession>()
    private val errors = mutableMapOf<Long, String>()
    private var available = true
    private val executor = Executors.newSingleThreadScheduledExecutor { job ->
        Thread(job, "world-card-managers").apply { isDaemon = true }
    }
    private val monitorExecutor = Executors.newSingleThreadScheduledExecutor { job ->
        Thread(job, "world-monitor-managers").apply { isDaemon = true }
    }
    private val silentSink = object : ManagedEventSink {
        override fun ensureRunning() = Unit
        override fun userLog(text: String, time: Long) = Unit
    }

    fun start(dispatch: (() -> Unit) -> Unit) {
        executor.scheduleWithFixedDelay({
            try { dispatch(::synchronize) }
            catch (error: Throwable) { Log.e("WorldSupplicantPool", "更新网卡管理器状态失败", error) }
        }, 0, 750, TimeUnit.MILLISECONDS)
        monitorExecutor.scheduleWithFixedDelay({
            try { pumpMonitor() }
            catch (error: Throwable) { Log.e("WorldSupplicantPool", "读取monitor数据失败", error) }
        }, 0, 60, TimeUnit.MILLISECONDS)
    }

    fun setContainerAvailable(value: Boolean) = synchronized(lock) {
        available = value
        if (!value) {
            managedSessions.keys.toList().forEach(::disposeManaged)
            monitorSessions.keys.toList().forEach(::disposeMonitor)
        }
        errors.clear()
        publish()
    }

    fun detachInvalid() = synchronized(lock) {
        val inputs = router.managerInputs()
        managedSessions.keys.toList().forEach { id ->
            if (inputs[id] != managedSessions[id]?.input || inputs[id]?.mode != 2) disposeManaged(id)
        }
        monitorSessions.keys.toList().forEach { id ->
            if (inputs[id] != monitorSessions[id]?.input || inputs[id]?.mode != 6) disposeMonitor(id)
        }
        publish()
    }

    private fun synchronize() {
        val refresh = mutableListOf<Pair<Long, ManagedSession>>()
        synchronized(lock) {
            if (!available) return
            val inputs = router.managerInputs()
            managedSessions.keys.toList().forEach { id ->
                if (inputs[id] != managedSessions[id]?.input || inputs[id]?.mode != 2) disposeManaged(id)
            }
            monitorSessions.keys.toList().forEach { id ->
                if (inputs[id] != monitorSessions[id]?.input || inputs[id]?.mode != 6) disposeMonitor(id)
            }
            for ((id, input) in inputs) {
                if (input.mode == 2 && managedSessions[id] == null) {
                    try {
                        val controller = ManagedCardSession(terminals, input.name, deviceName)
                        controller.start()
                        managedSessions[id] = ManagedSession(input, controller)
                        errors.remove(id)
                    } catch (error: Throwable) {
                        errors[id] = error.message ?: "网卡管理会话启动失败"
                    }
                } else if (input.mode == 6 && monitorSessions[id] == null) {
                    monitorSessions[id] = MonitorSession(input, WorldMonitorRadio(terminals, input.name))
                }
            }
            refresh += managedSessions.map { it.key to it.value }
            publish()
        }
        refresh.forEach { (id, session) ->
            runCatching { session.controller.execute(ManagedRequest.ReadState, silentSink) as ManagedResult.State }
                .onSuccess { state -> synchronized(lock) {
                    if (managedSessions[id] === session) {
                        session.state = state.value
                        errors.remove(id)
                        publish()
                    }
                } }
                .onFailure { error -> synchronized(lock) {
                    if (managedSessions[id] === session) errors[id] = error.message ?: "读取网卡状态失败"
                    publish()
                } }
        }
    }

    private fun publish() {
        val ready = managedSessions.mapValues { it.value.input } + monitorSessions.mapValues { it.value.input }
        router.managerState(if (available) ready else emptyMap(), errors.toMap())
    }

    fun state(id: Long): WorldScan? = synchronized(lock) { managedSessions[id]?.state }

    fun execute(id: Long, request: ManagedRequest, sink: ManagedEventSink): ManagedResult {
        val session = synchronized(lock) {
            requireNotNull(managedSessions[id]) { "网卡管理器尚未进入managed配方" }
        }
        val result = session.controller.execute(request, sink)
        val refreshed = when (result) {
            is ManagedResult.State -> result.value
            is ManagedResult.Connection -> if (result.outcome == ManagedConnectionOutcome.SUCCESS) runCatching {
                (session.controller.execute(ManagedRequest.ReadState, silentSink) as ManagedResult.State).value
            }.getOrNull() else null
            ManagedResult.Accepted -> runCatching {
                (session.controller.execute(ManagedRequest.ReadState, silentSink) as ManagedResult.State).value
            }.getOrNull()
            is ManagedResult.Wps -> null
        }
        synchronized(lock) {
            if (managedSessions[id] === session && refreshed != null) {
                session.state = refreshed
                publish()
            }
        }
        return result
    }

    fun validAddress(address: String) = address.matches(Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) &&
        address != "00:00:00:00:00:00" && address.take(2).toInt(16) and 1 == 0

    fun containerInstalled() = terminals.isContainerSystemInstalled()
    fun hasContainerFile(path: String) = terminals.hasRootfsFile(path)

    private fun disposeManaged(id: Long) {
        runCatching { managedSessions.remove(id)?.controller?.close() }
            .onFailure { Log.e("WorldSupplicantPool", "关闭managed会话失败", it) }
    }

    private fun disposeMonitor(id: Long) {
        val session = monitorSessions.remove(id) ?: return
        runCatching { session.stream?.close() }
        runCatching { session.radio.close() }
    }

    private fun pumpMonitor() {
        val snapshot = synchronized(lock) {
            monitorSessions.mapNotNull { (id, session) ->
                session.stream?.let { Triple(id, it, session.observers.toList()) }
            }
        }
        val alive = terminals.aliveSnapshot().terminalIds
        for ((id, stream, observers) in snapshot) {
            try {
                stream.drain { header, bytes, offset, length ->
                    observers.forEach { it.frame(header, bytes, offset, length) }
                }
                check(stream.terminal in alive) { "monitor采集进程已退出" }
            } catch (error: Throwable) {
                synchronized(lock) {
                    val session = monitorSessions[id]
                    if (session?.stream === stream) {
                        runCatching { stream.close() }
                        session.stream = null
                        errors[id] = error.message ?: "monitor数据流读取失败"
                        publish()
                    }
                }
            }
        }
    }

    fun observeMonitor(id: Long, sink: MonitorFrameSink): AutoCloseable = synchronized(lock) {
        val session = requireNotNull(monitorSessions[id]) { "网卡控制器尚未进入monitor配方" }
        session.observers.add(sink)
        if (session.stream == null) {
            session.stream = WorldMonitorStream.open(terminals, session.input.name)
            session.radio.setReceiving(true)
            errors.remove(id)
        }
        AutoCloseable {
            synchronized(lock) {
                val current = monitorSessions[id] ?: return@synchronized
                current.observers.remove(sink)
                if (current.observers.isEmpty()) {
                    runCatching { current.stream?.close() }
                    current.stream = null
                    current.radio.setReceiving(false)
                }
            }
        }
    }

    fun monitorCommand(id: Long, action: WorldAction, argument: String) = synchronized(lock) {
        val session = requireNotNull(monitorSessions[id]) { "网卡控制器尚未进入monitor配方" }
        when (action) {
            WorldAction.MONITOR_CHANNELS -> session.radio.initialize()
            WorldAction.MONITOR_SCAN -> session.radio.scan()
            WorldAction.MONITOR_HOP -> session.radio.configure(
                if (argument == "false") MonitorCapturePlan.Stopped else MonitorCapturePlan.Hopping,
            )
            WorldAction.MONITOR_FREQUENCY -> session.radio.configure(MonitorCapturePlan.Fixed(argument.toInt()))
            else -> error("未知monitor控制操作")
        }
    }

    fun monitorState(id: Long): MonitorState = synchronized(lock) {
        val session = requireNotNull(monitorSessions[id]) { "网卡控制器尚未进入monitor配方" }
        MonitorState(
            session.radio.channels, session.radio.frequency, session.radio.hopping, session.radio.scanning,
            session.radio.networks(), errors[id] ?: session.radio.error, session.stream != null,
        )
    }

    override fun close() {
        executor.shutdownNow()
        monitorExecutor.shutdownNow()
        synchronized(lock) {
            available = false
            managedSessions.keys.toList().forEach(::disposeManaged)
            monitorSessions.keys.toList().forEach(::disposeMonitor)
        }
    }
}
