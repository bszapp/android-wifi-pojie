package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.WorldConnection
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.modules.SplitterModule
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.leftPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.rightPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract

/** 物理关系只在编辑时计算。一个线路内各电位分别保留自己的端口集合。 */
internal class WorldTopology(
    val modules: Map<Long, WorldModule> = emptyMap(),
    val connections: List<WorldConnection> = emptyList(),
    val paused: Boolean = false,
) {
    private class Line(val potentials: Map<WorldPort, Set<WorldPort>>)

    private val ports = modules.mapValues { (id, module) ->
        val contract = worldModuleContract(module.kind)
        buildMap {
            contract.leftPorts.forEachIndexed { index, port -> put(port.id, WorldPort(id, port.side, index)) }
            contract.rightPorts.forEachIndexed { index, port -> put(port.id, WorldPort(id, port.side, index)) }
        }
    }
    private val lineByPort = divideLines()

    fun port(moduleId: Long, portId: String): WorldPort =
        requireNotNull(ports[moduleId]?.get(portId)) { "模块端口不存在" }

    fun potential(port: WorldPort): Set<WorldPort> = lineByPort[port]?.potentials?.get(port).orEmpty()

    private fun divideLines(): Map<WorldPort, Line> {
        val adjacent = linkedMapOf<WorldPort, MutableSet<WorldPort>>()
        fun link(group: List<WorldPort>) {
            val first = group.first()
            for (other in group.drop(1)) {
                adjacent.getOrPut(first) { linkedSetOf() }.add(other)
                adjacent.getOrPut(other) { linkedSetOf() }.add(first)
            }
        }

        for (pipe in connections) {
            require(pipe.ports.size >= 2) { "管线至少需要两个端点" }
            for (port in pipe.ports) {
                require(port in ports[port.moduleId]?.values.orEmpty()) { "模块端口不存在" }
            }
            link(pipe.ports)
        }
        val bridges = mutableListOf<List<WorldPort>>()
        for ((id, module) in modules) {
            val contract = worldModuleContract(module.kind)
            val dataPorts = contract.ports.filter { it.direction == WorldModulePortDirection.LINE }
                .map { port(id, it.id) }
            if (contract == SplitterModule) link(dataPorts)
            else if (dataPorts.isNotEmpty()) bridges.add(dataPorts)
        }

        // §2.1 仅直接连通的端口共享电位。同端口多线和环路自然归入同一集合。
        val potentials = mutableMapOf<WorldPort, Set<WorldPort>>()
        for (potential in components(adjacent)) {
            for (port in potential) potentials[port] = potential
        }

        // §2.2 传播模块只连通线路。悬空的传输端口没有可读取的电位。
        for (bridge in bridges) {
            if (bridge.all { it in adjacent }) link(bridge)
        }
        return buildMap {
            for (members in components(adjacent)) {
                val line = Line(members.associateWith { potentials.getValue(it) })
                for (port in members) put(port, line)
            }
        }
    }

    private fun components(adjacent: Map<WorldPort, Set<WorldPort>>): List<Set<WorldPort>> {
        val unvisited = adjacent.keys.toMutableSet()
        val groups = mutableListOf<Set<WorldPort>>()
        val pending = ArrayDeque<WorldPort>()
        for (start in adjacent.keys) {
            if (!unvisited.remove(start)) continue
            val group = linkedSetOf<WorldPort>()
            pending.add(start)
            while (pending.isNotEmpty()) {
                val port = pending.removeFirst()
                group.add(port)
                for (neighbor in adjacent.getValue(port)) {
                    if (unvisited.remove(neighbor)) pending.add(neighbor)
                }
            }
            groups.add(group)
        }
        return groups
    }
}
