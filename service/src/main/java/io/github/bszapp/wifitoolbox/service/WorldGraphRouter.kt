package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.WorldConnection
import io.github.bszapp.wifitoolbox.contract.world.WorldEdit
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import java.util.UUID

/** 由世界在同一临界区内准备编辑、创建模块并提交整个物理图。 */
internal class WorldRouter {
    private var nextModuleId = 1L
    var topology = WorldTopology()
        private set
    private var published = WorldSnapshot(0L, emptyList(), emptyList())

    fun prepare(edit: WorldEdit): WorldTopology {
        val modules = topology.modules.toMutableMap()
        val pipes = topology.connections.toMutableList()
        var paused = topology.paused

        fun add(node: WorldEdit.AddModule): Long {
            val default = worldModuleContract(node.kind).defaultConfiguration
            val configuration = node.configuration ?: default
            require(configuration?.javaClass == default?.javaClass) { "模块配置类型不符" }
            val id = nextModuleId++
            modules[id] = WorldModule(id, node.kind, node.name, node.x, node.y, configuration)
            return id
        }

        fun connect(ports: List<WorldPort>) {
            pipes.add(WorldConnection(UUID.randomUUID().toString(), ports, emptyList()))
        }

        when (edit) {
            is WorldEdit.AddModule -> add(edit)
            is WorldEdit.Insert -> {
                val ids = edit.modules.map(::add)
                for (pipe in edit.connections) {
                    connect(pipe.map { port ->
                        require(port.moduleId in 0L until ids.size.toLong()) { "导入端点的模块下标无效" }
                        port.copy(moduleId = ids[port.moduleId.toInt()])
                    })
                }
            }
            is WorldEdit.RemoveModule -> {
                requireNotNull(modules.remove(edit.moduleId)) { "模块已移除" }
                val iterator = pipes.listIterator()
                while (iterator.hasNext()) {
                    val pipe = iterator.next()
                    val remaining = pipe.ports.filterNot { it.moduleId == edit.moduleId }
                    if (remaining.size < 2) iterator.remove()
                    else if (remaining.size < pipe.ports.size) iterator.set(pipe.copy(ports = remaining))
                }
            }
            is WorldEdit.MoveModule -> {
                val module = requireNotNull(modules[edit.moduleId]) { "模块已移除" }
                modules[module.id] = module.copy(x = edit.x, y = edit.y)
            }
            is WorldEdit.Configure -> {
                val module = requireNotNull(modules[edit.moduleId]) { "模块已移除" }
                require(edit.configuration.javaClass == module.configuration?.javaClass) { "模块配置类型不符" }
                modules[module.id] = module.copy(configuration = edit.configuration)
            }
            is WorldEdit.Connect -> connect(edit.ports.toList())
            is WorldEdit.Disconnect -> require(pipes.removeAll { it.id == edit.connectionId }) { "管线已移除" }
            is WorldEdit.SetPaused -> paused = edit.paused
        }
        return WorldTopology(modules, pipes, paused)
    }

    fun commit(next: WorldTopology) {
        topology = next
    }

    fun snapshot(
        interfaces: List<String>,
        types: Map<String, Set<FlowType>>,
        display: (WorldModule) -> WorldModule = { it },
    ): WorldSnapshot {
        val current = WorldSnapshot(
            revision = published.revision,
            modules = topology.modules.values.map(display),
            connections = topology.connections.map { pipe ->
                pipe.copy(types = types[pipe.id].orEmpty().sorted())
            },
            interfaces = interfaces.toList(),
            paused = topology.paused,
        )
        if (current != published) published = current.copy(revision = published.revision + 1)
        return published
    }
}
