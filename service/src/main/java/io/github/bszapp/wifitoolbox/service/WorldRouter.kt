package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.recipes
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.WorldWire
import io.github.bszapp.wifitoolbox.contract.world.inputCount
import io.github.bszapp.wifitoolbox.contract.world.outputCount
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleKindAt
import java.util.UUID

internal data class ManagerInput(val name: String, val mode: Int)

internal class WorldRouter {
    private data class AutomaticManagedBranch(
        val manager: Long,
        val splitter: Long,
    )
    private data class AutomaticMonitorBranch(
        val interfaceName: String,
        val capture: Long,
    )
    private data class Edge(val id: Long, val from: WorldPort, val to: WorldPort)
    private data class Binding(
        val source: WorldPort,
        val type: FlowType,
        val backend: Long,
        val sourceName: String? = null,
        val managerMode: Int? = null,
    )

    val id: String = UUID.randomUUID().toString()
    private var nextId = 1L
    private var revision = 0L
    private var closed = false
    private val modules = linkedMapOf<Long, WorldModule>()
    private val edges = linkedMapOf<Long, Edge>()
    private val interfaces = mutableMapOf<String, Long>()
    private var interfaceModes = emptyMap<String, Int>()
    private val androidMappings = linkedMapOf<String, Long>()
    private val usableManagers = mutableMapOf<Long, ManagerInput>()
    private val managerErrors = mutableMapOf<Long, String>()
    private val bindings = mutableMapOf<Long, Binding>()
    private val automaticManagedBranches = linkedMapOf<String, AutomaticManagedBranch>()
    private val automaticMonitorBranches = linkedMapOf<String, AutomaticMonitorBranch>()
    private var bottomInterfaceAccess = false
    private var androidSourceAvailable = false

    private val androidId = addModule(io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkKind, x = 0, y = 120)
    private val scanId = addModule(io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerKind, x = 540, y = 0)
    private val defaultSplitterId = addModule(io.github.bszapp.wifitoolbox.contract.world.WorldSplitterKind, x = 540, y = 250)
    private val connectionId = addModule(io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind, x = 810, y = 0)
    private val auditId = addModule(io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditKind, x = 810, y = 430)
    private var scannerOutputs = emptySet<Long>()
    private var pendingScanFeedback = false
    private var currentSnapshot: WorldSnapshot

    init {
        addEdge(WorldPort(androidId, 0), WorldPort(scanId, 0))
        addEdge(WorldPort(androidId, 1), WorldPort(defaultSplitterId, 0))
        addEdge(WorldPort(scanId, 0), WorldPort(connectionId, 0))
        addEdge(WorldPort(defaultSplitterId, 0), WorldPort(connectionId, 1))
        addEdge(WorldPort(scanId, 1), WorldPort(auditId, 0))
        addEdge(WorldPort(defaultSplitterId, 1), WorldPort(auditId, 1))
        currentSnapshot = rebuild()
    }

    @Synchronized
    fun snapshot(): WorldSnapshot {
        ensureOpen()
        return currentSnapshot
    }

    @Synchronized
    fun module(worldId: String, moduleId: Long): WorldModule {
        ensureWorld(worldId)
        return requireNotNull(modules[moduleId]) { "模块已移除" }
    }

    private fun connectionUuid(edgeId: Long): String = UUID.nameUUIDFromBytes(
        "$id:$edgeId".toByteArray(Charsets.UTF_8),
    ).toString()

    private fun edgeByConnectionUuid(connectionUuid: String): Edge? =
        edges.values.firstOrNull { connectionUuid(it.id) == connectionUuid }

    @Synchronized
    fun inputConnectionUuids(worldId: String, moduleId: Long, type: FlowType): List<String> {
        ensureWorld(worldId)
        require(moduleId in modules) { "模块已移除" }
        return edges.values.asSequence()
            .filter { it.to.moduleId == moduleId && bindings[it.id]?.type == type }
            .sortedWith(compareBy<Edge> { it.to.index }.thenBy { it.id })
            .map { connectionUuid(it.id) }
            .toList()
    }

