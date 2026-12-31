package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class WorldInputSource(val id: String, val type: FlowType)

internal interface WorldPublishedFlow : AutoCloseable {
    val type: FlowType
    val demands: StateFlow<Set<String>>
    val suppliedDemandIds: Set<String>
    var onNotificationFailure: ((String, IllegalStateException) -> Unit)?
    fun supply(demandId: String, value: WorldFlow)
    fun withdraw(demandId: String)
    fun notifyChanged(demandId: String)
}

/** 由拥有者显式调用。需求汇总本身不改变任何普通流的供给。 */
internal fun WorldPublishedFlow.supplyAll(value: WorldFlow) {
    val current = demands.value
    (suppliedDemandIds - current).forEach(::withdraw)
    current.forEach { demandId -> supply(demandId, value) }
}

internal interface WorldModuleFlows {
    fun inputs(portId: String): List<WorldInputSource>
    fun interfaceFlow(portId: String, inputSourceId: String): InterfaceFlow
    fun androidControl(portId: String, inputSourceId: String): AndroidControlFlow
    fun networkFlow(portId: String, inputSourceId: String): NetworkFlow
    fun managedFlow(portId: String, inputSourceId: String): ManagedFlow
    fun monitorFlow(portId: String, inputSourceId: String): MonitorFlow
    fun scanFlow(portId: String, inputSourceId: String): ScanFlow
    fun publish(portId: String, type: FlowType, name: String): WorldPublishedFlow
    fun managedBackend(endpoint: Long, backend: ManagedFlowBackend): ManagedFlow
    fun refreshManagedState(flow: ManagedFlow)
    fun monitorBackend(endpoint: Long, backend: MonitorFlowBackend): MonitorFlow
}

