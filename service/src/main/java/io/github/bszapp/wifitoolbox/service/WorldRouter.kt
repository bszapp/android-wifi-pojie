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

internal data class MonitorSource(val converter: Long, val interfaceName: String)
internal data class MonitorInput(val wire: Long, val index: Int, val source: MonitorSource) {
    val label get() = "输入" + (index + 1)
}
internal enum class ManagedProvider { ANDROID, CARD_MANAGER }
internal enum class ManagedCapability { WPS, LOCAL_MAC }
internal data class ManagedRoute(
    val provider: ManagedProvider,
    val endpoint: Long,
    val sourceName: String? = null,
    val capabilities: Set<ManagedCapability> = emptySet(),
) {
    val isSystem get() = provider == ManagedProvider.ANDROID
}

internal class WorldRouter {
    private data class Edge(val id: Long, val from: WorldPort, val to: WorldPort)
    private data class Binding(
        val source: WorldPort,
        val type: FlowType,
        val backend: Long,
        val managedRoutes: List<ManagedRoute> = emptyList(),
        val sourceName: String? = null,
    )
    private data class Lock(val wireId: Long, val branches: Map<Long, Long>)

    val id: String = UUID.randomUUID().toString()
    private var nextId = 1L
    private var revision = 0L
    private var closed = false
    private val modules = linkedMapOf<Long, WorldModule>()
    private val edges = linkedMapOf<Long, Edge>()
    private val locks = linkedMapOf<Long, Lock>()
    private val interfaces = mutableMapOf<String, Long>()
    private var interfaceModes = emptyMap<String, Int>()
    private val androidMappings = linkedMapOf<String, Long>()
    private val usableManagers = mutableMapOf<Long, String>()
    private val managerErrors = mutableMapOf<Long, String>()
    private var captureErrors = emptyMap<Long, String>()
    private val actionErrors = mutableMapOf<Long, String>()
    private val bindings = mutableMapOf<Long, Binding>()

    private val androidId = addModule(ModuleKind.ANDROID, x = 0, y = 0)
    private val managedId = addModule(ModuleKind.MANAGED, x = 270, y = 0)
    private val scanId = addModule(ModuleKind.SCANNER, x = 540, y = 0)
    private var scannerOutputs = emptySet<Long>()
    private var pendingScanFeedback = false
    private var currentSnapshot: WorldSnapshot

    init {
        addEdge(WorldPort(androidId, 0), WorldPort(managedId, 0))
        addEdge(WorldPort(managedId, 0), WorldPort(scanId, 0))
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
        if (modes == interfaceModes && androidMappings.keys == mapped &&
            observed.all { (name, iface) -> modules[interfaces[name]]?.radio == iface.phy }) return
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
        changed()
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
    fun managerInputs(): Map<Long, String> {
        ensureOpen()
        return modules.values.filter { it.kind == ModuleKind.CARD_MANAGER }.mapNotNull { module ->
            val edge = edges.values.firstOrNull { it.to.moduleId == module.id } ?: return@mapNotNull null
            val binding = bindings[edge.id]?.takeIf { it.type == FlowType.INTERFACE } ?: return@mapNotNull null
            val name = modules.getValue(binding.backend).name
            if (interfaceModes[name] == 2) module.id to name else null
        }.toMap()
    }

    @Synchronized
    fun managerState(ready: Map<Long, String>, errors: Map<Long, String>) {
        ensureOpen()
        if (usableManagers == ready && managerErrors == errors) return
        usableManagers.clear()
        usableManagers.putAll(ready)
        managerErrors.clear()
        managerErrors.putAll(errors)
        changed()
    }

    @Synchronized
    fun scanRoutes(worldId: String, moduleId: Long): List<ManagedRoute> {
        ensureWorld(worldId)
        val module = requireNotNull(modules[moduleId]) { "模块已移除" }
        if (module.recipe == null) return emptyList()
        val type = when (module.kind) {
            ModuleKind.SCANNER -> FlowType.MANAGED
            ModuleKind.CONNECTION, ModuleKind.AUDIT -> FlowType.SCAN
            else -> return emptyList()
        }
        return incoming(moduleId).asSequence().map { it.second }
            .filter { it.type == type }.flatMap { it.managedRoutes.asSequence() }.distinct().toList()
    }

    @Synchronized
    fun connectionRouteIfPresent(worldId: String, moduleId: Long): ManagedRoute? {
        ensureWorld(worldId)
        return connectionRoute(worldId, moduleId)
    }

    @Synchronized
    fun connectionRoute(worldId: String, moduleId: Long): ManagedRoute? {
        ensureWorld(worldId)
        val module = requireNotNull(modules[moduleId]) { "模块已移除" }
        if (module.recipe != WorldRecipe.CONNECT) return null
        return managedRoute(moduleId)
    }

    @Synchronized
    fun wpsRoute(worldId: String, moduleId: Long): ManagedRoute? {
        ensureWorld(worldId)
        val module = requireNotNull(modules[moduleId]) { "模块已移除" }
        if (module.kind != ModuleKind.CONNECTION || module.recipe != WorldRecipe.CONNECT) return null
        return managedRoute(moduleId)
    }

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
            "incoming=$incoming,managedRoute=${managedRoute(moduleId)}"
    }

