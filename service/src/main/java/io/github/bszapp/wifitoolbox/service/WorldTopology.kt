package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldCell
import io.github.bszapp.wifitoolbox.contract.world.WorldCorePlacement
import io.github.bszapp.wifitoolbox.contract.world.WorldPhysicalConnection
import io.github.bszapp.wifitoolbox.contract.world.WorldPhysicalEndpoint
import io.github.bszapp.wifitoolbox.contract.world.WorldBelt
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.WorldPortSide
import io.github.bszapp.wifitoolbox.contract.world.modules.leftPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.FilterModule
import io.github.bszapp.wifitoolbox.contract.world.modules.OneWayValveModule
import io.github.bszapp.wifitoolbox.contract.world.modules.outputPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.physicalPortIndex
import io.github.bszapp.wifitoolbox.contract.world.modules.physicalPortIndices
import io.github.bszapp.wifitoolbox.contract.world.modules.physicalPortMultiplier
import io.github.bszapp.wifitoolbox.contract.world.modules.rightPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.isLogisticsJunction
import io.github.bszapp.wifitoolbox.contract.world.modules.worldInternalPortGroups
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import kotlin.math.max

internal data class WorldSocketGeometry(
    val port: WorldPort,
    val cell: WorldCell,
    val outward: WorldCell,
)

private fun WorldCell.rotated(turns: Int) = when (turns and 3) {
    1 -> WorldCell(-y, x)
    2 -> WorldCell(-x, -y)
    3 -> WorldCell(y, -x)
    else -> this
}

internal operator fun WorldCell.plus(other: WorldCell) = WorldCell(x + other.x, y + other.y)

internal fun worldModuleSockets(module: WorldModule): List<WorldSocketGeometry> {
    val contract = worldModuleContract(module.kind)
    val multiplier = contract.physicalPortMultiplier()
    val inputs = contract.leftPorts.size * multiplier
    val outputs = contract.rightPorts.size * multiplier
    val junction = contract.isLogisticsJunction()
    val compact = contract == FilterModule || contract == OneWayValveModule
    val turns = if (junction) 0 else module.turns
    val halfWidth = if (junction || compact) 0 else max(1, max(inputs, outputs) / 2)
    val center = WorldCell(module.x, module.y)
    fun socket(side: WorldPortSide, index: Int, local: WorldCell, normal: WorldCell) = WorldSocketGeometry(
        WorldPort(module.id, side, index),
        center + local.rotated(turns),
        normal.rotated(turns),
    )
    if (junction) return listOf(
        socket(WorldPortSide.LEFT, 0, WorldCell(0, 0), WorldCell(-1, 0)),
        socket(WorldPortSide.LEFT, 1, WorldCell(0, 0), WorldCell(0, -1)),
        socket(WorldPortSide.RIGHT, 0, WorldCell(0, 0), WorldCell(1, 0)),
        socket(WorldPortSide.RIGHT, 1, WorldCell(0, 0), WorldCell(0, 1)),
    )
    if (compact) return listOf(
        socket(WorldPortSide.LEFT, 0, WorldCell(0, 0), WorldCell(0, -1)),
        socket(WorldPortSide.RIGHT, 0, WorldCell(0, 0), WorldCell(0, 1)),
    )
    fun column(index: Int, count: Int) = if (count == 1) 0 else -halfWidth + index * 2 * halfWidth / (count - 1)
    return buildList {
        repeat(inputs) { index ->
            add(socket(WorldPortSide.LEFT, index, WorldCell(column(index, inputs), -1), WorldCell(0, -1)))
        }
        repeat(outputs) { index ->
            add(socket(WorldPortSide.RIGHT, index, WorldCell(column(index, outputs), 1), WorldCell(0, 1)))
        }
    }
}

internal fun worldCoreSocket(corePlacement: WorldCorePlacement, slot: Int): Pair<WorldCell, WorldCell> {
    require(slot in 0..5) { "协议核心出口不存在" }
    val side = slot / 3
    val row = slot % 3
    val sign = 2 * side - 1
    val center = WorldCell(corePlacement.x, corePlacement.y)
    val cell = WorldCell(sign * 4, 3 * (row - 1)).rotated(corePlacement.turns)
    val outward = WorldCell(sign, 0).rotated(corePlacement.turns)
    return center + cell to outward
}

