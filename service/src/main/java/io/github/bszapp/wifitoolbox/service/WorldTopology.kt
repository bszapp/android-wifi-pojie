package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.WorldPhysicalEndpoint.Belt
import io.github.bszapp.wifitoolbox.contract.world.WorldPhysicalEndpoint.Port
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection.*

private fun WorldCell.rotated(turns: Int) = when (turns and 3) {
    1 -> WorldCell(-y, x)
    2 -> WorldCell(-x, -y)
    3 -> WorldCell(y, -x)
    else -> this
}

private operator fun WorldCell.plus(edge: WorldBeltEdge) = WorldCell(x + edge.dx, y + edge.dy)

/** 地图口只决定接线位置。执行器通过阀两侧的独立端点和无向边计算电位。 */
internal class WorldTopology(
    val modules: Map<Long, WorldModule> = emptyMap(),
    val belts: Map<WorldCell, WorldBelt> = emptyMap(),
    val coreSources: Map<Int, Long> = emptyMap(),
    val corePlacement: WorldCorePlacement = WorldCorePlacement(0, 0, 0),
    val paused: Boolean = false,
    previous: WorldTopology? = null,
    val pipes: Map<WorldCell, WorldBelt> = emptyMap(),
) {
    private val contracts = modules.mapValues { worldModuleContract(it.value.kind) }
    private val ports = contracts.mapValues { (id, contract) ->
        contract.ports.associate { it.id to WorldPort(id, it.side, contract.physicalPortIndex(it.id)) }
    }
    fun port(moduleId: Long, portId: String): WorldPort =
        requireNotNull(ports[moduleId]?.get(portId)) { "模块端口不存在" }

    // 自动阀用独立的负数身份。移动和旋转复用原阀，拆除和核心换源后不复用旧贡献者。
    private var nextValveId: Long = previous?.nextValveId ?: -1L
    val sockets: List<WorldSocketView>
    val valves: Map<Long, WorldValveView>
    val physicalConnections: Map<String, WorldPhysicalConnection>
    val potentials: List<WorldPotentialView>
    private val potentialByPort: Map<WorldPort, WorldPotentialView>

    init {
        val activeWarehouse = connectedWarehouse(modules.values.filter { it.kind in warehouseKinds }.map {
            WarehousePart(it.id, it.kind, contracts.getValue(it.id).map.bounds(it.x, it.y, it.turns), it.turns)
        })
        val publishers = modules.values.filter { it.coreOwned }.associateBy {
            it.coreSourceKey()
        }
        val oldSockets = previous?.sockets.orEmpty().associateBy { it.mapPort }
        val nodes = linkedMapOf<Long, WorldValveView>()
        val mapped = mutableListOf<WorldSocketView>()
        val edges = linkedMapOf<String, WorldPhysicalConnection>()
        val endpoints = linkedSetOf<WorldPhysicalEndpoint>()
        ports.values.forEach { group -> group.values.mapTo(endpoints, ::Port) }
        belts.keys.mapTo(endpoints) { Belt(it) }
        pipes.keys.mapTo(endpoints) { Belt(it, 1) }
        if (pipes.isNotEmpty() || modules.values.any { it.kind.isPipeNode || it.kind == JunctionModule.kind || it.kind == LogisticsBridgeModule.kind }) {
            validatePipeSpace(modules.values.filterNot { it.coreOwned }.map {
                WorldModuleAddition(it.kind, it.x, it.y, it.turns)
            }, belts.keys, pipes.keys, corePlacement)
        }

        fun key(endpoint: WorldPhysicalEndpoint): String = when (endpoint) {
            is Port -> endpoint.port.let { "M${it.moduleId}:${it.side}:${it.index}" }
            is Belt -> "B${endpoint.cell.x}:${endpoint.cell.y}:${endpoint.lane}"
        }
        fun connect(a: WorldPhysicalEndpoint, b: WorldPhysicalEndpoint) {
            if (a == b) return
            val x = key(a)
            val y = key(b)
            if (x < y) edges["$x|$y"] = WorldPhysicalConnection("$x|$y", a, b)
            else edges["$y|$x"] = WorldPhysicalConnection("$y|$x", b, a)
        }
        fun register(socket: WorldSocketView, inline: Boolean = false) {
            val logical = socket.logical
            endpoints.add(Port(logical))
            if (inline || socket.direction == LINE) {
                endpoints.add(Port(socket.mapPort))
                connect(Port(logical), Port(socket.mapPort))
                mapped.add(socket)
                return
            }
            val old = oldSockets[socket.mapPort]
            val id = if (old != null && old.logical == logical && old.direction == socket.direction) {
                old.external.moduleId
            } else nextValveId--
            val input = WorldPort(id, WorldPortSide.LEFT, 0)
            val output = WorldPort(id, WorldPortSide.RIGHT, 0)
            nodes[id] = WorldValveView(id, input, output, socket.mapPort, null)
            endpoints.add(Port(input))
            endpoints.add(Port(output))
            val incoming = socket.direction == INPUT
            connect(Port(logical), Port(if (incoming) output else input))
            mapped.add(socket.copy(external = if (incoming) input else output))
        }
        for ((id, module) in modules) {
            val contract = contracts.getValue(id)
            for (group in contract.map.internalPortGroups) {
                for (other in group.drop(1)) connect(Port(port(id, group.first())), Port(port(id, other)))
            }
            if (module.coreOwned) continue
            val map = contract.map
            if (map.inlineValve) {
                // 手动阀的一进一出本身就是同一只阀的两端，只复制一次。
                nodes[id] = WorldValveView(id, port(id, contract.inputPorts.single().id),
                    port(id, contract.outputPorts.single().id), null, (module.configuration as WorldConfiguration.Valve).limit)
            }
            val turns = if (map.fixedRotation) 0 else module.turns
            for ((definition, index, socket) in contract.mappedSockets()) {
                val physical = WorldPort(id, definition.side, index)
                val offset = WorldCell(socket.x, socket.y).rotated(turns)
                val source = (module.configuration as? WorldConfiguration.Outlet)?.source
                    ?.takeIf { id in activeWarehouse }?.let(publishers::get)
                val logical = if (source == null) port(id, definition.id)
                    else port(source.id, contracts.getValue(source.id).outputPorts.first().id)
                register(WorldSocketView(physical, logical, physical, definition.id,
                    definition.direction, WorldCell(module.x + offset.x, module.y + offset.y),
                    socket.outward.rotated(turns), definition.pipe), map.inlineValve)
            }
        }
        for (socket in corePlacement.sockets()) {
            val source = if (socket.direction == OUTPUT) coreSources[socket.mapPort.index] else null
            val output = source?.let { contracts.getValue(it).outputPorts.firstOrNull() }
            // 未分配的核心口也有独立端点，但没有业务发布者或订阅者。
            register(if (source == null || output == null) socket else socket.copy(logical = port(source, output.id)))
        }
        sockets = mapped
        valves = nodes

        val byCell = mapped.groupBy { it.cell }
        fun single(socket: WorldSocketView) = contracts[socket.mapPort.moduleId]?.map?.singleCell == true
        for (socket in mapped) {
            val outside = socket.cell + socket.outward
            val opposite = socket.outward.opposite()
            val layer = if (socket.pipe) pipes else belts
            if (layer[outside]?.type?.connects(opposite.dx, opposite.dy) == true) {
                connect(Port(socket.external), Belt(outside, if (socket.pipe) 1 else 0))
            }
            for (other in byCell[outside].orEmpty()) {
                if (socket.pipe != other.pipe || socket.mapPort.moduleId >= other.mapPort.moduleId || other.outward != opposite) continue
                if (single(socket) || single(other)) connect(Port(socket.external), Port(other.external))
            }
        }
        for ((lane, layer) in listOf(belts, pipes).withIndex()) for ((cell, belt) in layer) {
            for (edge in listOf(WorldBeltEdge.EAST, WorldBeltEdge.SOUTH)) {
                if (!belt.type.connects(edge.dx, edge.dy)) continue
                val other = cell + edge
                if (layer[other]?.type?.connects(-edge.dx, -edge.dy) == true) connect(Belt(cell, lane), Belt(other, lane))
            }
        }
        physicalConnections = edges
        potentials = buildPotentials(endpoints)
        potentialByPort = buildMap { for (p in potentials) for (port in p.ports) put(port, p) }
    }

    fun potential(port: WorldPort): List<WorldPort> = potentialByPort[port]?.ports.orEmpty()

    private fun buildPotentials(endpoints: Set<WorldPhysicalEndpoint>): List<WorldPotentialView> {
        val adjacent = endpoints.associateWith { mutableListOf<WorldPhysicalEndpoint>() }
        for ((_, first, second) in physicalConnections.values) {
            adjacent.getValue(first).add(second)
            adjacent.getValue(second).add(first)
        }
        val visited = hashSetOf<WorldPhysicalEndpoint>()
        val pending = ArrayDeque<WorldPhysicalEndpoint>()
        return buildList {
            for (start in endpoints) {
                if (!visited.add(start)) continue
                val members = mutableListOf<WorldPort>()
                val cells = mutableListOf<WorldCell>()
                val tubes = mutableListOf<WorldCell>()
                pending.add(start)
                while (pending.isNotEmpty()) {
                    val endpoint = pending.removeFirst()
                    when (endpoint) {
                        is Port -> members.add(endpoint.port)
                        is Belt -> (if (endpoint.lane == 1) tubes else cells).add(endpoint.cell)
                    }
                    // 同一电位只遍历一次，孤立端点仍可在调试界面查看。
                    for (neighbor in adjacent.getValue(endpoint)) if (visited.add(neighbor)) pending.add(neighbor)
                }
                add(WorldPotentialView("P${size + 1}", members, cells, emptyList(), tubes))
            }
        }
    }
}