    @Synchronized
    fun auditRoute(worldId: String, moduleId: Long): ManagedRoute? {
        ensureWorld(worldId)
        val module = requireNotNull(modules[moduleId]) { "模块已移除" }
        if (module.kind != ModuleKind.AUDIT || module.recipe != WorldRecipe.AUDIT) return null
        return managedRoute(moduleId)
    }

    private fun managedRoute(moduleId: Long): ManagedRoute? {
        return incoming(moduleId).firstOrNull { it.second.type == FlowType.MANAGED }
            ?.second?.managedRoutes?.singleOrNull()
    }

    @Synchronized
    fun captureInputs(worldId: String, moduleId: Long): List<MonitorInput> {
        ensureWorld(worldId)
        require(modules[moduleId]?.kind == ModuleKind.CAPTURE) { "监听模块已移除" }
        if (modules[moduleId]?.recipe != WorldRecipe.CAPTURE) return emptyList()
        return incoming(moduleId).mapNotNull { (edge, binding) ->
            if (binding.type != FlowType.MONITOR) return@mapNotNull null
            val source = MonitorSource(binding.source.moduleId, binding.sourceName ?: return@mapNotNull null)
            MonitorInput(edge.id, edge.to.index, source)
        }.sortedBy { it.index }
    }

    @Synchronized
    fun validMonitorSource(source: MonitorSource): Boolean {
        return edges.values.any { edge ->
            edge.from.moduleId == source.converter && bindings[edge.id]?.let { binding ->
                binding.type == FlowType.MONITOR && binding.sourceName == source.interfaceName
            } == true
        }
    }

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
    fun setLock(worldId: String, moduleId: Long, acquire: Boolean, input: Int? = null) {
        ensureWorld(worldId)
        val kind = requireNotNull(modules[moduleId]) { "模块已移除" }.kind
        require(kind == ModuleKind.CONNECTION || kind == ModuleKind.AUDIT || kind == ModuleKind.CAPTURE) { "该模块不提供这个操作" }
        if (!acquire) {
            if (locks.values.removeAll { lock ->
                edges[lock.wireId]?.to?.let { it.moduleId == moduleId && (input == null || it.index == input) } == true
            }) changed()
            return
        }
        if (modules[moduleId]?.recipe == null) return
        val wires = incoming(moduleId).filter { (edge, binding) ->
            (input == null || edge.to.index == input) && when (kind) {
                ModuleKind.CONNECTION, ModuleKind.AUDIT -> binding.type == FlowType.MANAGED
                else -> binding.type == FlowType.MONITOR
            }
        }.map { it.first.id }
        if (input != null) check(wires.isNotEmpty()) { "请求锁的输入线路为空" }
        for (id in wires) {
            if (id in locks || id !in bindings) continue
            val path = lockPath(edges.getValue(id))
            if (path.isNotEmpty()) {
                locks[id] = Lock(id, path)
                changed()
            }
        }
    }

