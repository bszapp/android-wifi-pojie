package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.WorldPhysicalEndpoint.Port
import io.github.bszapp.wifitoolbox.contract.world.WorldPhysicalEndpoint.Belt
import io.github.bszapp.wifitoolbox.contract.world.modules.*

/** 物理线路与绘图用中心点。不能把分汇流器的第一个插口当作所有分支的必经点。 */
internal class WorldFlowPaths(topology: WorldTopology) {
    private val graph = mutableMapOf<WorldPhysicalEndpoint, MutableSet<WorldPhysicalEndpoint>>()
    private val centers = mutableMapOf<WorldPort, Port>()
    private val gates = mutableMapOf<Port, Pair<Port, Long>>()
    private val positions = mutableMapOf<WorldPhysicalEndpoint, Pair<String, Int>>()
    private val results = mutableMapOf<String, MutableList<WorldPathLoad>>()

    init {
        fun link(a: WorldPhysicalEndpoint, b: WorldPhysicalEndpoint) {
            graph.getOrPut(a) { linkedSetOf() }.add(b)
            graph.getOrPut(b) { linkedSetOf() }.add(a)
        }
        fun center(port: WorldPort) = centers.getOrPut(port) { Port(port.copy(index = -1 - port.index)) }
        val linePorts = mutableSetOf<WorldPort>()
        for (socket in topology.sockets) if (socket.direction == WorldModulePortDirection.LINE) {
            linePorts += socket.mapPort
            link(Port(socket.mapPort), center(socket.logical))
        }
        for ((_, a, b) in topology.physicalConnections.values) {
            if (a is Port && b is Port && a.port.moduleId == b.port.moduleId &&
                a.port in linePorts && b.port in linePorts) continue
            link(a, b)
        }
        for ((id, module) in topology.modules) {
            val contract = worldModuleContract(module.kind)
            for (group in contract.map.internalPortGroups) {
                val hub = center(topology.port(id, group.first()))
                for (name in group.drop(1)) link(hub, center(topology.port(id, name)))
            }
            if (contract == FilterModule || contract == ControlValveModule) {
                val a = center(topology.port(id, "a"))
                val b = center(topology.port(id, "b"))
                gates[a] = b to id
                gates[b] = a to id
            }
        }
        for (p in topology.potentials) {
            var index = 0
            for (port in p.ports) positions[Port(port)] = p.id to index++
            for (cell in p.belts) positions[Belt(cell)] = p.id to index++
            for (cell in p.pipes) positions[Belt(cell, 1)] = p.id to index++
        }
    }

    fun loads(id: String): List<WorldPathLoad> = results[id].orEmpty()

    private class Visit(val node: WorldPhysicalEndpoint, val order: Int, val next: Iterator<WorldPhysicalEndpoint>) {
        var low = order
        var demands = 0
        var supplies = 0
    }

    // 迭代求点双连通分量。每个分量内的并行路径共享远端计数，单入口的空环不染色。
    fun trace(id: Long, owner: WorldPort, targets: Map<WorldPort, Pair<Int, Int>>, passes: (Long) -> Boolean) {
        val seen = mutableMapOf<WorldPhysicalEndpoint, Visit>()
        val stack = ArrayDeque<Visit>()
        val pending = ArrayDeque<Visit>()
        fun record(point: Visit, counts: Visit) {
            if (counts.demands == 0) return
            val (potential, index) = positions[point.node] ?: return
            results.getOrPut(potential) { mutableListOf() }.add(
                WorldPathLoad(index, id, counts.demands, counts.supplies))
        }
        fun enter(node: WorldPhysicalEndpoint) {
            val peers = graph[node].orEmpty()
            val gate = gates[node]
            val next = if (gate != null && passes(gate.second)) peers + gate.first else peers
            val v = Visit(node, seen.size, next.iterator())
            if (node is Port) targets[node.port]?.let { (d, s) -> v.demands = d; v.supplies = s }
            seen[node] = v
            stack.addLast(v)
            pending.addLast(v)
        }
        enter(Port(owner))
        while (stack.isNotEmpty()) {
            val v = stack.last()
            if (v.next.hasNext()) {
                val peer = v.next.next()
                val known = seen[peer]
                if (known == null) enter(peer)
                else if (known !== stack.getOrNull(stack.size - 2)) v.low = minOf(v.low, known.order)
                continue
            }
            stack.removeLast()
            val parent = stack.lastOrNull()
            if (parent == null) {
                record(v, v)
                break
            }
            parent.low = minOf(parent.low, v.low)
            parent.demands += v.demands
            parent.supplies += v.supplies
            if (v.low >= parent.order) {
                do {
                    val point = pending.removeLast()
                    record(point, v)
                } while (point !== v)
            }
        }
    }
}