/** 模块端口与逐格传送带共同组成物理无向图；每个连通分量就是一个电位。 */
internal class WorldTopology(
    val modules: Map<Long, WorldModule> = emptyMap(),
    val belts: Map<WorldCell, WorldBelt> = emptyMap(),
    val coreSources: Map<Int, Long> = emptyMap(),
    val corePlacement: WorldCorePlacement = WorldCorePlacement(0, 0, 0),
    val paused: Boolean = false,
) {
    private val ports = modules.mapValues { (id, module) ->
        val contract = worldModuleContract(module.kind)
        buildMap {
            contract.leftPorts.forEachIndexed { index, port ->
                put(port.id, WorldPort(id, port.side, contract.physicalPortIndex(index)))
            }
            contract.rightPorts.forEachIndexed { index, port ->
                put(port.id, WorldPort(id, port.side, contract.physicalPortIndex(index)))
            }
        }
    }
    private val physicalPorts = modules.mapValues { (_, module) ->
        worldModuleSockets(module).mapTo(hashSetOf(), WorldSocketGeometry::port)
    }
    val physicalConnections: Map<String, WorldPhysicalConnection> = buildPhysicalConnections()
    private val potentialByEndpoint = buildPotentials()

    fun port(moduleId: Long, portId: String): WorldPort =
        requireNotNull(ports[moduleId]?.get(portId)) { "模块端口不存在" }

    fun potential(port: WorldPort): Set<WorldPort> =
        potentialByEndpoint[WorldPhysicalEndpoint.Port(port)].orEmpty().mapNotNullTo(linkedSetOf()) {
            (it as? WorldPhysicalEndpoint.Port)?.port
        }

    fun beltPotential(cell: WorldCell): Set<WorldPort> =
        potentialByEndpoint[WorldPhysicalEndpoint.Belt(cell)].orEmpty().mapNotNullTo(linkedSetOf()) { endpoint ->
            (endpoint as? WorldPhysicalEndpoint.Port)?.port
        }

    fun hasConnectedOutput(moduleId: Long): Boolean {
        val module = modules[moduleId] ?: return false
        val contract = worldModuleContract(module.kind)
        if (contract.outputPorts.isEmpty()) return true
        val outputs = contract.outputPorts.flatMapTo(hashSetOf()) { output ->
            val sidePorts = if (output.side == WorldPortSide.LEFT) contract.leftPorts else contract.rightPorts
            val logicalIndex = sidePorts.indexOfFirst { it.id == output.id }
            contract.physicalPortIndices(logicalIndex).map { index ->
                WorldPort(moduleId, output.side, index)
            }
        }
        return physicalConnections.values.any { connection ->
            listOf(connection.first, connection.second).any { endpoint ->
                endpoint is WorldPhysicalEndpoint.Port && endpoint.port in outputs
            }
        }
    }

    private fun buildPhysicalConnections(): Map<String, WorldPhysicalConnection> {
        val sockets = modules.values.filterNot { it.coreOwned }.flatMap(::worldModuleSockets)
        val logisticsModules = modules.values.filter {
            worldModuleContract(it.kind).isLogisticsJunction()
        }.mapTo(hashSetOf(), WorldModule::id)
        val result = linkedMapOf<String, WorldPhysicalConnection>()

        fun key(endpoint: WorldPhysicalEndpoint): String = when (endpoint) {
            is WorldPhysicalEndpoint.Port -> endpoint.port.let { "M${it.moduleId}:${it.side}:${it.index}" }
            is WorldPhysicalEndpoint.Belt -> "B${endpoint.cell.x}:${endpoint.cell.y}:${endpoint.lane}"
        }
        fun connect(first: WorldPhysicalEndpoint, second: WorldPhysicalEndpoint) {
            if (first == second) return
            val ordered = listOf(first, second).sortedBy(::key)
            val id = key(ordered[0]) + "|" + key(ordered[1])
            result.putIfAbsent(id, WorldPhysicalConnection(id, ordered[0], ordered[1]))
        }

        for (index in sockets.indices) {
            val first = sockets[index]
            for (secondIndex in index + 1 until sockets.size) {
                val second = sockets[secondIndex]
                if (first.port.moduleId == second.port.moduleId) continue
                if (first.port.moduleId !in logisticsModules && second.port.moduleId !in logisticsModules) continue
                if (first.cell + first.outward == second.cell && second.cell + second.outward == first.cell) {
                    connect(WorldPhysicalEndpoint.Port(first.port), WorldPhysicalEndpoint.Port(second.port))
                }
            }
        }

        val steps = listOf(WorldCell(0, -1), WorldCell(1, 0), WorldCell(0, 1), WorldCell(-1, 0))
        for ((cell, belt) in belts) {
            for (step in steps) {
                if (!belt.type.connects(step.x, step.y)) continue
                val adjacent = cell + step
                val other = belts[adjacent] ?: continue
                if (other.type.connects(-step.x, -step.y)) {
                    connect(WorldPhysicalEndpoint.Belt(cell), WorldPhysicalEndpoint.Belt(adjacent))
                }
            }
            for (socket in sockets) {
                val outside = socket.cell + socket.outward
                if (outside == cell && belt.type.connects(-socket.outward.x, -socket.outward.y)) {
                    connect(WorldPhysicalEndpoint.Belt(cell), WorldPhysicalEndpoint.Port(socket.port))
                }
            }
            for ((slot, moduleId) in coreSources) {
                val module = modules[moduleId] ?: continue
                val (coreCell, outward) = worldCoreSocket(corePlacement, slot)
                val outside = coreCell + outward
                if (outside == cell && belt.type.connects(-outward.x, -outward.y)) {
                    val output = worldModuleContract(module.kind).rightPorts
                    if (output.isNotEmpty()) connect(
                        WorldPhysicalEndpoint.Belt(cell),
                        WorldPhysicalEndpoint.Port(WorldPort(moduleId, WorldPortSide.RIGHT, 0)),
                    )
                }
            }
        }
        return result
    }

    private fun buildPotentials(): Map<WorldPhysicalEndpoint, Set<WorldPhysicalEndpoint>> {
        val adjacent = linkedMapOf<WorldPhysicalEndpoint, MutableSet<WorldPhysicalEndpoint>>()

        fun validate(endpoint: WorldPhysicalEndpoint) {
            when (endpoint) {
                is WorldPhysicalEndpoint.Port -> require(
                    endpoint.port in physicalPorts[endpoint.port.moduleId].orEmpty(),
                ) { "模块端口不存在" }
                is WorldPhysicalEndpoint.Belt -> require(
                    endpoint.lane == 0 && endpoint.cell in belts,
                ) { "传送带通路不存在" }
            }
        }

        fun link(first: WorldPhysicalEndpoint, second: WorldPhysicalEndpoint) {
            adjacent.getOrPut(first) { linkedSetOf() }.add(second)
            adjacent.getOrPut(second) { linkedSetOf() }.add(first)
        }

        for (connection in physicalConnections.values) {
            validate(connection.first)
            validate(connection.second)
            link(connection.first, connection.second)
        }

        for ((id, module) in modules) {
            val contract = worldModuleContract(module.kind)
            contract.leftPorts.indices.forEach { logicalIndex ->
                val endpoints = contract.physicalPortIndices(logicalIndex).map { index ->
                    WorldPhysicalEndpoint.Port(WorldPort(id, WorldPortSide.LEFT, index))
                }
                endpoints.drop(1).forEach { link(endpoints.first(), it) }
            }
            contract.rightPorts.indices.forEach { logicalIndex ->
                val endpoints = contract.physicalPortIndices(logicalIndex).map { index ->
                    WorldPhysicalEndpoint.Port(WorldPort(id, WorldPortSide.RIGHT, index))
                }
                endpoints.drop(1).forEach { link(endpoints.first(), it) }
            }
        }

        for ((id, module) in modules) {
            val contract = worldModuleContract(module.kind)
            for (group in worldInternalPortGroups(contract)) {
                val endpoints = group.map { WorldPhysicalEndpoint.Port(port(id, it)) }
                val first = endpoints.firstOrNull() ?: continue
                endpoints.drop(1).forEach { link(first, it) }
            }
        }

        val unvisited = adjacent.keys.toMutableSet()
        val result = mutableMapOf<WorldPhysicalEndpoint, Set<WorldPhysicalEndpoint>>()
        val pending = ArrayDeque<WorldPhysicalEndpoint>()
        for (start in adjacent.keys) {
            if (!unvisited.remove(start)) continue
            val component = linkedSetOf<WorldPhysicalEndpoint>()
            pending.add(start)
            while (pending.isNotEmpty()) {
                val endpoint = pending.removeFirst()
                component.add(endpoint)
                for (neighbor in adjacent.getValue(endpoint)) {
                    if (unvisited.remove(neighbor)) pending.add(neighbor)
                }
            }
            val immutable = component.toSet()
            component.forEach { result[it] = immutable }
        }
        return result
    }
}