    @Synchronized
    fun close() {
        closed = true
        bindings.clear()
        locks.clear()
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

    private fun lockPath(wire: Edge): Map<Long, Long> {
        val branches = mutableMapOf<Long, Long>()
        val inputs = edges.values.associateBy { it.to }
        var edge = wire
        while (modules[edge.from.moduleId]?.kind == ModuleKind.SPLITTER) {
            if (branches.put(edge.from.moduleId, edge.id) != null) return emptyMap()
            edge = inputs[WorldPort(edge.from.moduleId, 0)] ?: return emptyMap()
        }
        return branches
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
        locks.values.removeAll { lock ->
            val edge = edges[lock.wireId]
            edge == null || lockPath(edge) != lock.branches
        }
        val branches = locks.values.flatMap { it.branches.entries }.associate { it.key to it.value }
        val outgoing = edges.values.groupBy { it.from.moduleId }
        val queue = ArrayDeque<Pair<Edge, Binding>>()

        fun publish(
            moduleId: Long,
            type: FlowType,
            backend: Long = moduleId,
            managedRoutes: List<ManagedRoute> = emptyList(),
            sourceName: String? = null,
        ) {
            val binding = Binding(WorldPort(moduleId, 0), type, backend, managedRoutes, sourceName)
            outgoing[moduleId].orEmpty().forEach { queue.add(it to binding) }
        }

        modules.forEach { (id, module) ->
            when (module.kind) {
                ModuleKind.ANDROID -> publish(id, FlowType.ANDROID)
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
            val mode = interfaceModes[modules[binding.backend]?.name]
            val recipe = sink.kind.recipes.firstOrNull { it.matches(mapOf(binding.type to 1), mode) } ?: continue
            if (sink.kind == ModuleKind.SPLITTER) {
                for (child in outgoing[sink.id].orEmpty()) {
                    if (branches[sink.id] == null || branches[sink.id] == child.id) queue.add(child to binding)
                }
            } else if (recipe.output != null && emitted.add(sink.id)) {
                when (sink.kind) {
                    ModuleKind.CARD_MANAGER -> {
                        val name = binding.sourceName ?: continue
                        if (usableManagers[sink.id] != name) continue
                        publish(sink.id, requireNotNull(recipe.output), sink.id,
                            listOf(ManagedRoute(
                                ManagedProvider.CARD_MANAGER,
                                sink.id,
                                name,
                                setOf(ManagedCapability.WPS, ManagedCapability.LOCAL_MAC),
                            )), name)
                    }
                    ModuleKind.MANAGED -> {
                        val routes = when (recipe) {
                            WorldRecipe.SYSTEM_MANAGED -> listOf(ManagedRoute(ManagedProvider.ANDROID, binding.backend))
                            WorldRecipe.CARD_MANAGED -> binding.managedRoutes
                            else -> emptyList()
                        }
                        if (routes.isEmpty()) continue
                        publish(sink.id, requireNotNull(recipe.output), routes.single().endpoint,
                            routes, routes.single().sourceName)
                    }
                    ModuleKind.MONITOR -> publish(sink.id, requireNotNull(recipe.output), binding.backend,
                        sourceName = binding.sourceName)
                    else -> publish(sink.id, requireNotNull(recipe.output), sink.id)
                }
            }
        }
        // 扫描流只可被功能页消费。直接送入另一个扫描控制器的输出在下一轮参与其配方。
        val scannerRoutes = modules.values.filter { it.kind == ModuleKind.SCANNER }.associate { scanner ->
            scanner.id to incoming(scanner.id).asSequence().map { it.second }
                .filter { it.type == FlowType.MANAGED }
                .flatMap { it.managedRoutes.asSequence() }.distinct().toList()
        }
        fun deliverScans(sources: Set<Long>) {
            for (source in sources) for (edge in outgoing[source].orEmpty()) {
                bindings[edge.id] = Binding(WorldPort(source, edge.from.index), FlowType.SCAN, source,
                    scannerRoutes[source].orEmpty())
            }
        }
        val scanners = modules.values.filter { it.kind == ModuleKind.SCANNER }
        val previous = scannerOutputs.intersect(scanners.mapTo(hashSetOf()) { it.id })
        deliverScans(previous)
        val scannerInputs = scanners.associate { it.id to inputCounts(it.id) }
        val matchedScanners = scannerInputs.filterValues { WorldRecipe.SCAN.matches(it, null) }.keys
        val next = matchedScanners - actionErrors.keys
        for (source in previous) outgoing[source].orEmpty().forEach { bindings.remove(it.id) }
        scannerOutputs = next
        deliverScans(next)
        pendingScanFeedback = scanners.any { WorldRecipe.SCAN.matches(inputCounts(it.id), null) != (it.id in matchedScanners) }

        if (locks.keys.removeAll { it !in bindings }) return rebuild()
        val errors = mutableMapOf<Long, String>()
        for ((id, module) in modules.toMap()) {
            val counts = scannerInputs[id] ?: inputCounts(id)
            val input = byModule[id]?.firstOrNull()?.let { bindings[it.id] }
            val mode = input?.let { interfaceModes[modules[it.backend]?.name] }
            val recipes = module.kind.recipes
            val recipe = if (module.kind == ModuleKind.SCANNER) WorldRecipe.SCAN.takeIf { id in matchedScanners }
                else recipes.firstOrNull { it.matches(counts, mode) }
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
            errors, locks.keys.mapNotNull { edges[it]?.to?.moduleId }.distinct(),
        )
    }
}
