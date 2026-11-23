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
import java.util.UUID

internal data class ManagerInput(val name: String, val mode: Int)
internal data class MonitorRoute(val endpoint: Long, val name: String)
internal data class MonitorInput(val wire: Long, val index: Int, val route: MonitorRoute) {
    val label get() = "输入" + (index + 1)
}
internal data class ManagedRoute(
    val endpoint: Long,
    val name: String,
    val supportsWps: Boolean,
)
internal data class ManagedInput(val wire: Long, val index: Int, val route: ManagedRoute)
internal data class ScanInput(val wire: Long, val index: Int, val scanner: Long)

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
        val managedRoutes: List<ManagedRoute> = emptyList(),
        val sourceName: String? = null,
        val managerMode: Int? = null,
        val scanEndpoints: List<Long> = emptyList(),
        val monitorRoute: MonitorRoute? = null,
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
    private var captureErrors = emptyMap<Long, String>()
    private val actionErrors = mutableMapOf<Long, String>()
    private val bindings = mutableMapOf<Long, Binding>()
    private val automaticManagedBranches = linkedMapOf<String, AutomaticManagedBranch>()
    private val automaticMonitorBranches = linkedMapOf<String, AutomaticMonitorBranch>()
    private var bottomInterfaceAccess = false
    private var androidSourceAvailable = false

    private val androidId = addModule(ModuleKind.ANDROID, x = 0, y = 120)
    private val scanId = addModule(ModuleKind.SCANNER, x = 540, y = 0)
    private val defaultSplitterId = addModule(ModuleKind.SPLITTER, x = 540, y = 250)
    private val connectionId = addModule(ModuleKind.CONNECTION, x = 810, y = 0)
    private val auditId = addModule(ModuleKind.AUDIT, x = 810, y = 430)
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
            val id = addModule(ModuleKind.INTERFACE, name, x, sibling?.y ?: 0)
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
            val manager = addModule(ModuleKind.CARD_MANAGER, x = 0, y = y)
            val splitter = addModule(ModuleKind.SPLITTER, x = 540, y = y)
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
            val capture = addModule(ModuleKind.CAPTURE, x = 540, y = y)
            automaticMonitorBranches[phy] = AutomaticMonitorBranch(name, capture)
            connectNext(requireNotNull(automaticManagedBranches[name]).manager, capture)
        }
    }

    private fun automaticManagedBranchValid(name: String, branch: AutomaticManagedBranch): Boolean {
        val source = interfaces[name] ?: return false
        return modules[branch.manager]?.kind == ModuleKind.CARD_MANAGER &&
            modules[branch.splitter]?.kind == ModuleKind.SPLITTER &&
            hasEdge(source, branch.manager) && hasEdge(branch.manager, branch.splitter) &&
            hasEdge(branch.splitter, connectionId) &&
            hasEdge(branch.splitter, auditId)
    }

    private fun automaticMonitorBranchValid(branch: AutomaticMonitorBranch): Boolean {
        val manager = automaticManagedBranches[branch.interfaceName]?.manager ?: return false
        return modules[branch.capture]?.kind == ModuleKind.CAPTURE && hasEdge(manager, branch.capture)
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
                val kind = ModuleKind.entries.getOrNull(firstPort) ?: error("无效的模块类型")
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
        require(module.kind == ModuleKind.INTERFACE) { "不是外置网卡映射" }
        return module.name
    }

    @Synchronized
    fun managerInputs(): Map<Long, ManagerInput> {
        ensureOpen()
        return modules.values.filter { it.kind == ModuleKind.CARD_MANAGER }.mapNotNull { module ->
            val edge = edges.values.firstOrNull { it.to.moduleId == module.id } ?: return@mapNotNull null
            val binding = bindings[edge.id]?.takeIf { it.type == FlowType.INTERFACE } ?: return@mapNotNull null
            val name = modules.getValue(binding.backend).name
            val mode = interfaceModes[name] ?: return@mapNotNull null
            if (mode == 2 || mode == 6) module.id to ManagerInput(name, mode) else null
        }.toMap()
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
    fun scannerInputs(worldId: String, moduleId: Long): List<ManagedInput> {
        ensureWorld(worldId)
        val module = requireNotNull(modules[moduleId]) { "模块已移除" }
        if (module.kind != ModuleKind.SCANNER || module.recipe != WorldRecipe.SCAN) return emptyList()
        return incoming(moduleId).mapNotNull { (edge, binding) ->
            if (binding.type != FlowType.MANAGED) return@mapNotNull null
            val route = binding.managedRoutes.singleOrNull() ?: return@mapNotNull null
            ManagedInput(edge.id, edge.to.index, route)
        }.sortedWith(compareBy<ManagedInput> { it.index }.thenBy { it.wire })
    }

    @Synchronized
    fun scanInputs(worldId: String, moduleId: Long): List<ScanInput> {
        ensureWorld(worldId)
        return incoming(moduleId).mapNotNull { (edge, binding) ->
            if (binding.type != FlowType.SCAN) return@mapNotNull null
            binding.scanEndpoints.singleOrNull()?.let { ScanInput(edge.id, edge.to.index, it) }
        }.sortedWith(compareBy<ScanInput> { it.index }.thenBy { it.wire })
    }

    @Synchronized
    fun connectionInputs(worldId: String, moduleId: Long): List<ManagedInput> {
        ensureWorld(worldId)
        val module = requireNotNull(modules[moduleId]) { "模块已移除" }
        if (module.kind != ModuleKind.CONNECTION || module.recipe != WorldRecipe.CONNECT) return emptyList()
        return incoming(moduleId).mapNotNull { (edge, binding) ->
            if (binding.type != FlowType.MANAGED) return@mapNotNull null
            val route = binding.managedRoutes.singleOrNull() ?: return@mapNotNull null
            ManagedInput(edge.id, edge.to.index, route)
        }.sortedWith(compareBy<ManagedInput> { it.index }.thenBy { it.wire })
    }

    @Synchronized
    fun connectionInput(worldId: String, moduleId: Long, inputId: Long): ManagedInput? =
        connectionInputs(worldId, moduleId).firstOrNull { it.wire == inputId }

    @Synchronized
    fun wpsRouteDiagnostic(worldId: String, moduleId: Long): String {
        ensureWorld(worldId)
        val module = modules[moduleId]
        val incoming = incoming(moduleId).joinToString(prefix = "[", postfix = "]") { (edge, binding) ->
            val backend = modules[binding.backend]
            "wire=${edge.id},port=${edge.to.index},source=${binding.source.moduleId}:${binding.source.index}," +
                "type=${binding.type},backend=${binding.backend},backendKind=${backend?.kind}," +
                "backendName=${backend?.name},backendStatus=${backend?.status},backendRecipe=${backend?.recipe}"
        }
        return "module=$moduleId,kind=${module?.kind},recipe=${module?.recipe},status=${module?.status}," +
            "incoming=$incoming,managedInputs=${connectionInputs(worldId, moduleId)}"
    }

    @Synchronized
    fun auditReady(worldId: String, moduleId: Long): Boolean {
        ensureWorld(worldId)
        val module = requireNotNull(modules[moduleId]) { "模块已移除" }
        return module.kind == ModuleKind.AUDIT && module.recipe == WorldRecipe.AUDIT
    }

    @Synchronized
    fun auditRoutes(worldId: String, moduleId: Long): List<ManagedRoute> {
        if (!auditReady(worldId, moduleId)) return emptyList()
        return auditInputs(worldId, moduleId).map { it.route }
    }

    /**
     * 漏洞检测调度以接入模块的每条MANAGED线路为窗口。这里保留线路ID和输入口，
     * 不按后端、来源名称或路由值合并；同一上游经不同线路接入时仍是不同输入。
     */
    @Synchronized
    fun auditInputs(worldId: String, moduleId: Long): List<ManagedInput> {
        if (!auditReady(worldId, moduleId)) return emptyList()
        return incoming(moduleId).mapNotNull { (edge, binding) ->
            if (binding.type != FlowType.MANAGED) return@mapNotNull null
            val route = binding.managedRoutes.singleOrNull() ?: return@mapNotNull null
            ManagedInput(edge.id, edge.to.index, route)
        }.sortedWith(compareBy<ManagedInput> { it.index }.thenBy { it.wire })
    }

    @Synchronized
    fun auditInput(worldId: String, moduleId: Long, inputId: Long): ManagedInput? =
        auditInputs(worldId, moduleId).firstOrNull { it.wire == inputId }

    @Synchronized
    fun captureInputs(worldId: String, moduleId: Long): List<MonitorInput> {
        ensureWorld(worldId)
        require(modules[moduleId]?.kind == ModuleKind.CAPTURE) { "监听模块已移除" }
        if (modules[moduleId]?.recipe != WorldRecipe.CAPTURE) return emptyList()
        return incoming(moduleId).mapNotNull { (edge, binding) ->
            if (binding.type != FlowType.MONITOR) return@mapNotNull null
            val route = binding.monitorRoute ?: return@mapNotNull null
            MonitorInput(edge.id, edge.to.index, route)
        }.sortedBy { it.index }
    }

    @Synchronized
    fun validMonitorRoute(route: MonitorRoute): Boolean =
        modules[route.endpoint]?.kind == ModuleKind.CARD_MANAGER && usableManagers[route.endpoint]?.mode == 6

    @Synchronized
    fun validManagedRoute(route: ManagedRoute): Boolean = when {
        route.endpoint == androidId -> androidSourceAvailable
        modules[route.endpoint]?.kind == ModuleKind.CARD_MANAGER -> usableManagers[route.endpoint]?.mode == 2
        else -> false
    }

    @Synchronized
    fun systemManagedEndpoint(endpoint: Long): Boolean = endpoint == androidId

    @Synchronized
    fun captureFailures(errors: Map<Long, String>) {
        if (errors == captureErrors || closed) return
        captureErrors = errors
        changed()
    }

    @Synchronized
    fun actionFailure(module: Long, error: String?) {
        if (module !in modules || error == actionErrors[module]) return
        if (error == null) actionErrors.remove(module) else actionErrors[module] = error
        changed()
    }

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
        actionErrors.remove(id)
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
        if (source.kind == ModuleKind.INTERFACE && sink.kind == ModuleKind.CARD_MANAGER) {
            require(edges.values.none { it.from.moduleId == source.id && modules[it.to.moduleId]?.kind == ModuleKind.CARD_MANAGER }) {
                "这个网卡接口已经连接网卡管理器"
            }
        }
        addEdge(from, to)
    }

    private fun incoming(moduleId: Long): List<Pair<Edge, Binding>> =
        edges.values.filter { it.to.moduleId == moduleId }.mapNotNull { edge ->
            bindings[edge.id]?.let { edge to it }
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
            managedRoutes: List<ManagedRoute> = emptyList(),
            sourceName: String? = null,
            managerMode: Int? = null,
            scanEndpoints: List<Long> = emptyList(),
            monitorRoute: MonitorRoute? = null,
        ) {
            val binding = Binding(WorldPort(moduleId, 0), type, backend, managedRoutes, sourceName,
                managerMode, scanEndpoints, monitorRoute)
            outgoing[moduleId].orEmpty().forEach { queue.add(it to binding) }
        }

        modules.forEach { (id, module) ->
            when (module.kind) {
                ModuleKind.ANDROID -> if (androidSourceAvailable) {
                    val route = ManagedRoute(id, "系统API", false)
                    publish(id, FlowType.MANAGED, id, listOf(route), route.name)
                }
                ModuleKind.INTERFACE -> publish(id, FlowType.INTERFACE, sourceName = module.name)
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
            if (sink.kind == ModuleKind.SCANNER || sink.kind.panel) continue
            val mode = binding.managerMode ?: interfaceModes[modules[binding.backend]?.name]
            val recipe = sink.kind.recipes.firstOrNull { it.matches(mapOf(binding.type to 1), mode) } ?: continue
            if (sink.kind == ModuleKind.SPLITTER) {
                for (child in outgoing[sink.id].orEmpty()) {
                    queue.add(child to binding)
                }
            } else if (recipe.output != null && emitted.add(sink.id)) {
                when (sink.kind) {
                    ModuleKind.CARD_MANAGER -> {
                        val name = binding.sourceName ?: continue
                        val managerMode = interfaceModes[name] ?: continue
                        when (recipe) {
                            WorldRecipe.MANAGER -> {
                                val route = ManagedRoute(sink.id, name, true)
                                publish(sink.id, FlowType.MANAGED, sink.id, listOf(route), name, managerMode)
                            }
                            WorldRecipe.MONITOR_MANAGER -> {
                                val route = MonitorRoute(sink.id, name)
                                publish(sink.id, FlowType.MONITOR, sink.id,
                                    sourceName = name, managerMode = managerMode, monitorRoute = route)
                            }
                            else -> Unit
                        }
                    }
                    else -> publish(sink.id, requireNotNull(recipe.output), sink.id)
                }
            }
        }
        // 扫描流只可被功能页消费。直接送入另一个扫描控制器的输出在下一轮参与其配方。
        fun deliverScans(sources: Set<Long>) {
            for (source in sources) for (edge in outgoing[source].orEmpty()) {
                bindings[edge.id] = Binding(WorldPort(source, edge.from.index), FlowType.SCAN, source,
                    scanEndpoints = listOf(source))
            }
        }
        val scanners = modules.values.filter { it.kind == ModuleKind.SCANNER }
        val previous = scannerOutputs.intersect(scanners.mapTo(hashSetOf()) { it.id })
        deliverScans(previous)
        val scannerInputs = scanners.associate { it.id to inputCounts(it.id) }
        val matchedScanners = scannerInputs.filterValues { WorldRecipe.SCAN.matches(it, null) }.keys
        val next = matchedScanners
        for (source in previous) outgoing[source].orEmpty().forEach { bindings.remove(it.id) }
        scannerOutputs = next
        deliverScans(next)
        pendingScanFeedback = scanners.any { WorldRecipe.SCAN.matches(inputCounts(it.id), null) != (it.id in matchedScanners) }

        val errors = mutableMapOf<Long, String>()
        for ((id, module) in modules.toMap()) {
            val counts = scannerInputs[id] ?: inputCounts(id)
            val input = byModule[id]?.firstOrNull()?.let { bindings[it.id] }
            val mode = input?.let { interfaceModes[modules[it.backend]?.name] }
            val recipes = module.kind.recipes
            val recipe = when (module.kind) {
                ModuleKind.ANDROID -> WorldRecipe.SYSTEM.takeIf { androidSourceAvailable }
                ModuleKind.SCANNER -> WorldRecipe.SCAN.takeIf { id in matchedScanners }
                else -> recipes.firstOrNull { it.matches(counts, mode) }
            }
            if (recipe == null) actionErrors.remove(id)
            val error = managerErrors[id] ?: captureErrors[id] ?: actionErrors[id]
            val status = when {
                error != null -> ModuleStatus.ERROR
                recipe != null -> ModuleStatus.WORKING
                recipes.any { it.acceptsIngredients(counts, mode) } -> ModuleStatus.IDLE
                else -> ModuleStatus.BLOCKED
            }
            val reason = when {
                error != null -> error
                module.kind == ModuleKind.INTERFACE -> interfaceModes[module.name]?.let {
                    when (it) { 2 -> "managed模式"; 6 -> "monitor模式"; else -> "系统接口类型$it" }
                }
                module.kind == ModuleKind.CARD_MANAGER && recipe != null && id !in usableManagers -> "网卡管理会话启动中"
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
            errors, emptyList(),
        )
    }
}
