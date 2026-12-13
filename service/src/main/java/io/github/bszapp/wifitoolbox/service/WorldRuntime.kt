package io.github.bszapp.wifitoolbox.service

import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleRoutingState
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.DefaultWorldTopology
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors

internal class WorldRuntime(
    private val androidApi: () -> AndroidApi,
    private val systemLogs: LogcatRecorder,
    private val terminals: TerminalManager,
    private val reportError: (String, Throwable) -> Unit,
    private val taskLogCollector: WorldActivityLog,
) {
    private val commands = Executors.newSingleThreadExecutor()
    private val discovery = Executors.newSingleThreadScheduledExecutor()
    private val hardwarePoll = Executors.newSingleThreadScheduledExecutor()
    private val observationSequence = java.util.concurrent.atomic.AtomicLong()
    private var lastObservation = 0L
    private val started = AtomicBoolean()
    private val lifecycle = Any()
    private var closing = false
    internal val router = WorldRouter(DefaultWorldTopology())
    private val flowRuntime = WorldFlowRuntime(router)
    private val moduleFactories = io.github.bszapp.wifitoolbox.service.world.modules.worldServiceModuleFactories
        .associateBy { it.contract.kind }
    private val moduleServices = java.util.concurrent.ConcurrentHashMap<Long, WorldServiceModule>()

    private inner class ModuleHost(
        override val moduleId: Long,
        override val moduleName: String,
    ) : WorldModuleHost {
        override val flows: WorldModuleFlows = flowRuntime.module(moduleId)
        override fun terminalManager(): TerminalManager = terminals
        override fun androidService(): AndroidApi = androidApi()
        override fun systemWifiLogs(): LogcatRecorder = systemLogs
        override fun savedWifiConfigurations() =
            runCatching { androidApi().getSavedWifiList() }.getOrDefault(emptyList())
        override fun taskLogs(): ModuleTaskLogs = taskLogCollector.scope(moduleId)
        override fun report(operation: String, error: Throwable) = reportError(operation, error)
        override fun dispatch(work: () -> Unit) = this@WorldRuntime.dispatch(work)
        override fun discoverHardware() = discover()
        override fun record(task: Long, line: String) = taskLogCollector.append(moduleId, task, line)
    }

    init {
        synchronizeModuleServices()
    }

    private fun moduleService(module: Long): WorldServiceModule =
        requireNotNull(moduleServices[module]) { "模块运行时尚未建立" }

    private fun synchronizeModuleServices() {
        val snapshot = router.snapshot()
        val currentIds = snapshot.modules.mapTo(linkedSetOf()) { it.id }
        (moduleServices.keys - currentIds).forEach { module ->
            moduleServices.remove(module)?.let { service ->
                runCatching { service.removed() }
                runCatching { service.close() }
            }
            flowRuntime.removeModule(module)
        }
        snapshot.modules.forEach { item ->
            if (moduleServices.containsKey(item.id)) return@forEach
            val factory = requireNotNull(moduleFactories[item.kind]) {
                "未注册的模块类型：${item.kind.id}"
            }
            val service = factory.create(ModuleHost(item.id, item.name))
            moduleServices[item.id] = service
            if (started.get()) service.start()
        }
    }

    private fun publishRoutingStates() {
        router.updateRuntimeStates(moduleServices.mapValues { (_, service) ->
            runCatching(service::routingState).getOrElse { error ->
                WorldModuleRoutingState(
                    available = false,
                    error = error.message ?: error.javaClass.simpleName,
                )
            }
        })
    }

    internal fun dispatch(work: () -> Unit) = synchronized(lifecycle) {
        if (!closing) commands.execute(work)
    }

    fun activitySummary(): String? = (
        moduleServices.values.mapNotNull { it.activitySummary() }
    ).takeIf { it.isNotEmpty() }?.joinToString("，")
    fun request(
        module: Long,
        request: android.os.Parcelable,
        attachment: android.os.ParcelFileDescriptor?,
    ): android.os.ParcelFileDescriptor {
        val startedAt = SystemClock.elapsedRealtime()
        val requestType = request.javaClass.simpleName
        Log.d(MODULE_TRANSACTION_TAG, "request.start module=$module type=$requestType")
        val target = router.snapshot().modules.find { it.id == module } ?: error("模块已移除")
        val service = synchronized(lifecycle) {
            check(!closing) { "世界已关闭" }
            moduleService(target.id)
        }
        return try {
            requireNotNull(service.request(request, attachment)) { "当前模块不支持此请求" }
                .also {
                    Log.d(MODULE_TRANSACTION_TAG,
                        "request.end module=$module type=$requestType success=true " +
                            "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
                }
        } catch (error: Throwable) {
            Log.e(MODULE_TRANSACTION_TAG,
                "request.end module=$module type=$requestType success=false " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - startedAt} " +
                    "error=${error.message ?: error.javaClass.name}", error)
            throw error
        }
    }

    fun setContainerAvailable(available: Boolean) = enqueue {
        moduleServices.values.forEach { it.setContainerAvailable(available) }
        publishRoutingStates()
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        moduleServices.values.forEach { it.start() }
        publishRoutingStates()
        discovery.scheduleWithFixedDelay({ runCatching { enqueue {
            flowRuntime.tick()
            moduleServices.values.forEach { it.refresh() }
            flowRuntime.tick()
            router.updateConnectionTypes(flowRuntime.connectionTypes())
            synchronizeModuleServices()
            publishRoutingStates()
        } } }, 0, 250, TimeUnit.MILLISECONDS)
        hardwarePoll.scheduleWithFixedDelay({
            runCatching { readInterfaces()?.let { result -> enqueue { publishInterfaces(result) } } }
        }, 0, 3, TimeUnit.SECONDS)
    }

    private data class Observation(
        val sequence: Long,
        val interfaces: Map<String, WirelessInterfaceNetlink.RadioInterface>,
    )

    private fun readInterfaces(): Observation? {
        val sequence = observationSequence.incrementAndGet()
        val interfaces = runCatching { WirelessInterfaceNetlink.worldInterfaces() }.getOrNull() ?: return null
        return Observation(sequence, interfaces)
    }

    private fun publishInterfaces(result: Observation) {
        if (result.sequence <= lastObservation) return
        lastObservation = result.sequence
        val claimed = moduleServices.values.flatMapTo(linkedSetOf()) { service ->
            runCatching { service.claimedInterfaces(result.interfaces.keys) }.getOrDefault(emptySet())
        }
        val revision = router.snapshot().revision
        router.discoverInterfaces(result.interfaces, claimed)
        if (router.snapshot().revision != revision) {
            synchronizeModuleServices()
            moduleServices.values.forEach { it.detachInvalid() }
            publishRoutingStates()
        }
    }

    internal fun discover() { readInterfaces()?.let(::publishInterfaces) }

    fun snapshot(): WorldSnapshot = router.snapshot()

    fun edit(edit: WorldEdit) =
        enqueue {
            val current = router.snapshot()
            val target = (edit as? WorldEdit.RemoveModule)?.let { request ->
                current.modules.find { it.id == request.moduleId }
            }
            if (target?.kind?.external == true) {
                try {
                    check(moduleService(target.id)
                        .deleteExternal(target.name)) { "此系统模块未提供删除操作" }
                } finally { discover() }
            } else {
                router.edit(edit)
                synchronizeModuleServices()
            }
            if (edit !is WorldEdit.MoveModule) {
                moduleServices.values.forEach { it.detachInvalid() }
                publishRoutingStates()
            }
        }

    fun action(module: Long, action: WorldAction, argument: String, value: String) =
        enqueue {
            val target = router.snapshot().modules.find { it.id == module } ?: error("模块已移除")
            val service = moduleService(target.id)
            require(action in service.contract.actions) { "当前模块不支持操作：${action.id}" }
            val operation = requireNotNull(service.actionLabel(action)) {
                "当前模块未实现操作：${action.id}"
            }
            try {
                check(service.action(action, argument, value)) {
                    "当前模块未实现操作：${action.id}"
                }
                if (service.logsAction(action)) {
                    taskLogCollector.append(module, 0L, "${target.name}：$operation")
                }
            } catch (error: Exception) {
                if (service.logsAction(action)) {
                    taskLogCollector.append(module, 0L,
                        "${target.name}：$operation 失败：${error.message ?: error.javaClass.simpleName}")
                }
                throw error
            }
        }

    private fun <T> enqueue(work: () -> T): T {
        val pending = synchronized(lifecycle) {
            check(!closing) { "世界已关闭" }
            commands.submit<T> { work() }
        }
        try { return pending.get() } catch (error: ExecutionException) { throw error.cause ?: error }
    }

    fun close() {
        val pending = synchronized(lifecycle) {
            if (closing) return
            closing = true
            discovery.shutdownNow()
            hardwarePoll.shutdownNow()
            commands.submit {
                moduleServices.values.forEach { it.close() }
                moduleServices.clear()
                flowRuntime.close()
                router.close()
            }.also { commands.shutdown() }
        }
        try { pending.get() } catch (error: ExecutionException) { throw error.cause ?: error }
    }

    private companion object {
        const val MODULE_TRANSACTION_TAG = "WorldModuleTransactTest"
    }
}
