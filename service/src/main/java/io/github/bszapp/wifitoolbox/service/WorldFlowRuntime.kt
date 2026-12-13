package io.github.bszapp.wifitoolbox.service

import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.inputPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.outputPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedEventSink
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedConnectionState
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedRequest
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedResult
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedState
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

internal data class WorldInputSource(
    val id: String,
    val type: FlowType,
)

internal interface WorldPublishedFlow : AutoCloseable {
    val id: String
    val type: FlowType
    val demands: StateFlow<Set<String>>
    val suppliedDemandIds: Set<String>
    fun supply(demandId: String, value: WorldFlow)
    fun withdraw(demandId: String)
}

internal interface WorldModuleFlows {
    fun inputs(portId: String): List<WorldInputSource>
    fun interfaceFlow(portId: String, inputSourceId: String): InterfaceFlow
    fun managedFlow(portId: String, inputSourceId: String): ManagedFlow
    fun monitorFlow(portId: String, inputSourceId: String): MonitorFlow
    fun scanFlow(portId: String, inputSourceId: String): ScanFlow
    fun publish(portId: String, type: FlowType, name: String): WorldPublishedFlow
    fun managedBackend(endpoint: Long, backend: ManagedFlowBackend): ManagedFlow
    fun monitorBackend(endpoint: Long, backend: MonitorFlowBackend): MonitorFlow
}

internal fun WorldPublishedFlow.supplyAll(value: WorldFlow) {
    val current = demands.value
    (suppliedDemandIds - current).forEach(::withdraw)
    current.forEach { demandId -> supply(demandId, value) }
}

