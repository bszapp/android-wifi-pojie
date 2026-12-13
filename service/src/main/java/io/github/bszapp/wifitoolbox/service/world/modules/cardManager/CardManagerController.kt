package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.service.*
import io.github.bszapp.wifitoolbox.service.world.flow.managed.*

import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerInputPort
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleRoutingState
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 网卡管理器模块持有managed或monitor配方所需的唯一底层资源。 */
internal class CardManagerController(
    private val module: Long,
    private val flows: WorldModuleFlows,
    private val terminals: TerminalManager,
    private val deviceName: () -> String,
) : AutoCloseable {
    private data class ManagerInput(val name: String, val mode: Int)
    internal interface MonitorFrameSink {
        fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int)
    }

    internal data class MonitorState(
        val channels: List<io.github.bszapp.wifitoolbox.contract.world.flow.MonitorChannel>,
        val channel: MonitorChannelSetting?,
    )

    private data class ManagedSession(
        val input: ManagerInput,
        val controller: ManagedCardSession,
        var state: ManagedState? = null,
    )

    private data class MonitorSession(
        val input: ManagerInput,
        val source: WorldMonitorSource,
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
            catch (error: Throwable) { Log.e("CardManagerController", "更新网卡管理器状态失败", error) }
        }, 0, 750, TimeUnit.MILLISECONDS)
        monitorExecutor.scheduleWithFixedDelay({
            try { pumpMonitor() }
            catch (error: Throwable) { Log.e("CardManagerController", "读取monitor数据失败", error) }
        }, 0, 60, TimeUnit.MILLISECONDS)
    }

    fun setContainerAvailable(value: Boolean) = synchronized(lock) {
        available = value
        if (!value) {
            managedSessions.keys.toList().forEach(::disposeManaged)
            monitorSessions.keys.toList().forEach(::disposeMonitor)
        }
        errors.clear()
    }

    fun detachInvalid() {
        val inputs = managerInputs()
        synchronized(lock) {
            // 拓扑或接口条件已经发生变化，允许重新判断此前确定性的接管失败。
            errors.clear()
            managedSessions.keys.toList().forEach { id ->
                val session = managedSessions[id] ?: return@forEach
                if (inputs[id] != session.input || inputs[id]?.mode != 2) {
                    disposeManaged(id)
                    errors.remove(id)
                } else if (!session.controller.isRunning()) {
                    disposeManaged(id)
                    errors.remove(id)
                }
            }
            monitorSessions.keys.toList().forEach { id ->
                val session = monitorSessions[id] ?: return@forEach
                if (inputs[id] != session.input || inputs[id]?.mode != 6) {
                    disposeMonitor(id)
                    errors.remove(id)
                } else if (!session.source.isRunning()) {
                    disposeMonitor(id)
                    errors.remove(id)
                }
            }
        }
    }

    private fun synchronize() {
        if (!synchronized(lock) { available }) return
        val inputs = managerInputs()
        val refresh = mutableListOf<Pair<Long, ManagedSession>>()
        synchronized(lock) {
            if (!available) return
            managedSessions.keys.toList().forEach { id ->
                val session = managedSessions[id] ?: return@forEach
                if (inputs[id] != session.input || inputs[id]?.mode != 2) {
                    disposeManaged(id)
                    errors.remove(id)
                } else if (!session.controller.isRunning()) {
                    disposeManaged(id)
                    errors.remove(id)
                }
            }
            monitorSessions.keys.toList().forEach { id ->
                val session = monitorSessions[id] ?: return@forEach
                if (inputs[id] != session.input || inputs[id]?.mode != 6) {
                    disposeMonitor(id)
                    errors.remove(id)
                } else if (!session.source.isRunning()) {
                    disposeMonitor(id)
                    errors.remove(id)
                }
            }
            for ((id, input) in inputs) {
                if (id in errors) continue
                if (input.mode == 2 && managedSessions[id] == null) {
                    val controller = ManagedCardSession(terminals, input.name, deviceName)
                    try {
                        controller.start()
                        managedSessions[id] = ManagedSession(input, controller)
                        errors.remove(id)
                    } catch (error: Throwable) {
                        runCatching { controller.close() }
                        recordTakeoverFailure(id, error)
                    }
                } else if (input.mode == 6 && monitorSessions[id] == null) {
                    val source = WorldMonitorSource(terminals, input.name)
                    try {
                        source.initialize()
                        monitorSessions[id] = MonitorSession(input, source)
                        errors.remove(id)
                    } catch (error: Throwable) {
                        runCatching { source.close() }
                        recordTakeoverFailure(id, error)
                    }
                }
            }
            refresh += managedSessions.map { it.key to it.value }
        }
        refresh.forEach { (id, session) ->
            runCatching { session.controller.tryReadState(silentSink) }
                .onSuccess { state -> if (state != null) synchronized(lock) {
                    if (managedSessions[id] === session) {
                        session.state = state.value
                        errors.remove(id)
                    }
                } }
                .onFailure { error -> synchronized(lock) {
                    if (managedSessions[id] === session) {
                        disposeManaged(id)
                        recordTakeoverFailure(id, error)
                    }
                } }
        }
    }

    private fun managerInputs(): Map<Long, ManagerInput> {
        val interfaces = runCatching { WirelessInterfaceNetlink.worldInterfaces() }.getOrDefault(emptyMap())
        val inputSourceId = flows.inputs(CardManagerInputPort.id)
            .singleOrNull { it.type == FlowType.INTERFACE }?.id ?: return emptyMap()
        val name = runCatching {
            flows.interfaceFlow(CardManagerInputPort.id, inputSourceId).interfaceName
        }
            .getOrNull() ?: return emptyMap()
        val mode = interfaces[name]?.mode ?: return emptyMap()
        return if (mode == 2 || mode == 6) mapOf(module to ManagerInput(name, mode)) else emptyMap()
    }

    fun routingState(): WorldModuleRoutingState = synchronized(lock) {
        val error = errors[module]
        val input = managedSessions[module]?.takeIf { it.controller.isRunning() }?.input
            ?: monitorSessions[module]?.takeIf { it.source.isRunning() }?.input
        WorldModuleRoutingState(
            available = available && error == null && input != null,
            outputName = input?.name,
            error = error,
        )
    }

    fun acceptsManaged(endpoint: Long): Boolean = synchronized(lock) {
        endpoint == module && available && errors[module] == null &&
            managedSessions[module]?.controller?.isRunning() == true
    }

    fun acceptsMonitor(endpoint: Long): Boolean = synchronized(lock) {
        endpoint == module && available && errors[module] == null &&
            monitorSessions[module]?.source?.isRunning() == true
    }

    fun state(id: Long): ManagedState? = synchronized(lock) { managedSessions[id]?.state }

    fun execute(id: Long, request: ManagedRequest, sink: ManagedEventSink): ManagedResult {
        val session = synchronized(lock) {
            requireNotNull(managedSessions[id]) { "网卡管理器尚未进入managed配方" }
        }
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val result = try {
            session.controller.execute(request, sink)
        } catch (error: Throwable) {
            synchronized(lock) {
                if (managedSessions[id] === session &&
                    (!session.controller.isRunning() || invalidatesControllerSession(error))) {
                    disposeManaged(id)
                    errors.remove(id)
                }
            }
            throw error
        }
        val requestFinishedAt = android.os.SystemClock.elapsedRealtime()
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
        val refreshFinishedAt = android.os.SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (managedSessions[id] === session && refreshed != null) {
                session.state = refreshed
            } else if (managedSessions[id] === session && !session.controller.isRunning()) {
                disposeManaged(id)
                errors.remove(id)
            }
        }
        if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
            Log.d(
                "WorldAuditPerfTest",
                "pool.end endpoint=$id request=${request.javaClass.simpleName} " +
                    "requestMs=${requestFinishedAt - startedAt} refreshMs=${refreshFinishedAt - requestFinishedAt} " +
                    "totalMs=${refreshFinishedAt - startedAt}",
            )
        }
        return result
    }

    fun cancelWps(id: Long): Boolean = synchronized(lock) {
        managedSessions[id]?.controller?.cancelActiveWps() == true
    }

    fun validAddress(address: String) = address.matches(Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) &&
        address != "00:00:00:00:00:00" && address.take(2).toInt(16) and 1 == 0

    fun containerInstalled() = terminals.isContainerSystemInstalled()
    fun hasContainerFile(path: String) = terminals.hasRootfsFile(path)

    private fun disposeManaged(id: Long) {
        runCatching { managedSessions.remove(id)?.controller?.close() }
            .onFailure { Log.e("CardManagerController", "关闭managed会话失败", it) }
    }

    private fun disposeMonitor(id: Long) {
        val session = monitorSessions.remove(id) ?: return
        runCatching { session.source.close() }
    }

    private fun pumpMonitor() {
        val snapshot = synchronized(lock) {
            monitorSessions.map { (id, session) -> Triple(id, session.source, session.observers.toList()) }
        }
        for ((id, source, observers) in snapshot) {
            try {
                source.drain { header, bytes, offset, length ->
                    observers.forEach { it.frame(header, bytes, offset, length) }
                }
            } catch (error: Throwable) {
                synchronized(lock) {
                    val session = monitorSessions[id]
                    if (session?.source === source) {
                        disposeMonitor(id)
                        recordTakeoverFailure(id, error)
                    }
                }
            }
        }
    }

    fun observeMonitor(id: Long, sink: MonitorFrameSink): AutoCloseable = synchronized(lock) {
        val session = requireNotNull(monitorSessions[id]) { "网卡控制器尚未进入monitor配方" }
        session.observers.add(sink)
        if (session.observers.size == 1) {
            try {
                session.source.setReceiving(true)
                errors.remove(id)
            } catch (failure: Throwable) {
                session.observers.remove(sink)
                if (!session.source.isRunning() || invalidatesControllerSession(failure)) {
                    disposeMonitor(id)
                    errors.remove(id)
                }
                throw failure
            }
        }
        AutoCloseable {
            synchronized(lock) {
                val current = monitorSessions[id] ?: return@synchronized
                try {
                    if (current.observers.size == 1 && sink in current.observers) {
                        current.source.setReceiving(false)
                        current.source.drain { header, bytes, offset, length ->
                            current.observers.forEach { it.frame(header, bytes, offset, length) }
                        }
                    }
                } catch (failure: Throwable) {
                    if (!current.source.isRunning() || invalidatesControllerSession(failure)) {
                        disposeMonitor(id)
                        errors.remove(id)
                    }
                    throw failure
                } finally {
                    current.observers.remove(sink)
                }
            }
        }
    }

    fun initializeMonitor(id: Long): MonitorState = synchronized(lock) {
        val session = requireNotNull(monitorSessions[id]) { "网卡控制器尚未进入monitor配方" }
        try {
            session.source.initialize()
            monitorState(id)
        } catch (failure: Throwable) {
            if (!session.source.isRunning() || invalidatesControllerSession(failure)) {
                disposeMonitor(id)
                errors.remove(id)
            }
            throw failure
        }
    }

    fun setMonitorFrequency(id: Long, frequency: Int, layout: MonitorChannelSetting) = synchronized(lock) {
        val session = requireNotNull(monitorSessions[id]) { "网卡控制器尚未进入monitor配方" }
        require(layout.primaryMhz == frequency) { "监听信道参数不一致" }
        try {
            val applied = session.source.setFrequency(frequency, layout.width, layout.center0Mhz, layout.center1Mhz)
            errors.remove(id)
            applied
        } catch (failure: Throwable) {
            if (!session.source.isRunning() || invalidatesControllerSession(failure)) {
                disposeMonitor(id)
                errors.remove(id)
            }
            throw failure
        }
    }

    fun monitorState(id: Long): MonitorState = synchronized(lock) {
        val session = requireNotNull(monitorSessions[id]) { "网卡控制器尚未进入monitor配方" }
        try {
            val state = session.source.state()
            MonitorState(state.channels, state.channel)
        } catch (failure: Throwable) {
            if (!session.source.isRunning() || invalidatesControllerSession(failure)) {
                disposeMonitor(id)
                errors.remove(id)
            }
            throw failure
        }
    }

    /** 只保留无需重复尝试即可确定的接管失败；普通运行失败等待下一轮重建。 */
    private fun recordTakeoverFailure(id: Long, failure: Throwable) {
        val chain = generateSequence(failure) { it.cause }.toList()
        val message = chain.firstNotNullOfOrNull { it.message?.takeIf(String::isNotBlank) }
            ?: failure.javaClass.simpleName
        val details = chain.mapNotNull { it.message }.joinToString("\n")
        val permanent = chain.any { it is SecurityException || it is UnsupportedOperationException } ||
            listOf(
                "Operation not supported",
                "Not supported",
                "Operation not permitted",
                "Permission denied",
                "不支持",
                "权限",
                "要求Root工作模式",
                "无法接管",
            ).any { marker -> details.contains(marker, ignoreCase = true) }
        if (permanent) errors[id] = message else errors.remove(id)
    }

    private fun invalidatesControllerSession(failure: Throwable): Boolean {
        val details = generateSequence(failure) { it.cause }
            .mapNotNull(Throwable::message)
            .joinToString("\n")
        return listOf(
            "Network is down",
            "No such device",
            "Device not found",
            "接口已消失",
            "无线接口",
            "网卡模式",
        ).any { marker -> details.contains(marker, ignoreCase = true) }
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

