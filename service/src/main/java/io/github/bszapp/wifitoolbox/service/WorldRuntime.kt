package io.github.bszapp.wifitoolbox.service

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.*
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
) {
    private val lock = Any()
    private val commands = Executors.newSingleThreadScheduledExecutor()
    private val hardwarePoll = Executors.newSingleThreadScheduledExecutor()
    private var started = false
    private var closing = false
    private var containerAvailable: Boolean? = null
    private var interfaces = emptyList<String>()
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
        override val flows = flowRuntime.attach(item, topology, ::changed)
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
            changed()
        }

        private fun changed() = dispatch {}

        override fun dispatch(work: () -> Unit) {
            synchronized(lock) {
                if (closing || worker.isShutdown) return
                worker.execute {
                    try {
                        work()
                        service.refresh()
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
                runCatching { flowRuntime.tick() }.onFailure { reportError("世界输入更新", it) }
            }, 0, 250, TimeUnit.MILLISECONDS)
            hardwarePoll.scheduleWithFixedDelay(::readInterfaces, 0, 3, TimeUnit.SECONDS)
        }
    }

    private fun readInterfaces() {
        val observed = runCatching { WirelessInterfaceNetlink.worldInterfaces().keys.sorted() }.getOrNull() ?: return
        synchronized(lock) { interfaces = observed }
    }

    fun snapshot(): WorldSnapshot {
        // 只向面板转交模块自报的展示数据，查询模块时不持有世界锁。
        val displays = synchronized(lock) { modules.values.toList() }.associate { host ->
            host.moduleId to runCatching { host.service.routingState() }.getOrNull()
        }
        return synchronized(lock) {
            router.snapshot(interfaces, flowRuntime.connectionTypes()) { item ->
                val view = displays[item.id]
                if (view == null) item else item.copy(status = view.status, recipe = view.recipe, error = view.error)
            }
        }
    }

    fun edit(edit: WorldEdit) = enqueue {
        val next = router.prepare(edit)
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
            if (edit is WorldEdit.Configure) {
                flowRuntime.configure(edit.moduleId)
                modules.getValue(edit.moduleId).configure(edit.configuration)
            }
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

    private fun enqueue(work: () -> Unit) {
        val pending = synchronized(lock) {
            check(!closing) { "世界已关闭" }
            commands.submit { work() }
        }
        await(pending)
    }

    private fun await(pending: Future<*>) {
        try {
            pending.get()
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