/** 当前应用的普通直连兼容层；模块侧接口与完整世界保持一致。 */
internal class WorldFlowRuntime(
    private val router: WorldRouter,
) : AutoCloseable {
    private data class InputPortKey(val module: Long, val port: String)
    private data class DemandKey(val input: InputPortKey, val flow: String)
    private data class Demand(val id: String, val key: DemandKey)
    private data class InputBinding(val id: String, val demand: String)

    private inner class Publication(
        val owner: Long,
        val port: String,
        override val type: FlowType,
        val name: String,
    ) : WorldPublishedFlow {
        override val id: String = newIdentity()
        private val mutableDemands = MutableStateFlow<Set<String>>(emptySet())
        override val demands: StateFlow<Set<String>> = mutableDemands.asStateFlow()
        private val supplies = linkedMapOf<String, WorldFlow>()
        private var closed = false

        override val suppliedDemandIds: Set<String>
            @Synchronized get() = supplies.keys.toSet()

        @Synchronized
        override fun supply(demandId: String, value: WorldFlow) {
            check(!closed) { "数据流已撤销" }
            require(flowType(value) == type) { "供给协议与数据流类型不一致" }
            require(demandId in mutableDemands.value) { "供需身份不属于当前数据流" }
            supplies[demandId] = value
        }

        @Synchronized
        override fun withdraw(demandId: String) {
            supplies.remove(demandId)
        }

        @Synchronized
        fun supply(demandId: String): WorldFlow? = supplies[demandId]

        fun updateDemands(value: Set<String>) {
            synchronized(this) {
                supplies.keys.retainAll(value)
                mutableDemands.value = value
            }
        }

        override fun close() {
            synchronized(this) {
                if (closed) return
                closed = true
                supplies.clear()
                mutableDemands.value = emptySet()
            }
            removePublication(id)
        }
    }

    private inner class ModuleAccess(private val module: Long) : WorldModuleFlows {
        override fun inputs(portId: String): List<WorldInputSource> = synchronized(lock) {
            requireInputPort(module, portId)
            inputResults[InputPortKey(module, portId)].orEmpty()
        }

        override fun interfaceFlow(portId: String, inputSourceId: String): InterfaceFlow =
            resolve(module, portId, inputSourceId, FlowType.INTERFACE) as InterfaceFlow

        override fun managedFlow(portId: String, inputSourceId: String): ManagedFlow {
            val proxy = synchronized(lock) {
                resolve(module, portId, inputSourceId, FlowType.MANAGED)
                managedProxies.getOrPut(Triple(module, portId, inputSourceId)) {
                    ManagedInputProxy(module, portId, inputSourceId)
                }
            }
            proxy.refresh()
            return proxy
        }

        override fun monitorFlow(portId: String, inputSourceId: String): MonitorFlow =
            MonitorInputProxy(module, portId, inputSourceId)

        override fun scanFlow(portId: String, inputSourceId: String): ScanFlow {
            val proxy = synchronized(lock) {
                resolve(module, portId, inputSourceId, FlowType.SCAN)
                scanProxies.getOrPut(Triple(module, portId, inputSourceId)) {
                    ScanInputProxy(module, portId, inputSourceId)
                }
            }
            proxy.refresh()
            return proxy
        }

        override fun publish(portId: String, type: FlowType, name: String): WorldPublishedFlow =
            publishFlow(module, portId, type, name)

        override fun managedBackend(endpoint: Long, backend: ManagedFlowBackend): ManagedFlow =
            BackendManagedFlow(endpoint, backend)

        override fun monitorBackend(endpoint: Long, backend: MonitorFlowBackend): MonitorFlow =
            BackendMonitorFlow(endpoint, backend)
    }

    private val lock = Any()
    private val publications = linkedMapOf<String, Publication>()
    private val demands = linkedMapOf<DemandKey, Demand>()
    private val inputBindings = linkedMapOf<InputPortKey, LinkedHashMap<String, InputBinding>>()
    private val inputResults = linkedMapOf<InputPortKey, List<WorldInputSource>>()
    private val moduleAccess = linkedMapOf<Long, ModuleAccess>()
    private val managedProxies = linkedMapOf<Triple<Long, String, String>, ManagedInputProxy>()
    private val scanProxies = linkedMapOf<Triple<Long, String, String>, ScanInputProxy>()
    private val usedIdentities = hashSetOf<String>()
    private val executor = Executors.newCachedThreadPool { task ->
        Thread(task, "world-flow-operation").apply { isDaemon = true }
    }

    fun module(module: Long): WorldModuleFlows = synchronized(lock) {
        router.requireModule(module)
        moduleAccess.getOrPut(module) { ModuleAccess(module) }
    }

    fun tick() {
        val proxies = synchronized(lock) {
            val modules = router.snapshot().modules
            val liveModules = modules.mapTo(hashSetOf()) { it.id }
            publications.values.filter { it.owner !in liveModules }.map { it.id }.forEach(::removePublication)
            demands.keys.filter { it.input.module !in liveModules }.forEach(demands::remove)

            val visible = linkedMapOf<InputPortKey, List<Publication>>()
            modules.forEach { item ->
                val contract = worldModuleContract(item.kind)
                contract.inputPorts.forEach { port ->
                    val key = InputPortKey(item.id, port.id)
                    visible[key] = publications.values.filter { publication ->
                        router.samePotential(
                            router.port(publication.owner, publication.port, WorldModulePortDirection.OUTPUT),
                            router.port(item.id, port.id, WorldModulePortDirection.INPUT),
                        )
                    }
                }
            }

            val wanted = visible.flatMap { (input, flows) ->
                flows.map { flow -> DemandKey(input, flow.id) }
            }.toSet()
            demands.keys.filter { it !in wanted }.forEach(demands::remove)
            wanted.forEach { key -> demands.getOrPut(key) { Demand(newIdentity(), key) } }

            publications.values.forEach { publication ->
                publication.updateDemands(demands.values.filter { it.key.flow == publication.id }
                    .mapTo(linkedSetOf()) { it.id })
            }

            visible.forEach { (input, flows) ->
                val bindings = inputBindings.getOrPut(input) { linkedMapOf() }
                val activeDemands = flows.mapNotNull { flow -> demands[DemandKey(input, flow.id)] }.associateBy(Demand::id)
                bindings.keys.filter { demandId ->
                    val demand = activeDemands[demandId]
                    demand == null || publications[demand.key.flow]?.supply(demandId) == null
                }.forEach(bindings::remove)
                activeDemands.values.forEach { demand ->
                    val publication = publications[demand.key.flow] ?: return@forEach
                    if (publication.supply(demand.id) != null) {
                        bindings.getOrPut(demand.id) { InputBinding(newIdentity(), demand.id) }
                    }
                }
                inputResults[input] = bindings.values.mapNotNull { binding ->
                    val demand = activeDemands[binding.demand] ?: return@mapNotNull null
                    val publication = publications[demand.key.flow] ?: return@mapNotNull null
                    WorldInputSource(binding.id, publication.type)
                }
            }
            inputResults.keys.filter { it !in visible }.forEach(inputResults::remove)
            inputBindings.keys.filter { it !in visible }.forEach(inputBindings::remove)
            managedProxies.values.toList() to scanProxies.values.toList()
        }
        proxies.first.forEach(ManagedInputProxy::refresh)
        proxies.second.forEach(ScanInputProxy::refresh)
    }

    fun removeModule(module: Long) = synchronized(lock) {
        publications.values.filter { it.owner == module }.map { it.id }.forEach(::removePublication)
        demands.keys.filter { it.input.module == module }.forEach(demands::remove)
        inputBindings.keys.filter { it.module == module }.forEach(inputBindings::remove)
        inputResults.keys.filter { it.module == module }.forEach(inputResults::remove)
        moduleAccess.remove(module)
        managedProxies.keys.filter { it.first == module }.forEach(managedProxies::remove)
        scanProxies.keys.filter { it.first == module }.forEach(scanProxies::remove)
    }

    fun connectionTypes(): Map<String, Set<FlowType>> = synchronized(lock) {
        router.connectionIds().associateWith { connection ->
            publications.values.filter { publication ->
                router.connectionSharesPotential(
                    connection,
                    router.port(publication.owner, publication.port, WorldModulePortDirection.OUTPUT),
                )
            }.mapTo(linkedSetOf()) { it.type }
        }
    }

    private fun publishFlow(module: Long, portId: String, type: FlowType, name: String): Publication =
        synchronized(lock) {
            requireOutputPort(module, portId)
            Publication(module, portId, type, name).also { publications[it.id] = it }
        }

    private fun removePublication(id: String) = synchronized(lock) {
        publications.remove(id) ?: return@synchronized
        demands.keys.filter { it.flow == id }.forEach(demands::remove)
    }

    private fun resolve(module: Long, portId: String, inputSourceId: String, type: FlowType): WorldFlow =
        synchronized(lock) {
            requireInputPort(module, portId)
            val input = InputPortKey(module, portId)
            val binding = inputBindings[input].orEmpty().values.singleOrNull { it.id == inputSourceId }
                ?: error("输入源已移除")
            val demand = demands.values.singleOrNull { it.id == binding.demand }
                ?: error("输入需求已移除")
            val publication = publications[demand.key.flow] ?: error("数据流已撤销")
            require(publication.type == type) { "输入源类型不匹配" }
            publication.supply(demand.id) ?: error("供给已撤销")
        }

    private fun requireInputPort(module: Long, portId: String) {
        val contract = worldModuleContract(router.requireModule(module).kind)
        require(contract.inputPorts.any { it.id == portId }) { "模块输入口不存在" }
    }

    private fun requireOutputPort(module: Long, portId: String) {
        val contract = worldModuleContract(router.requireModule(module).kind)
        require(contract.outputPorts.any { it.id == portId }) { "模块输出口不存在" }
    }

    private fun newIdentity(): String = generateSequence { UUID.randomUUID().toString() }
        .first(usedIdentities::add)

    private fun flowType(value: WorldFlow): FlowType = when (value) {
        is InterfaceFlow -> FlowType.INTERFACE
        is ManagedFlow -> FlowType.MANAGED
        is MonitorFlow -> FlowType.MONITOR
        is ScanFlow -> FlowType.SCAN
    }

    private inner class ManagedInputProxy(
        private val module: Long,
        private val port: String,
        private val source: String,
    ) : ManagedFlow {
        private val mutableState = MutableStateFlow(resolveFlow().state.value)
        override val state: StateFlow<ManagedState> = mutableState.asStateFlow()
        override val upstreamName: String
            get() = publicationName(module, port, source, FlowType.MANAGED)

        fun refresh() {
            runCatching {
                val flow = resolveFlow()
                if (flow is BackendManagedFlow) flow.refresh()
                flow.state.value
            }.onSuccess { mutableState.value = it }
        }

        override fun <Result> execute(command: ManagedCommand<Result>): ManagedOperation<Result> =
            resolveFlow().execute(command)

        private fun resolveFlow() = resolve(module, port, source, FlowType.MANAGED) as ManagedFlow
    }

    private inner class MonitorInputProxy(
        private val module: Long,
        private val port: String,
        private val source: String,
    ) : MonitorFlow {
        override fun open(): MonitorInput =
            (resolve(module, port, source, FlowType.MONITOR) as MonitorFlow).open()
    }

    private inner class ScanInputProxy(
        private val module: Long,
        private val port: String,
        private val source: String,
    ) : ScanFlow {
        private val mutableState = MutableStateFlow(resolveFlow().state.value)
        override val state: StateFlow<ScanState> = mutableState.asStateFlow()

        fun refresh() {
            runCatching { resolveFlow().state.value }.onSuccess { mutableState.value = it }
        }

        override suspend fun scan(): FlowCommandResult = resolveFlow().scan()
        private fun resolveFlow() = resolve(module, port, source, FlowType.SCAN) as ScanFlow
    }

    private fun publicationName(module: Long, port: String, source: String, type: FlowType): String =
        synchronized(lock) {
            val input = InputPortKey(module, port)
            val binding = inputBindings[input].orEmpty().values.singleOrNull { it.id == source }
                ?: error("输入源已移除")
            val demand = demands.values.singleOrNull { it.id == binding.demand }
                ?: error("输入需求已移除")
            val publication = publications[demand.key.flow] ?: error("数据流已撤销")
            require(publication.type == type) { "输入源类型不匹配" }
            publication.name
        }

    private inner class BackendManagedFlow(
        private val endpoint: Long,
        private val backend: ManagedFlowBackend,
    ) : ManagedFlow {
        private val mutableState = MutableStateFlow(readState())
        override val state: StateFlow<ManagedState> = mutableState.asStateFlow()
        override val upstreamName: String = ""

        override fun <Result> execute(command: ManagedCommand<Result>): ManagedOperation<Result> {
            val submittedAt = SystemClock.elapsedRealtime()
            return BufferedManagedOperation(executor, { backend.accepts(endpoint) }, {
                if (command is ManagedCommand.Wps) backend.cancelWps(endpoint)
            }) { sink ->
                val backendStartedAt = SystemClock.elapsedRealtime()
                try {
                    @Suppress("UNCHECKED_CAST")
                    when (command) {
                        ManagedCommand.Scan -> backend.execute(endpoint, ManagedRequest.Scan, sink).let { Unit }
                        is ManagedCommand.Connect -> backend.execute(
                            endpoint, ManagedRequest.Connect(command.request), sink,
                        ) as ManagedResult.Connection
                        is ManagedCommand.Disconnect -> backend.execute(
                            endpoint, ManagedRequest.Disconnect(command.connectionId), sink,
                        ).let { Unit }
                        is ManagedCommand.Wps -> backend.execute(
                            endpoint, ManagedRequest.Wps(command.request), sink,
                        ) as ManagedResult.Wps
                    } as Result
                } finally {
                    refresh()
                    if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                        Log.d("WorldAuditPerfTest", "flow.end endpoint=$endpoint " +
                            "command=${command.javaClass.simpleName} " +
                            "backendMs=${SystemClock.elapsedRealtime() - backendStartedAt} " +
                            "totalMs=${SystemClock.elapsedRealtime() - submittedAt}")
                    }
                }
            }
        }

        fun refresh() {
            mutableState.value = readState()
        }

        private fun readState(): ManagedState = runCatching { backend.state(endpoint) }.getOrNull()
            ?: ManagedState(false, false, emptyList(), null, false, false)
    }

    private inner class BackendMonitorFlow(
        private val endpoint: Long,
        private val backend: MonitorFlowBackend,
    ) : MonitorFlow {
        override fun open(): MonitorInput = object : MonitorInput {
            private val closed = AtomicBoolean()
            private val mutableState = MutableStateFlow(readState())
            private val packetChannel = Channel<PcapRecord>(Channel.UNLIMITED)
            private var subscription: AutoCloseable? = null
            override val state: StateFlow<MonitorState> = mutableState.asStateFlow()
            override val packets: Flow<PcapRecord> = packetChannel.receiveAsFlow()

            override suspend fun setReceiving(enabled: Boolean): FlowCommandResult = runCatching {
                ensureValid()
                if (enabled && subscription == null) {
                    backend.initialize(endpoint)
                    subscription = backend.subscribe(endpoint, object : MonitorFlowBackend.Sink {
                        override fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int) {
                            if (!closed.get()) packetChannel.trySend(
                                PcapRecord(header.copyOf(), bytes.copyOfRange(offset, offset + length)),
                            )
                        }
                    })
                } else if (!enabled) {
                    subscription?.close()
                    subscription = null
                }
                mutableState.value = readState()
            }.fold({ FlowCommandResult(true, null) }, { FlowCommandResult(false, it.message) })

            override suspend fun setChannel(value: MonitorChannelSetting): FlowCommandResult = runCatching {
                ensureValid()
                val applied = backend.setFrequency(endpoint, value.primaryMhz, value)
                mutableState.value = MonitorState(backend.state(endpoint).channels, applied)
            }.fold({ FlowCommandResult(true, null) }, { FlowCommandResult(false, it.message) })

            private fun ensureValid() {
                check(!closed.get()) { "MONITOR输入已关闭" }
                check(backend.accepts(endpoint)) { "MONITOR供给已撤销" }
            }

            private fun readState(): MonitorState = runCatching { backend.state(endpoint) }
                .getOrElse { MonitorState(emptyList(), null) }

            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                runCatching { subscription?.close() }
                subscription = null
                packetChannel.close()
            }
        }
    }

    override fun close() {
        synchronized(lock) {
            publications.values.toList().forEach(WorldPublishedFlow::close)
            demands.clear()
            inputBindings.clear()
            inputResults.clear()
            moduleAccess.clear()
            managedProxies.clear()
            scanProxies.clear()
        }
        executor.shutdownNow()
    }
}