    @Synchronized
    fun outputConnectionUuids(worldId: String, moduleId: Long, type: FlowType): List<String> {
        ensureWorld(worldId)
        require(moduleId in modules) { "模块已移除" }
        return edges.values.asSequence()
            .filter { edge ->
                val binding = bindings[edge.id]
                binding?.source?.moduleId == moduleId && binding.type == type &&
                    modules[edge.to.moduleId]?.kind?.isWorldSplitter() != true
            }
            .sortedWith(compareBy<Edge> { it.from.index }.thenBy { it.id })
            .map { connectionUuid(it.id) }
            .toList()
    }

    @Synchronized
    fun connectionProvider(
        worldId: String,
        moduleId: Long,
        connectionUuid: String,
        type: FlowType,
    ): Long {
        ensureWorld(worldId)
        val edge = requireNotNull(edgeByConnectionUuid(connectionUuid)) { "连接已移除" }
        require(edge.to.moduleId == moduleId) { "连接不属于当前模块" }
        val binding = requireNotNull(bindings[edge.id]) { "连接尚未提供数据" }
        require(binding.type == type) { "连接类型不匹配" }
        return binding.backend
    }

    @Synchronized
    fun connectionSourceName(
        worldId: String,
        moduleId: Long,
        connectionUuid: String,
        type: FlowType,
    ): String {
        ensureWorld(worldId)
        val edge = requireNotNull(edgeByConnectionUuid(connectionUuid)) { "连接已移除" }
        require(edge.to.moduleId == moduleId) { "连接不属于当前模块" }
        val binding = requireNotNull(bindings[edge.id]) { "连接尚未提供数据" }
        require(binding.type == type) { "连接类型不匹配" }
        return requireNotNull(binding.sourceName) { "连接没有接口名称" }
    }

    @Synchronized
    fun connectionWireId(worldId: String, moduleId: Long, connectionUuid: String): Long {
        ensureWorld(worldId)
        val edge = requireNotNull(edgeByConnectionUuid(connectionUuid)) { "连接已移除" }
        require(edge.to.moduleId == moduleId) { "连接不属于当前模块" }
        return edge.id
    }

    @Synchronized
    fun connectionUuid(worldId: String, moduleId: Long, wireId: Long, type: FlowType): String {
        ensureWorld(worldId)
        val edge = requireNotNull(edges[wireId]) { "连接已移除" }
        require(edge.to.moduleId == moduleId) { "连接不属于当前模块" }
        require(bindings[wireId]?.type == type) { "连接类型不匹配" }
        return connectionUuid(wireId)
    }

    @Synchronized
    fun moduleIds(kind: ModuleKind): List<Long> {
        ensureOpen()
        return modules.values.filter { it.kind == kind }.map { it.id }
    }

    @Synchronized
    fun discoverInterfaces(observed: Map<String, WirelessInterfaceNetlink.RadioInterface>, managedByAndroid: Set<String>?) {
        ensureOpen()
        val mapped = (managedByAndroid ?: androidMappings.keys).intersect(observed.keys)
        val modes = observed.mapValues { it.value.mode }
        val directAccess = observed.values.any { it.directAccess }
        if (modes == interfaceModes && androidMappings.keys == mapped &&
            observed.all { (name, iface) -> modules[interfaces[name]]?.radio == iface.phy } &&
            (!directAccess || bottomInterfaceAccess)) return
        if (directAccess) bottomInterfaceAccess = true
        interfaceModes = modes
        androidMappings.keys.retainAll(mapped)
        (mapped - androidMappings.keys).sorted().forEach { androidMappings[it] = nextId++ }
        (interfaces.keys - observed.keys).forEach { name ->
            removeModule(interfaces.remove(name) ?: return@forEach)
        }
        for ((name, iface) in observed.toSortedMap()) {
            val current = interfaces[name]?.let(modules::get)
            if (current != null) {
                if (current.radio != iface.phy) modules[current.id] = current.copy(radio = iface.phy)
                continue
            }
            val sibling = modules.values.firstOrNull { iface.phy != null && it.radio == iface.phy }
            val x = sibling?.x ?: generateSequence(-270) { it - 270 }.first { column ->
                modules.values.none { it.x == column }
            }
            val id = addModule(io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind, name, x, sibling?.y ?: 0)
            modules[id] = modules.getValue(id).copy(radio = iface.phy)
            interfaces[name] = id
        }
        synchronizeAutomaticHardwareRoutes(observed)
        changed()
    }

