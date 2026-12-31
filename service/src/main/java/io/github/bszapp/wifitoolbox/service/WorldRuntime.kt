package io.github.bszapp.wifitoolbox.service

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.INTERFACE_EDITOR_ID
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.PhysicalInterface
import io.github.bszapp.wifitoolbox.service.world.modules.networkInterface.InterfaceSource
import io.github.bszapp.wifitoolbox.service.world.modules.networkInterface.PhysicalInterfaceEditor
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
    private val commands = Executors.newSingleThreadExecutor()
    private var tickPending = false
    private val hardwarePoll = Executors.newSingleThreadScheduledExecutor()
    private var started = false
    private var closing = false
    private var containerAvailable: Boolean? = null
    private var interfaces = emptyMap<String, Int?>()
    private val interfaceEditor = PhysicalInterfaceEditor(terminals, reportError, ::interfacesChanged)
    private var connectionFlows = emptyList<WorldPotentialView>()
    private val router = WorldRouter()
    private val moduleFactories = worldServiceModuleFactories.associateBy { it.contract.kind }
    private val modules = linkedMapOf<Long, ModuleHost>()
    private val flowRuntime = WorldFlowRuntime(router, lock, ::requestTick) { id ->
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
                (service as? InterfaceSource)?.hardwareChanged(synchronized(lock) { interfaces[moduleName] })
                available?.let(service::setContainerAvailable)
            }
        }

        fun configure(value: WorldConfiguration) {
            configuration = value
            inputChanged()
        }

        private fun inputChanged() = dispatch {}

        override fun updateConfiguration(change: (WorldConfiguration) -> WorldConfiguration) {
            synchronized(lock) {
                if (closing) return
                commands.execute {
                    if (modules[moduleId] !== this@ModuleHost) return@execute
                    val before = configuration ?: return@execute
                    try {
                        val after = change(before)
                        if (after != before) applyPatch(WorldPatch(configureModules = listOf(WorldModuleConfiguration(moduleId, after))))
                    } catch (e: Exception) {
                        report("更新模块配置", e)
                    }
                }
            }
        }

        override fun notifyChanged() {
            val revision = synchronized(lock) { ++dataRevision }
            requestTick()
            onWorldModuleChanged(moduleId, revision)
            onWorldChanged()
        }

        override fun dispatch(work: () -> Unit) {
            synchronized(lock) {
                if (closing || worker.isShutdown) return
                worker.execute {
                    try {
                        work()
                        service.refresh()
                        notifyChanged()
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
        if (module == INTERFACE_EDITOR_ID) {
            require(attachment == null) { "网卡编辑请求不接受附件" }
            PagedDataTransport.encode(interfaceEditor.request(request))
        } else requireNotNull(module(module).service.request(request, attachment)) { "当前模块不支持此请求" }

    fun setContainerAvailable(available: Boolean) = enqueue {
        containerAvailable = available
        for (host in modules.values) host.dispatch { host.service.setContainerAvailable(available) }
    }

    fun start() {
        synchronized(lock) {
            if (started || closing) return
            started = true
            modules.values.forEach { it.start() }
            requestTick()
            hardwarePoll.scheduleWithFixedDelay(::readInterfaces, 0, 3, TimeUnit.SECONDS)
        }
    }

    // 每次只排一轮，和地图命令共用串行队列。开始时就释放标记，轮内变化可以立即续排。
    private fun requestTick() {
        synchronized(lock) {
            if (!started || closing || tickPending) return
            tickPending = true
            commands.execute(::runTick)
        }
    }

    private fun runTick() {
        synchronized(lock) {
            tickPending = false
            if (closing) return
        }
        runCatching {
            flowRuntime.tick()
            val updated = flowRuntime.connectionFlows()
            if (updated != connectionFlows) {
                connectionFlows = updated
                onWorldChanged()
            }
        }.onFailure { reportError("世界输入更新", it) }
    }

    private fun readInterfaces() {
        runCatching { interfaceEditor.discover() }
    }

    private fun interfacesChanged(links: List<PhysicalInterface>) {
        // 已关闭的接口仍可在协议核心选择，只在管理标志为开启时发布接口流。
        val observed = links.associate { link -> link.name to link.index.takeIf { link.up == true } }
        val changed = synchronized(lock) {
            if (closing || interfaces == observed) false else {
                val previous = interfaces
                interfaces = observed
                for (host in modules.values) {
                    val source = host.service as? InterfaceSource ?: continue
                    val index = observed[host.moduleName]
                    if (index != previous[host.moduleName]) host.dispatch { source.hardwareChanged(index) }
                }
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
            router.snapshot(interfaces.keys.toList(), flowRuntime.connectionFlows()) { item ->
                val view = displays[item.id]
                if (view == null) item else {
                    item.copy(status = view.status, recipe = view.recipe, error = view.error,
                        interfaceInputs = view.interfaceInputs)
                }
            }
        }
    }

    fun patch(patch: WorldPatch): WorldPatchResult {
        Log.i("WorldRuntime", "世界补丁进入队列")
        return enqueue { applyPatch(patch) }
    }

    private fun applyPatch(patch: WorldPatch): WorldPatchResult {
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
            router.commit(prepared)
            flowRuntime.syncValves(next)
            for (host in added) {
                modules[host.moduleId] = host
                if (started) host.start()
            }
            for (change in prepared.patch.configureModules) {
                flowRuntime.configure(change.moduleId)
                modules.getValue(change.moduleId).configure(change.configuration)
            }
        }
        requestTick()
        val result = WorldPatchResult(
            prepared.addedModuleIds,
            snapshot(),
        )
        onWorldChanged()
        Log.i("WorldRuntime", "世界补丁执行完成 修订=${result.snapshot.revision}")
        return result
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
        interfaceEditor.close()
        await(pending)
    }
}
