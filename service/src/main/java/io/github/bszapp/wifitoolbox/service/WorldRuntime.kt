package io.github.bszapp.wifitoolbox.service

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.outputPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.service.world.modules.ControlValve
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.worldServiceModuleFactories
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal class WorldRuntime(
    private val androidApi: () -> AndroidApi,
    private val systemLogs: LogcatRecorder,
    private val terminals: TerminalManager,
    private val reportError: (String, Throwable) -> Unit,
    private val taskLogCollector: WorldActivityLog,
    private val onWorldChanged: () -> Unit,
    private val onWorldModuleChanged: (Long, Long) -> Unit,
) {
    private val lock = Any()
    private val commands = Executors.newSingleThreadScheduledExecutor()
    private val hardwarePoll = Executors.newSingleThreadScheduledExecutor()
    private var started = false
    private var closing = false
    private var containerAvailable: Boolean? = null
    private var interfaces = emptyList<String>()
    private var connectionFlows = emptyMap<WorldCell, List<WorldBeltFlow>>()
    private val router = WorldRouter()
    private val moduleFactories = worldServiceModuleFactories.associateBy { it.contract.kind }
    private val modules = linkedMapOf<Long, ModuleHost>()
    private val flowRuntime = WorldFlowRuntime(router, lock) { id ->
        (modules.getValue(id).service as ControlValve).open
    }

    private inner class ModuleHost(item: WorldModule, topology: WorldTopology) : WorldModuleHost {
        override val moduleId = item.id
        override val moduleName = item.name
        @Volatile override var configuration = item.configuration
            private set
        private val worker = Executors.newSingleThreadExecutor()
        private var dataRevision = 0L
        override val flows = flowRuntime.attach(item, topology, ::inputChanged)
        lateinit var service: WorldServiceModule
            private set

        fun create(kind: ModuleKind) {
            service = moduleFactories.getValue(kind).create(this)
        }

        fun start() {
            val available = containerAvailable
            dispatch {
                service.start()
                available?.let(service::setContainerAvailable)
            }
        }

        fun configure(value: WorldConfiguration) {
            configuration = value
            inputChanged()
        }

        private fun inputChanged() = dispatch {}

        override fun notifyChanged() {
            val revision = synchronized(lock) { ++dataRevision }
            onWorldModuleChanged(moduleId, revision)
        }

        override fun dispatch(work: () -> Unit) {
            synchronized(lock) {
                if (closing || worker.isShutdown) return
                worker.execute {
                    try {
                        work()
                        service.refresh()
                        notifyChanged()
                        onWorldChanged()
                    } catch (error: Exception) {
                        report("模块运行", error)
                    }
                }
            }
        }

        fun dispose(removed: Boolean) {
            flowRuntime.removeModule(moduleId)
            if (::service.isInitialized) {
                worker.execute {
                    try {
                        if (removed) service.removed()
                    } finally {
                        service.close()
                    }
                }
            }
            worker.shutdown()
        }

        override fun terminalManager(): TerminalManager = terminals
        override fun androidService(): AndroidApi = androidApi()
        override fun systemWifiLogs(): LogcatRecorder = systemLogs
        override fun savedWifiConfigurations() =
            runCatching { androidApi().getSavedWifiList() }.getOrDefault(emptyList())
        override fun taskLogs(): ModuleTaskLogs = taskLogCollector.scope(moduleId)
        override fun report(operation: String, error: Throwable) = reportError(operation, error)
        override fun discoverHardware() = synchronized(lock) {
            if (!closing) hardwarePoll.execute(::readInterfaces)
        }
        override fun record(task: Long, line: String) = taskLogCollector.append(moduleId, task, line)
    }

    private fun module(id: Long): ModuleHost = synchronized(lock) {
        check(!closing) { "世界已关闭" }
        requireNotNull(modules[id]) { "模块已移除" }
    }

    fun activitySummary(): String? = synchronized(lock) { modules.values.toList() }
        .mapNotNull { it.service.activitySummary() }.takeIf { it.isNotEmpty() }?.joinToString("，")

    fun request(module: Long, request: Parcelable, attachment: ParcelFileDescriptor?): ParcelFileDescriptor =
        requireNotNull(module(module).service.request(request, attachment)) { "当前模块不支持此请求" }

    fun setContainerAvailable(available: Boolean) = enqueue {
        containerAvailable = available
        for (host in modules.values) host.dispatch { host.service.setContainerAvailable(available) }
    }

    fun start() {
        synchronized(lock) {
            if (started || closing) return
            started = true
            modules.values.forEach { it.start() }
            commands.scheduleWithFixedDelay({
                runCatching {
                    flowRuntime.tick()
                    val updated = flowRuntime.connectionFlows()
                    val changed = synchronized(lock) {
                        if (updated == connectionFlows) false
                        else {
                            connectionFlows = updated
                            true
                        }
                    }
                    if (changed) onWorldChanged()
                }.onFailure { reportError("世界输入更新", it) }
            }, 0, 250, TimeUnit.MILLISECONDS)
            hardwarePoll.scheduleWithFixedDelay(::readInterfaces, 0, 3, TimeUnit.SECONDS)
        }
    }

    private fun readInterfaces() {
        val observed = runCatching { WirelessInterfaceNetlink.worldInterfaces().keys.sorted() }.getOrNull() ?: return
        val changed = synchronized(lock) {
            if (interfaces == observed) false else {
                interfaces = observed
                true
            }
        }
        if (changed) onWorldChanged()
    }

    fun snapshot(): WorldSnapshot {
        // 只向面板转交模块自报的展示数据，查询模块时不持有世界锁。
        val displays = synchronized(lock) { modules.values.toList() }.associate { host ->
            host.moduleId to runCatching { host.service.routingState() }.getOrNull()
        }
        return synchronized(lock) {
            router.snapshot(interfaces, flowRuntime.connectionFlows()) { item ->
                val view = displays[item.id]
                if (view == null) item else {
                    val contract = worldModuleContract(item.kind)
                    val status = when {
                        view.status == ModuleStatus.ERROR || view.error != null -> ModuleStatus.ERROR
                        view.recipe == null -> ModuleStatus.IDLE
                        contract.outputPorts.isNotEmpty() && !router.topology.hasConnectedOutput(item.id) ->
                            ModuleStatus.BLOCKED
                        else -> ModuleStatus.WORKING
                    }
                    item.copy(status = status, recipe = view.recipe, error = view.error)
                }
            }
        }
    }

    fun patch(patch: WorldPatch): WorldPatchResult {
        Log.i("WorldRuntime", "世界补丁进入队列")
        return enqueue {
        Log.i("WorldRuntime", "世界补丁开始执行")
        val prepared = router.prepare(patch)
        val next = prepared.topology
        val added = mutableListOf<ModuleHost>()
        try {
            for ((id, item) in next.modules) {
                if (id in modules) continue
                val host = ModuleHost(item, next)
                added.add(host)
                host.create(item.kind)
            }
        } catch (error: Throwable) {
            synchronized(lock) { added.forEach { it.dispose(removed = false) } }
            throw error
        }
        synchronized(lock) {
            for (id in modules.keys - next.modules.keys) modules.remove(id)?.dispose(removed = true)
            router.commit(next)
            for (host in added) {
                modules[host.moduleId] = host
                if (started) host.start()
            }
            for (change in patch.configureModules) {
                flowRuntime.configure(change.moduleId)
                modules.getValue(change.moduleId).configure(change.configuration)
            }
        }
        val result = WorldPatchResult(
            prepared.addedModuleIds,
            snapshot(),
        )
        onWorldChanged()
        Log.i("WorldRuntime", "世界补丁执行完成 修订=${result.snapshot.revision}")
        result
        }
    }

    fun action(module: Long, action: WorldAction, argument: String, value: String) {
        val host = module(module)
        val service = host.service
        require(action in service.contract.actions) { "当前模块不支持操作" }
        val operation = requireNotNull(service.actionLabel(action)) { "当前模块未实现操作" }
        try {
            check(service.action(action, argument, value)) { "当前模块未实现操作" }
            if (service.logsAction(action)) taskLogCollector.append(module, 0L, "${host.moduleName}：$operation")
        } catch (error: Exception) {
            if (service.logsAction(action)) {
                taskLogCollector.append(module, 0L,
                    "${host.moduleName}：$operation 失败：${error.message ?: error.javaClass.simpleName}")
            }
            throw error
        }
    }

    private fun <T> enqueue(work: () -> T): T {
        val pending = synchronized(lock) {
            check(!closing) { "世界已关闭" }
            commands.submit(java.util.concurrent.Callable { work() })
        }
        return await(pending)
    }

    private fun <T> await(pending: Future<T>): T {
        try {
            return pending.get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    fun close() {
        val pending = synchronized(lock) {
            if (closing) return
            closing = true
            hardwarePoll.shutdownNow()
            commands.submit {
                synchronized(lock) {
                    modules.values.forEach { it.dispose(removed = false) }
                    modules.clear()
                }
                flowRuntime.close()
            }.also { commands.shutdown() }
        }
        await(pending)
    }
}