    private fun synchronizeAutomaticHardwareRoutes(
        observed: Map<String, WirelessInterfaceNetlink.RadioInterface>,
    ) {
        val wlanNames = if (bottomInterfaceAccess) {
            observed.keys.filter { it.startsWith("wlan") }.sorted()
        } else {
            emptyList()
        }
        (automaticManagedBranches.keys - wlanNames.toSet()).toList().forEach(::removeAutomaticManagedBranch)
        wlanNames.forEachIndexed { index, name ->
            val current = automaticManagedBranches[name]
            if (current != null && automaticManagedBranchValid(name, current)) return@forEachIndexed
            if (current != null) removeAutomaticManagedBranch(name)
            val y = 560 + index * 180
            val manager = addModule(io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind, x = 0, y = y)
            val splitter = addModule(io.github.bszapp.wifitoolbox.contract.world.WorldSplitterKind, x = 540, y = y)
            automaticManagedBranches[name] = AutomaticManagedBranch(manager, splitter)
            connectNext(requireNotNull(interfaces[name]), manager)
            connectNext(manager, splitter)
            connectNext(splitter, connectionId)
            connectNext(splitter, auditId)
        }

        val firstWlanByPhy = wlanNames.mapNotNull { name ->
            observed[name]?.phy?.let { phy -> phy to name }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, names) -> names.min() }
        (automaticMonitorBranches.keys - firstWlanByPhy.keys).toList().forEach(::removeAutomaticMonitorBranch)
        firstWlanByPhy.toSortedMap().entries.forEachIndexed { index, (phy, name) ->
            val current = automaticMonitorBranches[phy]
            if (current != null && current.interfaceName == name && automaticMonitorBranchValid(current)) {
                return@forEachIndexed
            }
            if (current != null) removeAutomaticMonitorBranch(phy)
            val y = 560 + wlanNames.size * 180 + index * 180
            val capture = addModule(io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureKind, x = 540, y = y)
            automaticMonitorBranches[phy] = AutomaticMonitorBranch(name, capture)
            connectNext(requireNotNull(automaticManagedBranches[name]).manager, capture)
        }
    }

    private fun automaticManagedBranchValid(name: String, branch: AutomaticManagedBranch): Boolean {
        val source = interfaces[name] ?: return false
        return modules[branch.manager]?.kind == io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind &&
            modules[branch.splitter]?.kind?.isWorldSplitter() == true &&
            hasEdge(source, branch.manager) && hasEdge(branch.manager, branch.splitter) &&
            hasEdge(branch.splitter, connectionId) &&
            hasEdge(branch.splitter, auditId)
    }

    private fun automaticMonitorBranchValid(branch: AutomaticMonitorBranch): Boolean {
        val manager = automaticManagedBranches[branch.interfaceName]?.manager ?: return false
        return modules[branch.capture]?.kind == io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureKind && hasEdge(manager, branch.capture)
    }

    private fun hasEdge(from: Long, to: Long): Boolean =
        edges.values.any { it.from.moduleId == from && it.to.moduleId == to }

    private fun connectNext(from: Long, to: Long) {
        val output = generateSequence(0) { it + 1 }.first { index ->
            edges.values.none { it.from == WorldPort(from, index) }
        }
        val input = generateSequence(0) { it + 1 }.first { index ->
            edges.values.none { it.to == WorldPort(to, index) }
        }
        connect(WorldPort(from, output), WorldPort(to, input))
    }

    private fun removeAutomaticManagedBranch(name: String) {
        val branch = automaticManagedBranches.remove(name) ?: return
        removeModule(branch.manager)
        removeModule(branch.splitter)
    }

    private fun removeAutomaticMonitorBranch(phy: String) {
        val branch = automaticMonitorBranches.remove(phy) ?: return
        removeModule(branch.capture)
    }

    @Synchronized
    fun edit(worldId: String, operation: Int, first: Long, firstPort: Int, second: Long, secondPort: Int) {
        ensureWorld(worldId)
        when (operation) {
            0 -> {
                val kind = worldModuleKindAt(firstPort)
                require(!kind.external) { "外置模块由系统提供" }
                addModule(kind, x = first.toInt(), y = second.toInt())
            }
            1 -> {
                val module = requireNotNull(modules[first]) { "模块已移除" }
                require(!module.kind.external) { "外置模块由系统更新" }
                removeModule(first)
            }
            2 -> connect(WorldPort(first, firstPort), WorldPort(second, secondPort))
            3 -> requireNotNull(edges.remove(first)) { "连线已移除" }
            4 -> {
                val module = requireNotNull(modules[first]) { "模块已移除" }
                for (member in modules.values.toList()) {
                    if (member.id == first || (module.radio != null && member.radio == module.radio)) {
                        modules[member.id] = member.copy(x = firstPort, y = secondPort)
                    }
                }
                revision++
                currentSnapshot = currentSnapshot.copy(revision = revision, modules = modules.values.toList())
                return
            }
            else -> error("未知的路由操作")
        }
        changed()
    }

    @Synchronized
    fun interfaceName(worldId: String, moduleId: Long): String {
        ensureWorld(worldId)
        val module = requireNotNull(modules[moduleId]) { "网卡映射已移除" }
        require(module.kind == io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind) { "不是外置网卡映射" }
        return module.name
    }

    @Synchronized
    fun managerState(ready: Map<Long, ManagerInput>, errors: Map<Long, String>) {
        ensureOpen()
        if (usableManagers == ready && managerErrors == errors) return
        usableManagers.clear()
        usableManagers.putAll(ready)
        managerErrors.clear()
        managerErrors.putAll(errors)
        changed()
    }

    @Synchronized
    fun setAndroidSourceAvailable(available: Boolean) {
        ensureOpen()
        if (androidSourceAvailable == available) return
        androidSourceAvailable = available
        changed()
    }

    @Synchronized
    fun validMonitorEndpoint(endpoint: Long): Boolean =
        modules[endpoint]?.kind == io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind && usableManagers[endpoint]?.mode == 6

    @Synchronized
    fun validManagedEndpoint(endpoint: Long): Boolean = when {
        endpoint == androidId -> androidSourceAvailable
        modules[endpoint]?.kind == io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind -> usableManagers[endpoint]?.mode == 2
        else -> false
    }

    @Synchronized
    fun systemManagedEndpoint(endpoint: Long): Boolean = endpoint == androidId

    @Synchronized
    fun close() {
        closed = true
        bindings.clear()
    }

    private fun ensureOpen() = check(!closed) { "世界已关闭" }

    private fun ensureWorld(worldId: String) {
        ensureOpen()
        require(worldId == id) { "世界已重新启动" }
    }

    private fun addModule(kind: ModuleKind, name: String = kind.label, x: Int, y: Int): Long =
        nextId++.also { modules[it] = WorldModule(it, kind, name, x, y) }

    private fun removeModule(id: Long) {
        modules.remove(id)
        edges.values.removeAll { it.from.moduleId == id || it.to.moduleId == id }
    }

    private fun addEdge(from: WorldPort, to: WorldPort) {
        val id = nextId++
        edges[id] = Edge(id, from, to)
    }

    private fun connect(from: WorldPort, to: WorldPort) {
        val source = requireNotNull(modules[from.moduleId]) { "输出模块已移除" }
        val sink = requireNotNull(modules[to.moduleId]) { "输入模块已移除" }
        require(from.index in 0 until source.kind.outputCount()) { "输出端口不存在" }
        require(to.index in 0 until sink.kind.inputCount()) { "输入端口不存在" }
        require(edges.values.none { it.from == from || it.to == to }) { "连接点已使用" }
        if (source.kind == io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind && sink.kind == io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind) {
            require(edges.values.none { it.from.moduleId == source.id && modules[it.to.moduleId]?.kind == io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind }) {
                "这个网卡接口已经连接网卡管理器"
            }
        }
        addEdge(from, to)
    }

    @Synchronized
    fun advanceRecipes() {
        if (pendingScanFeedback && !closed) changed()
    }

    private fun changed() {
        revision++
        currentSnapshot = rebuild()
    }

    private fun rebuild(): WorldSnapshot {
        bindings.clear()
        val outgoing = edges.values.groupBy { it.from.moduleId }
        val queue = ArrayDeque<Pair<Edge, Binding>>()

        fun publish(
            moduleId: Long,
            type: FlowType,
            backend: Long = moduleId,
            sourceName: String? = null,
            managerMode: Int? = null,
        ) {
            val binding = Binding(WorldPort(moduleId, 0), type, backend, sourceName, managerMode)
            outgoing[moduleId].orEmpty().forEach { queue.add(it to binding) }
        }

        modules.forEach { (id, module) ->
            when (module.kind) {
                io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkKind -> if (androidSourceAvailable) {
                    publish(id, FlowType.MANAGED, id, "系统API")
                }
                io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind -> publish(id, FlowType.INTERFACE, sourceName = module.name)
                else -> Unit
            }
        }
        val byModule = edges.values.groupBy { it.to.moduleId }
        fun inputCounts(module: Long): Map<FlowType, Int> =
            byModule[module].orEmpty().mapNotNull { bindings[it.id]?.type }.groupingBy { it }.eachCount()

        val emitted = mutableSetOf<Long>()
        while (queue.isNotEmpty()) {
            val (edge, binding) = queue.removeFirst()
            if (bindings.putIfAbsent(edge.id, binding) != null) continue
            val sink = modules.getValue(edge.to.moduleId)
            // 多输入扫描控制器等到全部上游到达后再决定输出。
            if (sink.kind == io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerKind || sink.kind.panel) continue
            val mode = binding.managerMode ?: interfaceModes[modules[binding.backend]?.name]
            val recipe = sink.kind.recipes.firstOrNull { it.matches(mapOf(binding.type to 1), mode) } ?: continue
            if (sink.kind.isWorldSplitter()) {
                for (child in outgoing[sink.id].orEmpty()) {
                    queue.add(child to binding)
                }
            } else if (recipe.output != null && emitted.add(sink.id)) {
                when (sink.kind) {
                    io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind -> {
                        val name = binding.sourceName ?: continue
                        val managerMode = interfaceModes[name] ?: continue
                        if (usableManagers[sink.id] != ManagerInput(name, managerMode)) continue
                        when (recipe) {
                            io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerManagedRecipe -> {
                                publish(sink.id, FlowType.MANAGED, sink.id, name, managerMode)
                            }
                            io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerMonitorRecipe -> {
                                publish(sink.id, FlowType.MONITOR, sink.id, name, managerMode)
                            }
                            else -> Unit
                        }
                    }
                    else -> publish(sink.id, requireNotNull(recipe.output), sink.id)
                }
            }
        }
        // 扫描流只可被功能页消费。直接送入另一个扫描控制器的输出在下一轮参与其配方。
        fun deliverScanEdge(edge: Edge, binding: Binding, visited: MutableSet<Long>) {
            if (!visited.add(edge.id)) return
            bindings[edge.id] = binding
            val sink = modules.getValue(edge.to.moduleId)
            if (sink.kind.isWorldSplitter()) {
                outgoing[sink.id].orEmpty().forEach { child -> deliverScanEdge(child, binding, visited) }
            }
        }
        fun deliverScans(sources: Set<Long>) {
            val visited = mutableSetOf<Long>()
            for (source in sources) for (edge in outgoing[source].orEmpty()) {
                deliverScanEdge(
                    edge,
                    Binding(WorldPort(source, edge.from.index), FlowType.SCAN, source),
                    visited,
                )
            }
        }
        val scanners = modules.values.filter { it.kind == io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerKind }
        val previous = scannerOutputs.intersect(scanners.mapTo(hashSetOf()) { it.id })
        deliverScans(previous)
        val scannerInputs = scanners.associate { it.id to inputCounts(it.id) }
        val matchedScanners = scannerInputs.filterValues { io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerRecipe.matches(it, null) }.keys
        val next = matchedScanners
        bindings.entries.removeAll { (_, binding) ->
            binding.type == FlowType.SCAN && binding.source.moduleId in previous
        }
        scannerOutputs = next
        deliverScans(next)
        pendingScanFeedback = scanners.any { io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerRecipe.matches(inputCounts(it.id), null) != (it.id in matchedScanners) }

        val errors = mutableMapOf<Long, String>()
        for ((id, module) in modules.toMap()) {
            val counts = scannerInputs[id] ?: inputCounts(id)
            val input = byModule[id]?.firstOrNull()?.let { bindings[it.id] }
            val mode = input?.let { interfaceModes[modules[it.backend]?.name] }
            val recipes = module.kind.recipes
            val recipe = when (module.kind) {
                io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkKind -> io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkSystemRecipe.takeIf { androidSourceAvailable }
                io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerKind -> io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerRecipe.takeIf { id in matchedScanners }
                else -> recipes.firstOrNull { it.matches(counts, mode) }
            }
            val error = managerErrors[id]
            val status = when {
                error != null -> ModuleStatus.ERROR
                recipe != null -> ModuleStatus.WORKING
                recipes.any { it.acceptsIngredients(counts, mode) } -> ModuleStatus.IDLE
                else -> ModuleStatus.BLOCKED
            }
            val reason = when {
                error != null -> error
                module.kind == io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind -> interfaceModes[module.name]?.let {
                    when (it) { 2 -> "managed模式"; 6 -> "monitor模式"; else -> "系统接口类型$it" }
                }
                module.kind == io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerKind && recipe != null && id !in usableManagers -> "网卡管理会话启动中"
                status == ModuleStatus.BLOCKED && FlowType.INTERFACE in counts && recipes.any { it.interfaceMode != null } -> "网卡模式不符合配方"
                status == ModuleStatus.BLOCKED -> "输入不符合配方，" + counts.entries.joinToString("，") { it.key.label + "数量" + it.value }
                else -> null
            }
            if (reason != null) errors[id] = reason
            modules[id] = module.copy(status = status, recipe = recipe)
        }
        val userWires = edges.values.map { WorldWire(it.id, it.from, it.to, bindings[it.id]?.type) }
        val mappedWires = androidMappings.entries.mapIndexed { index, (name, mappingId) ->
            WorldWire(mappingId, WorldPort(interfaces.getValue(name), -1), WorldPort(androidId, -1 - index),
                FlowType.INTERFACE, readOnly = true)
        }
        return WorldSnapshot(
            id, revision, modules.values.toList(), userWires + mappedWires,
            errors,
        )
    }
}
