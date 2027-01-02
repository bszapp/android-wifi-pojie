package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import java.util.ArrayDeque

/** 由世界在同一临界区内准备编辑、创建模块并提交整个物理图。 */
internal class WorldRouter {
    data class PreparedPatch(
        val topology: WorldTopology,
        val addedModuleIds: List<Long>,
        val patch: WorldPatch,
        val mode: WorldEditMode,
    )

    private val history = WorldEditHistory()
    private var nextModuleId = 1L
    var topology = WorldTopology()
        private set
    private var published = WorldSnapshot(
        0L, emptyList(), emptyList(), emptyList(), emptyList(), WorldCorePlacement(0, 0, 0),
    )

    fun prepare(request: WorldPatch): PreparedPatch {
        if (request.mode == WorldEditMode.RESTORE) {
            check(!history.canUndo && !history.canRedo && topology.modules.isEmpty() && topology.belts.isEmpty() && topology.pipes.isEmpty() &&
                topology.corePlacement == WorldCorePlacement(0, 0, 0)) { "世界已有布局" }
        }
        val patch = history.resolve(request)
        val modules = topology.modules.toMutableMap()
        val belts = topology.belts.toMutableMap()
        val pipes = topology.pipes.toMutableMap()
        for (cell in patch.removePipes) requireNotNull(pipes.remove(cell)) { "管线坐标不存在" }
        for (piece in patch.addPipes) pipes[piece.cell] = piece
        val coreSources = topology.coreSources.toMutableMap()
        val addedModuleIds = patch.addModules.map { nextModuleId++ }

        fun add(id: Long, node: WorldModuleAddition) {
            val contract = worldModuleContract(node.kind)
            val default = contract.defaultConfiguration
            val configuration = node.configuration ?: default
            require(configuration?.javaClass == default?.javaClass) { "模块配置类型不符" }
            modules[id] = WorldModule(
                id, node.kind, node.name, node.x, node.y,
                if (contract.map.fixedRotation) 0 else node.turns and 3,
                configuration, node.coreOwned,
            )
        }

        fun module(reference: WorldModuleReference): Long = when (reference) {
            is WorldModuleReference.Existing -> reference.moduleId.also {
                require(it in modules) { "模块已移除" }
            }
            is WorldModuleReference.Added -> addedModuleIds.getOrNull(reference.index)
                ?: throw IllegalArgumentException("新增模块下标无效")
        }

        for (id in patch.removeModules) {
            requireNotNull(modules.remove(id)) { "模块已移除" }
            coreSources.entries.removeAll { it.value == id }
        }
        for (cell in patch.removeBelts) {
            requireNotNull(belts.remove(cell)) { "传送带坐标不存在" }
        }
        for (seed in patch.removeBeltComponents) {
            require(seed in belts) { "传送带坐标不存在" }
            val pending = ArrayDeque<WorldCell>().apply { add(seed) }
            belts.remove(seed)
            while (pending.isNotEmpty()) {
                val current = pending.removeFirst()
                val originalType = topology.belts[current]?.type ?: continue
                for (neighbor in current.neighbors()) {
                    val neighborBelt = belts[neighbor] ?: continue
                    val dx = neighbor.x - current.x
                    val dy = neighbor.y - current.y
                    if (originalType.connects(dx, dy) && neighborBelt.type.connects(-dx, -dy)) {
                        belts.remove(neighbor)
                        pending.addLast(neighbor)
                    }
                }
            }
        }

        patch.addModules.forEachIndexed { index, node -> add(addedModuleIds[index], node) }
        patch.addBelts.forEach { belt -> belts[belt.cell] = belt }

        for (move in patch.moveModules) {
            val item = requireNotNull(modules[move.moduleId]) { "模块已移除" }
            val turns = if (worldModuleContract(item.kind).map.fixedRotation) 0 else move.turns and 3
            modules[item.id] = item.copy(x = move.x, y = move.y, turns = turns)
        }
        for (change in patch.configureModules) {
            val item = requireNotNull(modules[change.moduleId]) { "模块已移除" }
            require(change.configuration.javaClass == item.configuration?.javaClass) { "模块配置类型不符" }
            modules[item.id] = item.copy(configuration = change.configuration)
        }
        for (change in patch.coreSources) {
            require(change.slot in 0..5) { "协议核心出口不存在" }
            val source = change.module
            if (source == null) coreSources.remove(change.slot)
            else coreSources[change.slot] = module(source)
        }

        // 取货口的配置随蓝图复制，运行时与核心共用同一份接口或系统网络发布者。
        val outletSources = modules.values.mapNotNull { (it.configuration as? WorldConfiguration.Outlet)?.source }.toSet()
        val retained = coreSources.values.toMutableSet()
        for (source in outletSources) {
            val kind = coreSourceKind(source)
            val name = coreSourceName(source)
            val existing = modules.values.find { it.coreOwned && it.kind == kind && it.name == name }
            retained += existing?.id ?: nextModuleId++.also { id ->
                add(id, WorldModuleAddition(kind, -6, 0, name = name, coreOwned = true))
            }
        }
        modules.values.removeAll { it.coreOwned && it.id !in retained }

        val controllers = modules.values.filter { it.kind == AndroidControlModule.kind }
        require(controllers.size <= 1 && controllers.all { it.coreOwned }) { "Android网络控制只能由协议核心提供一次" }

        val accessInterfaces = mutableMapOf<String, Long>()
        for (change in patch.configureModules) {
            val access = change.configuration as? io.github.bszapp.wifitoolbox.contract.world.NetworkAccessConfig ?: continue
            val owner = modules.values.firstOrNull {
                it.id != change.moduleId &&
                    (it.configuration as? io.github.bszapp.wifitoolbox.contract.world.NetworkAccessConfig)?.interfaceName == access.interfaceName
            }
            require(owner == null) { "接口名已被其他网络接入器使用：${access.interfaceName}" }
            require(accessInterfaces.put(access.interfaceName, change.moduleId) == null) {
                "接口名重复：${access.interfaceName}"
            }
        }

        val corePlacement = patch.corePlacement?.let { it.copy(turns = it.turns and 3) }
            ?: topology.corePlacement
        val candidate = WorldTopology(
            modules = modules,
            belts = belts,
            pipes = pipes,
            coreSources = coreSources,
            corePlacement = corePlacement,
            paused = patch.paused ?: topology.paused,
            previous = topology,
        )
        return PreparedPatch(candidate, addedModuleIds, patch, request.mode)
    }