/** 物理编辑和Tick在世界队列串行执行。模块随时可以通过自己的端口访问当前供给。 */
internal class WorldFlowRuntime(
    private val router: WorldRouter,
    private val lock: Any,
    private val requestTick: () -> Unit,
    private val isOpen: (Long) -> Boolean,
) : AutoCloseable {
    // 定位失败只描述本次调用，向模块暴露内部调用栈会泄露单向阀等线路结构。
    private class LocationFailure : IllegalStateException("通信定位失败") {
        override fun fillInStackTrace(): Throwable = this
    }

    private data class Key(val flow: Long, val demand: String)
    private data class Observation(
        val type: FlowType,
        val contributors: Set<Long>,
        val name: String,
    )
    private sealed interface Supply {
        class Direct(val value: WorldFlow, val notifications: Job?) : Supply
        class Proxy(val upstream: Key) : Supply
    }

    private class Binding(val source: WorldInputSource) {
        // 订阅时先索取一次。后续信号只触发重读，不携带状态或任务结果。
        val changes = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
            .apply { tryEmit(Unit) }
    }

    private inner class Input(val port: WorldPort) {
        val demands = linkedSetOf<Key>()
        var bindings = emptyMap<Key, Binding>()
        private var nextSource = 1L

        fun update(visible: Set<Long>) {
            demands.removeAll { it.flow !in visible }
            val retained = demands.mapTo(hashSetOf()) { it.flow }
            for (id in visible) if (id !in retained) request(id)
        }

        fun request(id: Long): Key {
            // 旧观察仍可指向已销毁的原流。这种申请没有可接收汇总的拥有者。
            val demand = flows[id]?.allocateDemand() ?: UUID.randomUUID().toString()
            return Key(id, demand).also { demands.add(it) }
        }

        fun deliver(records: Map<Key, FlowType>): Boolean {
            if (records.keys == bindings.keys) return false
            bindings = records.mapValues { (key, type) ->
                bindings[key] ?: run {
                    val source = UUID(UUID.randomUUID().mostSignificantBits, nextSource++).toString()
                    Binding(WorldInputSource(source, type))
                }
            }
            return true
        }
    }

    private val backends = WorldFlowBackends()
    private val adapters = WorldFlowAdapters(backends)
    private val modules = mutableMapOf<Long, Access>()
    private val inputs = linkedMapOf<WorldPort, Input>()
    private var nextFlow = 1L
    private val flows = linkedMapOf<Long, Publication>()
    private val references = mutableMapOf<WorldPort, MutableMap<Long, Set<Long>>>()
    private val propagation = mutableMapOf<WorldPort, Map<Long, Observation>>()
    private val valves = mutableMapOf<Long, Valve>()

    // 世界队列与界面可能连续读取同一轮数据。在世界锁内失效，已发布的列表只读。
    private var cachedPotentials: List<WorldPotentialView>? = null
    private fun invalidateFlows() {
        cachedPotentials = null
        requestTick()
    }

    private inner class Publication(
        val port: WorldPort,
        override val type: FlowType,
        val name: String,
        val copiedFrom: Long?,
    ) : WorldPublishedFlow {
        val id = nextFlow++
        val supplies = mutableMapOf<String, Supply>()
        private val summary = MutableStateFlow<Set<String>>(emptySet())
        private val demandIds = hashMapOf<String, Boolean>()
        override val demands = summary.asStateFlow()
        override val suppliedDemandIds get() = synchronized(lock) { supplies.keys.toSet() }
        @Volatile override var onNotificationFailure: ((String, IllegalStateException) -> Unit)? = null

        fun allocateDemand(): String {
            var demand: String
            do {
                demand = UUID.randomUUID().toString()
            } while (demandIds.putIfAbsent(demand, false) != null)
            return demand
        }

        fun deliver(ids: Set<String>) {
            if (summary.value == ids) return
            for (id in ids) demandIds[id] = true
            cachedPotentials = null
            summary.value = java.util.Collections.unmodifiableSet(ids)
            if (port.moduleId !in valves) modules.getValue(port.moduleId).changed()
        }

        override fun supply(demandId: String, value: WorldFlow) {
            synchronized(lock) {
                check(flows[id] === this) { "数据流已销毁" }
                require(demandIds[demandId] == true) { "供需身份未交付" }
                require(value.protocolType == type) { "供给协议与数据流类型不符" }
                if ((supplies[demandId] as? Supply.Direct)?.value === value) return
                withdraw(demandId)
                val job = adapters.observe(value) {
                    try {
                        notifyChanged(demandId)
                    } catch (failure: LocationFailure) {
                        onNotificationFailure?.invoke(demandId, failure)
                    }
                }
                supplies[demandId] = Supply.Direct(value, job)
                invalidateFlows()
            }
        }

        override fun withdraw(demandId: String) {
            synchronized(lock) {
                val previous = supplies.remove(demandId) ?: return
                if (previous is Supply.Direct) {
                    previous.notifications?.cancel()
                    (previous.value as? AndroidControlFlow)?.revoke()
                }
                invalidateFlows()
            }
        }

        override fun notifyChanged(demandId: String) {
            val binding = synchronized(lock) { downstream(Key(id, demandId)) }
            binding.changes.tryEmit(Unit)
        }

        override fun close() {
            synchronized(lock) {
                if (flows.remove(id) == null) return
                onNotificationFailure = null
                supplies.keys.toList().forEach(::withdraw)
                references.values.forEach { it.remove(id) }
                invalidateFlows()
                demandIds.clear()
                summary.value = emptySet()
            }
        }
    }

    private fun publish(
        port: WorldPort,
        type: FlowType,
        contributors: Set<Long>,
        name: String,
        copiedFrom: Long? = null,
    ): Publication {
        val publication = Publication(port, type, name, copiedFrom)
        flows[publication.id] = publication
        references.getOrPut(port) { mutableMapOf() }[publication.id] = contributors
        invalidateFlows()
        return publication
    }

    private inner class Access(
        val module: Long,
        val ports: Map<String, WorldPort>,
        val outputs: Map<String, WorldModulePort>,
        val changed: () -> Unit,
    ) : WorldModuleFlows {
        private fun input(portId: String): Input = requireNotNull(inputs[ports[portId]]) { "输入口不存在" }

        override fun inputs(portId: String) = synchronized(lock) {
            input(portId).bindings.values.map { it.source }
        }

        override fun publish(portId: String, type: FlowType, name: String) = synchronized(lock) {
            check(modules[module] === this) { "模块已移除" }
            val output = requireNotNull(outputs[portId]) { "输出口不存在" }
            require(output.pipe == (type == FlowType.NETWORK)) { "流与管口类型不符" }
            publish(ports.getValue(portId), type, setOf(module), name)
        }

        private fun channel(portId: String, sourceId: String): FlowChannel {
            fun locate(): Map.Entry<Key, Binding> = inputs[ports[portId]]?.bindings?.entries
                ?.firstOrNull { it.value.source.id == sourceId } ?: throw LocationFailure()
            val changes = synchronized(lock) { locate().value.changes }
            return FlowChannel(changes, name = {
                synchronized(lock) {
                    flows[locate().key.flow]?.name ?: throw LocationFailure()
                }
            }, read = {
                synchronized(lock) { upstream(locate().key) }
            }, receive = { provider ->
                synchronized(lock) {
                    val entry = locate()
                    val key = origin(entry.key)
                    val current = supply(key) as Supply.Direct
                    if (current.value !== provider || downstream(key) !== entry.value) throw LocationFailure()
                }
            })
        }

        override fun interfaceFlow(portId: String, inputSourceId: String) =
            adapters.interfaceFlow(channel(portId, inputSourceId))
        override fun androidControl(portId: String, inputSourceId: String) =
            channel(portId, inputSourceId).read() as AndroidControlFlow
        override fun networkFlow(portId: String, inputSourceId: String) =
            channel(portId, inputSourceId).read() as NetworkFlow
        override fun managedFlow(portId: String, inputSourceId: String) =
            adapters.managed(channel(portId, inputSourceId))
        override fun monitorFlow(portId: String, inputSourceId: String) =
            adapters.monitor(channel(portId, inputSourceId))
        override fun scanFlow(portId: String, inputSourceId: String) =
            adapters.scan(channel(portId, inputSourceId))
        override fun managedBackend(endpoint: Long, backend: ManagedFlowBackend) = backends.managed(endpoint, backend)
        override fun refreshManagedState(flow: ManagedFlow) = backends.refresh(flow)
        override fun monitorBackend(endpoint: Long, backend: MonitorFlowBackend) = backends.monitor(endpoint, backend)
    }

    private fun supply(key: Key): Supply = flows[key.flow]?.supplies?.get(key.demand) ?: throw LocationFailure()

    private fun origin(start: Key): Key {
        var key = start
        while (true) {
            val proxy = supply(key) as? Supply.Proxy ?: return key
            key = proxy.upstream
        }
    }

    private fun upstream(key: Key): WorldFlow = (supply(origin(key)) as Supply.Direct).value

    private fun downstream(start: Key): Binding {
        var key = start
        while (true) {
            supply(key)
            val input = inputs.values.firstOrNull { key in it.demands } ?: throw LocationFailure()
            val binding = input.bindings[key] ?: throw LocationFailure()
            val valve = valves[input.port.moduleId] ?: return binding
            key = valve.downstream(key)
        }
    }

    fun attach(item: WorldModule, topology: WorldTopology, changed: () -> Unit): WorldModuleFlows = synchronized(lock) {
        val contract = worldModuleContract(item.kind)
        val ports = contract.ports.associate { it.id to topology.port(item.id, it.id) }
        // 模块构造时就可能发布流，此时新拓扑尚未提交，使用本次注册的端口定义。
        val outputs = contract.outputPorts.associateBy { it.id }
        val access = Access(item.id, ports, outputs, changed)
        modules[item.id] = access
        if (!contract.map.inlineValve) {
            for (port in contract.inputPorts) {
                val logical = ports.getValue(port.id)
                inputs[logical] = Input(logical)
            }
        }
        if (contract == FilterModule || contract == ControlValveModule) {
            propagation[ports.getValue("a")] = emptyMap()
            propagation[ports.getValue("b")] = emptyMap()
        }
        access
    }

    /** 仅在补丁提交时同步阀。保留下来的阀继续持有复制流、需求配对和最近交付的观察。 */
    fun syncValves(topology: WorldTopology) = synchronized(lock) {
        cachedPotentials = null
        for (id in valves.keys - topology.valves.keys) {
            val valve = valves.remove(id)!!
            inputs.remove(valve.input.port)
            propagation.remove(valve.input.port)
            references.remove(valve.output)
            valve.close()
        }
        for ((id, node) in topology.valves) {
            if (id in valves) continue
            val input = Input(node.input)
            inputs[node.input] = input
            propagation[node.input] = emptyMap()
            valves[id] = Valve(input, node.output)
        }
    }

    fun removeModule(id: Long) = synchronized(lock) {
        val module = modules.remove(id) ?: return@synchronized
        cachedPotentials = null
        for (port in module.ports.values) {
            inputs.remove(port)
            propagation.remove(port)
            references.remove(port)
        }
        flows.values.filter { it.port.moduleId == id }.forEach { it.close() }
    }

    private fun observe(port: WorldPort): Map<Long, Observation> {
        val result = linkedMapOf<Long, Observation>()
        for (neighbor in router.topology.potential(port)) {
            for ((id, contributors) in references[neighbor].orEmpty()) {
                val merged = result[id]?.contributors.orEmpty() + contributors
                val flow = flows.getValue(id)
                result[id] = Observation(flow.type, merged, flow.name)
            }
        }
        return result
    }

    /** 每个真实电位只合并一次。供给取当下公布集合，不能用需求或模块工作状态推断。 */
    fun connectionFlows(): List<WorldPotentialView> = synchronized(lock) {
        cachedPotentials?.let { return@synchronized it }
        val paths = WorldFlowPaths(router.topology)
        val targets = mutableMapOf<Long, MutableMap<WorldPort, Pair<Int, Int>>>()
        for ((port, input) in inputs) for (key in input.demands) {
            val flow = flows[key.flow] ?: continue
            if (key.demand !in flow.demands.value) continue
            val byPort = targets.getOrPut(key.flow) { mutableMapOf() }
            val old = byPort[port] ?: (0 to 0)
            byPort[port] = old.first + 1 to old.second + if (key.demand in flow.supplies) 1 else 0
        }
        for ((id, demands) in targets) {
            paths.trace(id, flows.getValue(id).port, demands) { module ->
                val ports = modules.getValue(module).ports
                id in references[ports.getValue("a")].orEmpty() || id in references[ports.getValue("b")].orEmpty()
            }
        }
        val views = mutableMapOf<Long, WorldBeltFlow>()
        router.topology.potentials.map { potential ->
            val ids = sortedSetOf<Long>()
            for (port in potential.ports) references[port]?.let { ids.addAll(it.keys) }
            if (ids.isEmpty()) potential else potential.copy(loads = paths.loads(potential.id), flows = ids.map { id ->
                views.getOrPut(id) {
                    val flow = flows.getValue(id)
                    WorldBeltFlow(id, flow.type, flow.name, flow.port, flow.demands.value.size,
                        flow.supplies.size, flow.copiedFrom)
                }
            })
        }.also { cachedPotentials = it }
    }

    private fun transmit(source: WorldPort, target: WorldPort, allowed: (FlowType) -> Boolean) {
        val result = mutableMapOf<Long, Set<Long>>()
        for ((id, observation) in propagation.getValue(source)) {
            if (source.moduleId !in observation.contributors && id in flows && allowed(observation.type)) {
                result[id] = observation.contributors + source.moduleId
            }
        }
        if (references[target].orEmpty() != result) {
            references[target] = result
            invalidateFlows()
        }
    }

    private inner class CopyFlow(val publication: Publication) {
        val pairs = linkedMapOf<String, Key>()
    }

    private inner class Valve(val input: Input, val output: WorldPort) {
        private val copies = linkedMapOf<Long, CopyFlow>()

        fun close() {
            copies.values.forEach { it.publication.close() }
            copies.clear()
        }

        fun propagate() {
            val eligible = propagation.getValue(input.port).filterValues { output.moduleId !in it.contributors }
            for (original in copies.keys - eligible.keys) {
                val copy = copies.remove(original)!!
                input.demands.removeAll(copy.pairs.values.toSet())
                copy.publication.close()
            }
            for ((original, observation) in eligible) {
                val contributors = observation.contributors + output.moduleId
                val copy = copies.getOrPut(original) {
                    CopyFlow(publish(output, observation.type, contributors, observation.name, original))
                }
                if (references.getValue(output).put(copy.publication.id, contributors) != contributors) requestTick()
                updateSupplies(copy)
            }
        }

        fun select(limit: Int?) {
            for ((original, copy) in copies) {
                val demands = copy.publication.demands.value
                val retained = copy.pairs.keys.filter { it in demands }
                val selected = (retained + (demands - retained)).take(limit ?: demands.size).toSet()
                if (copy.pairs.keys != selected) requestTick()
                for (id in copy.pairs.keys - selected) input.demands.remove(copy.pairs.remove(id))
                for (id in selected) copy.pairs.getOrPut(id) { input.request(original) }
                updateSupplies(copy)
            }
        }

        private fun updateSupplies(copy: CopyFlow) {
            val supplies = copy.publication.supplies
            for (id in supplies.keys.toList()) {
                val key = (supplies[id] as Supply.Proxy).upstream
                if (copy.pairs[id] != key || key !in input.bindings) {
                    supplies.remove(id)
                    invalidateFlows()
                }
            }
            for ((id, key) in copy.pairs) {
                if (key in input.bindings && id !in supplies) {
                    supplies[id] = Supply.Proxy(key)
                    invalidateFlows()
                }
            }
        }

        fun downstream(key: Key): Key {
            val copy = copies[key.flow] ?: throw LocationFailure()
            val entry = copy.publication.supplies.entries.firstOrNull {
                (it.value as Supply.Proxy).upstream == key
            } ?: throw LocationFailure()
            return Key(copy.publication.id, entry.key)
        }
    }

    fun configure(id: Long) = synchronized(lock) {
        router.topology.valves[id]?.let { valves.getValue(id).select(it.limit) }
    }

    private fun propagate(module: WorldModule) {
        val ports = modules.getValue(module.id).ports
        val allowed: (FlowType) -> Boolean = when (worldModuleContract(module.kind)) {
            FilterModule -> (module.configuration as WorldConfiguration.Filter).types::contains
            ControlValveModule -> {
                val open = isOpen(module.id)
                return transmitBoth(ports) { open }
            }
            else -> return
        }
        transmitBoth(ports, allowed)
    }

    private fun transmitBoth(ports: Map<String, WorldPort>, allowed: (FlowType) -> Boolean) {
        val a = ports.getValue("a")
        val b = ports.getValue("b")
        transmit(a, b, allowed)
        transmit(b, a, allowed)
    }

    fun tick() {
        val topology = router.topology
        if (topology.paused) return

        // 1. 逐口取得，普通输入更新需求，单向阀使用已维护的需求。
        val observations = propagation.keys.associateWith { synchronized(lock) { observe(it) } }
        val records = inputs.values.associateWith { input ->
            synchronized(lock) {
                if (input.port.moduleId !in valves) input.update(observe(input.port).keys)
                buildMap {
                    for (key in input.demands) {
                        val flow = flows[key.flow] ?: continue
                        if (key.demand in flow.supplies) put(key, flow.type)
                    }
                }
            }
        }

        // 2. 先完成同一模块全部端口的交付，再通知其独立的业务队列。
        synchronized(lock) {
            propagation.putAll(observations)
            val changed = linkedSetOf<Long>()
            for ((input, result) in records) {
                if (input.deliver(result) && input.port.moduleId !in valves) changed.add(input.port.moduleId)
            }
            changed.forEach { modules.getValue(it).changed() }
        }

        // 3. 两个方向只读已交付的观察记录。
        for (id in observations.keys.mapTo(linkedSetOf()) { it.moduleId }) {
            synchronized(lock) { valves[id]?.propagate() ?: propagate(topology.modules.getValue(id)) }
        }

        // 4. 先分别汇总所有流，避免本轮单向阀选取影响其他汇总。
        val summaries = synchronized(lock) {
            val result = flows.values.associateWith { linkedSetOf<String>() }
            for (input in inputs.values) {
                for (key in input.demands) flows[key.flow]?.let { result.getValue(it).add(key.demand) }
            }
            result
        }

        // 5. 交付时可能已有流被拥有者撤销。
        synchronized(lock) {
            for ((flow, ids) in summaries) if (flows[flow.id] === flow) flow.deliver(ids)
            valves.keys.forEach(::configure)
        }
    }

    override fun close() {
        synchronized(lock) {
            modules.keys.toList().forEach(::removeModule)
            valves.values.forEach { it.close() }
            valves.clear()
            inputs.clear()
            references.clear()
            propagation.clear()
        }
        adapters.close()
        backends.close()
    }
}
