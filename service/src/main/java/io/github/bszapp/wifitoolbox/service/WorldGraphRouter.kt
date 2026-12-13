package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.inputPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.outputPorts
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleRoutingState
import java.util.UUID

/** 通用世界图只维护模块、无向连接和标准流传播。 */
internal class WorldRouter(
    private val topology: WorldTopology,
) : WorldTopologyHost {
    private data class GraphConnection(val id: String, val ports: List<WorldPort>)
    private data class Binding(
        val type: FlowType,
        val providerModule: Long,
        val backend: Long,
        val sourceName: String? = null,
        val interfaceMode: Int? = null,
    )

    private var nextModuleId = 1L
    private var revision = 0L
    private var closed = false
    private val graphModules = linkedMapOf<Long, WorldModule>()
    private val graphConnections = linkedMapOf<String, GraphConnection>()
    private var runtimeStates = emptyMap<Long, WorldModuleRoutingState>()
    private var runtimeConnectionTypes = emptyMap<String, Set<FlowType>>()
    private val bindings = linkedMapOf<Pair<String, FlowType>, Binding>()
    private lateinit var currentSnapshot: WorldSnapshot

    init {
        topology.initialize(this)
        currentSnapshot = rebuild()
    }

    @Synchronized
    fun snapshot(): WorldSnapshot {
        ensureOpen()
        return currentSnapshot
    }

    @Synchronized
    fun requireModule(moduleId: Long): WorldModule {
        ensureOpen()
        return requireNotNull(graphModules[moduleId]) { "模块已移除" }
    }

    @Synchronized
    fun flowConnectionUuids(moduleId: Long, type: FlowType): List<String> {
        ensureOpen()
        require(moduleId in graphModules) { "模块已移除" }
        return graphConnections.values.asSequence()
            .filter { connection -> connection.ports.any { it.moduleId == moduleId } }
            .filter { connection -> bindings[connection.id to type]?.providerModule != moduleId }
            .filter { connection -> bindings.containsKey(connection.id to type) }
            .sortedWith(compareBy<GraphConnection> { connection ->
                connection.ports.first { it.moduleId == moduleId }.side.ordinal
            }.thenBy { connection ->
                connection.ports.first { it.moduleId == moduleId }.index
            }.thenBy { it.id })
            .map { it.id }
            .toList()
    }

    @Synchronized
    fun connectionProvider(moduleId: Long, connectionUuid: String, type: FlowType): Long {
        ensureOpen()
        val connection = requireNotNull(graphConnections[connectionUuid]) { "连接已移除" }
        require(connection.ports.any { it.moduleId == moduleId }) { "连接不属于当前模块" }
        val binding = requireNotNull(bindings[connectionUuid to type]) { "连接尚未提供${type.label}" }
        require(binding.providerModule != moduleId) { "当前模块只能读取连接另一侧提供的数据" }
        return binding.backend
    }

    @Synchronized
    fun connectionSourceName(moduleId: Long, connectionUuid: String, type: FlowType): String {
        connectionProvider(moduleId, connectionUuid, type)
        return requireNotNull(bindings[connectionUuid to type]?.sourceName) { "连接没有上游名称" }
    }

    @Synchronized
    fun moduleIds(kind: ModuleKind): List<Long> {
        ensureOpen()
        return graphModules.values.filter { it.kind == kind }.map { it.id }
    }

    @Synchronized
    fun hasConnections(moduleId: Long): Boolean {
        ensureOpen()
        require(moduleId in graphModules) { "模块已移除" }
        return graphConnections.values.any { connection -> connection.ports.any { it.moduleId == moduleId } }
    }

    @Synchronized
    fun port(moduleId: Long, portId: String, direction: WorldModulePortDirection): WorldPort {
        val module = requireNotNull(graphModules[moduleId]) { "模块已移除" }
        val contract = worldModuleContract(module.kind)
        val ports = when (direction) {
            WorldModulePortDirection.INPUT -> contract.inputPorts
            WorldModulePortDirection.OUTPUT -> contract.outputPorts
        }
        val index = ports.indexOfFirst { it.id == portId }
        require(index >= 0) { "模块端口不存在：$portId" }
        return WorldPort(
            moduleId = moduleId,
            side = if (direction == WorldModulePortDirection.INPUT) WorldPortSide.LEFT else WorldPortSide.RIGHT,
            index = index,
        )
    }

    @Synchronized
    fun samePotential(first: WorldPort, second: WorldPort): Boolean {
        validatePort(first)
        validatePort(second)
        return second in potential(first)
    }

    @Synchronized
    fun connectionIds(): List<String> = graphConnections.keys.toList()

    @Synchronized
    fun connectionSharesPotential(connectionId: String, port: WorldPort): Boolean {
        val connection = requireNotNull(graphConnections[connectionId]) { "连接已移除" }
        val members = potential(port)
        return connection.ports.any { it in members }
    }

    @Synchronized
    fun updateRuntimeStates(value: Map<Long, WorldModuleRoutingState>) {
        ensureOpen()
        val filtered = value.filterKeys { it in graphModules }
        if (runtimeStates == filtered) return
        runtimeStates = filtered
        changed()
    }

    @Synchronized
    fun updateConnectionTypes(value: Map<String, Set<FlowType>>) {
        ensureOpen()
        val filtered = value.filterKeys { it in graphConnections }
        if (runtimeConnectionTypes == filtered) return
        runtimeConnectionTypes = filtered
        changed()
    }

    @Synchronized
    fun discoverInterfaces(
        observed: Map<String, WirelessInterfaceNetlink.RadioInterface>,
        managedByAndroid: Set<String>?,
    ) {
        ensureOpen()
        if (topology.discoverInterfaces(this, observed, managedByAndroid)) changed()
    }

    @Synchronized
    fun edit(edit: WorldEdit) {
        ensureOpen()
        when (edit) {
            is WorldEdit.AddModule -> {
                worldModuleContract(edit.kind)
                require(!edit.kind.external) { "外置模块由系统提供" }
                addModule(edit.kind, x = edit.x, y = edit.y)
            }
            is WorldEdit.RemoveModule -> {
                val module = requireNotNull(graphModules[edit.moduleId]) { "模块已移除" }
                require(!module.kind.external) { "外置模块由系统更新" }
                removeModule(edit.moduleId)
            }
            is WorldEdit.Connect -> connect(edit.ports)
            is WorldEdit.Disconnect -> requireNotNull(graphConnections.remove(edit.connectionId)) { "连接已移除" }
            is WorldEdit.MoveModule -> {
                val module = requireNotNull(graphModules[edit.moduleId]) { "模块已移除" }
                for (member in graphModules.values.toList()) {
                    if (member.id == edit.moduleId || (module.radio != null && member.radio == module.radio)) {
                        graphModules[member.id] = member.copy(x = edit.x, y = edit.y)
                    }
                }
                revision++
                currentSnapshot = currentSnapshot.copy(revision = revision, modules = graphModules.values.toList())
                return
            }
        }
        changed()
    }

    @Synchronized
    fun interfaceName(moduleId: Long): String {
        ensureOpen()
        require(moduleId in graphModules) { "网卡映射已移除" }
        return requireNotNull(topology.interfaceName(moduleId)) { "当前模块没有网卡接口名称" }
    }

    @Synchronized
    fun advanceRecipes() = Unit

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        bindings.clear()
        runtimeConnectionTypes = emptyMap()
        topology.close()
    }

    override fun modules(): List<WorldModule> = graphModules.values.toList()
    override fun module(id: Long): WorldModule? = graphModules[id]

    override fun addModule(kind: ModuleKind, name: String, x: Int, y: Int): Long =
        nextModuleId++.also { graphModules[it] = WorldModule(it, kind, name, x, y) }

    override fun updateModule(module: WorldModule) {
        require(module.id in graphModules) { "模块已移除" }
        graphModules[module.id] = module
    }

    override fun removeModule(id: Long) {
        graphModules.remove(id)
        graphConnections.values.removeAll { connection -> connection.ports.any { it.moduleId == id } }
    }

    override fun connectNext(first: Long, second: Long) {
        connect(listOf(nextFreePort(first, WorldPortSide.RIGHT), nextFreePort(second, WorldPortSide.LEFT)))
    }

    override fun hasConnection(first: Long, second: Long): Boolean = graphConnections.values.any { connection ->
        val members = connection.ports.mapTo(hashSetOf()) { it.moduleId }
        first in members && second in members
    }

    private fun connect(ports: List<WorldPort>) {
        require(ports.size >= 2) { "连接至少需要两个端点" }
        require(ports.distinct().size == ports.size) { "连接端点重复" }
        ports.forEach(::validatePort)
        require(graphConnections.values.none { connection -> connection.ports.toSet() == ports.toSet() }) {
            "连接已经存在"
        }
        topology.validateConnection(this, ports)
        val id = UUID.randomUUID().toString()
        graphConnections[id] = GraphConnection(id, ports.toList())
    }

    private fun validatePort(port: WorldPort) {
        val module = requireNotNull(graphModules[port.moduleId]) { "模块已移除" }
        val count = when (port.side) {
            WorldPortSide.LEFT -> module.kind.leftPortCount()
            WorldPortSide.RIGHT -> module.kind.rightPortCount()
        }
        require(port.index >= 0 && (count == Int.MAX_VALUE || port.index < count)) { "模块端口不存在" }
    }

    private fun nextFreePort(moduleId: Long, side: WorldPortSide): WorldPort {
        val module = requireNotNull(graphModules[moduleId]) { "模块已移除" }
        val count = when (side) {
            WorldPortSide.LEFT -> module.kind.leftPortCount()
            WorldPortSide.RIGHT -> module.kind.rightPortCount()
        }
        require(count != 0) { "模块此侧没有端口" }
        return WorldPort(moduleId, side, 0)
    }

    private fun potential(start: WorldPort): Set<WorldPort> {
        val result = linkedSetOf(start)
        val pending = ArrayDeque<WorldPort>().apply { add(start) }
        while (pending.isNotEmpty()) {
            val current = pending.removeFirst()
            graphConnections.values.filter { current in it.ports }.forEach { connection ->
                connection.ports.forEach { port -> if (result.add(port)) pending.add(port) }
            }
        }
        return result
    }

    private fun changed() {
        revision++
        currentSnapshot = rebuild()
    }

    private fun rebuild(): WorldSnapshot {
        bindings.clear()
        val attached = graphConnections.values.flatMap { connection ->
            connection.ports.map { port -> port.moduleId to connection }
        }.groupBy({ it.first }, { it.second })

        fun publish(
            moduleId: Long,
            type: FlowType,
            backend: Long = moduleId,
            sourceName: String? = null,
            interfaceMode: Int? = null,
        ): Boolean {
            var didChange = false
            for (connection in attached[moduleId].orEmpty()) {
                val key = connection.id to type
                if (key !in bindings) {
                    bindings[key] = Binding(type, moduleId, backend, sourceName, interfaceMode)
                    didChange = true
                }
            }
            return didChange
        }

        fun inputs(moduleId: Long): List<Binding> = attached[moduleId].orEmpty().flatMap { connection ->
            FlowType.entries.mapNotNull { type -> bindings[connection.id to type] }
        }.filter { it.providerModule != moduleId }

        fun recipeFor(module: WorldModule, values: List<Binding>): WorldRecipe? {
            val counts = values.groupingBy { it.type }.eachCount()
            val modes = values.filter { it.type == FlowType.INTERFACE }.mapNotNull { it.interfaceMode }.distinct()
            val mode = modes.singleOrNull()
            return module.kind.recipes.sortedByDescending(WorldRecipe::specificity)
                .firstOrNull { it.matches(counts, mode) }
        }

        graphModules.values.forEach { module ->
            val state = runtimeStates[module.id] ?: return@forEach
            val sourceRecipe = module.kind.recipes.sortedByDescending(WorldRecipe::specificity)
                .firstOrNull { it.requirements.isEmpty() }
            if (state.available && sourceRecipe != null) {
                sourceRecipe.outputs.forEach { type ->
                    val name = state.outputName ?: module.name
                    publish(module.id, type, module.id, name, topology.interfaceMode(name))
                }
            }
        }

        val maximumPasses = (graphModules.size * (FlowType.entries.size + 1)).coerceAtLeast(1)
        repeat(maximumPasses) {
            var passChanged = false
            for (module in graphModules.values) {
                val values = inputs(module.id)
                val recipe = recipeFor(module, values) ?: continue
                val state = runtimeStates[module.id] ?: continue
                if (!state.available) continue
                val sourceName = state.outputName ?: values.firstNotNullOfOrNull { it.sourceName } ?: module.name
                val mode = values.filter { it.type == FlowType.INTERFACE }
                    .mapNotNull { it.interfaceMode }.distinct().singleOrNull()
                recipe.outputs.forEach { type ->
                    passChanged = publish(module.id, type, module.id, sourceName, mode) || passChanged
                }
            }
            if (!passChanged) return@repeat
        }

        val errors = mutableMapOf<Long, String>()
        for ((moduleId, module) in graphModules.toMap()) {
            val values = inputs(moduleId)
            val counts = values.groupingBy { it.type }.eachCount()
            val recipe = recipeFor(module, values)
            val state = runtimeStates[moduleId]
            val error = state?.error
            val status = when {
                error != null -> ModuleStatus.ERROR
                recipe != null && state?.available == true -> ModuleStatus.WORKING
                recipe != null -> ModuleStatus.IDLE
                else -> ModuleStatus.BLOCKED
            }
            val reason = when {
                error != null -> error
                topology.interfaceName(moduleId) != null -> topology.interfaceMode(module.name)?.let { mode ->
                    when (mode) {
                        2 -> "managed模式"
                        6 -> "monitor模式"
                        else -> "系统接口类型$mode"
                    }
                }
                recipe != null && state?.available != true -> "模块资源初始化中"
                FlowType.INTERFACE in counts && module.kind.recipes.any { it.interfaceMode != null } -> "网卡模式不符合配方"
                else -> "连接数据不符合配方，" + counts.entries.joinToString("，") {
                    it.key.label + "数量" + it.value
                }
            }
            if (!reason.isNullOrEmpty()) errors[moduleId] = reason
            graphModules[moduleId] = module.copy(status = status, recipe = recipe)
        }

        val routedConnections = graphConnections.values.map { connection ->
            WorldConnection(
                id = connection.id,
                ports = connection.ports,
                types = runtimeConnectionTypes[connection.id].orEmpty().toList(),
            )
        }
        return WorldSnapshot(
            revision = revision,
            modules = graphModules.values.toList(),
            connections = routedConnections + topology.visualConnections(),
            errors = errors,
        )
    }

    private fun ensureOpen() = check(!closed) { "世界已关闭" }

}