    fun commit(prepared: PreparedPatch) {
        history.commit(prepared.mode, topology, prepared.topology, prepared.topology.modules.keys.filterNot { it in topology.modules })
        topology = prepared.topology
    }

    fun snapshot(
        interfaces: List<String>,
        potentials: List<WorldPotentialView>,
        display: (WorldModule) -> WorldModule = { it },
    ): WorldSnapshot {
        val current = WorldSnapshot(
            revision = published.revision,
            modules = topology.modules.values.map(display),
            belts = topology.belts.values.toList(),
            pipes = topology.pipes.values.toList(),
            beltFlows = potentials.flatMap { p -> p.belts.map { WorldBeltFlows(it, p.flows) } },
            sockets = topology.sockets,
            valves = topology.valves.values.toList(),
            connections = potentials,
            physicalConnections = topology.physicalConnections.values.toList(),
            corePlacement = topology.corePlacement,
            coreSources = topology.coreSources.entries.sortedBy { it.key }.map { WorldCoreSource(it.key, it.value) },
            interfaces = interfaces.toList(),
            paused = topology.paused,
            canUndo = history.canUndo,
            canRedo = history.canRedo,
        )
        if (current != published) published = current.copy(revision = published.revision + 1)
        return published
    }

    private fun WorldCell.neighbors() = listOf(
        WorldCell(x, y - 1), WorldCell(x + 1, y), WorldCell(x, y + 1), WorldCell(x - 1, y),
    )
}