private class BufferedManagedOperation<Result>(
    executor: java.util.concurrent.ExecutorService,
    private val stillValid: () -> Boolean,
    private val cancelBackend: () -> Unit,
    private val block: (ManagedEventSink) -> Result,
) : ManagedOperation<Result> {
    private val cancelled = AtomicBoolean()
    private val started = AtomicBoolean()
    private val finished = AtomicBoolean()
    private val channel = Channel<ManagedEvent>(Channel.UNLIMITED)
    private val completion = CompletableDeferred<Result>()
    private val future = AtomicReference<Future<*>?>()
    override val events: Flow<ManagedEvent> = channel.receiveAsFlow()

    init {
        val submitted = executor.submit {
            started.set(true)
            try {
                val result = block(object : ManagedEventSink {
                    override fun ensureRunning() {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) {
                            throw InterruptedException("操作已取消")
                        }
                        check(stillValid()) { "供给已撤销" }
                    }
                    override fun userLog(text: String, time: Long) {
                        channel.trySend(ManagedEvent.Log(time, text))
                    }
                    override fun connectionState(value: ManagedConnectionState) {
                        channel.trySend(ManagedEvent.ConnectionProgress(value))
                    }
                    override fun wpsProgress(value: io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress) {
                        channel.trySend(ManagedEvent.WpsProgress(value))
                    }
                })
                if (cancelled.get()) finishCancelled() else finishSuccess(result)
            } catch (_: InterruptedException) {
                finishCancelled()
                Thread.interrupted()
            } catch (error: Throwable) {
                if (cancelled.get()) finishCancelled() else finishFailure(error)
            }
        }
        future.set(submitted)
        if (cancelled.get()) submitted.cancel(true)
    }

    override suspend fun await(): Result = completion.await()
    override fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        runCatching(cancelBackend)
        future.get()?.cancel(true)
        if (!started.get()) finishCancelled()
    }
    private fun finishSuccess(result: Result) {
        if (!finished.compareAndSet(false, true)) return
        channel.close()
        completion.complete(result)
    }
    private fun finishFailure(error: Throwable) {
        if (!finished.compareAndSet(false, true)) return
        channel.close()
        completion.completeExceptionally(error)
    }
    private fun finishCancelled() {
        if (!finished.compareAndSet(false, true)) return
        channel.close()
        completion.cancel(CancellationException("操作已取消"))
    }
}
