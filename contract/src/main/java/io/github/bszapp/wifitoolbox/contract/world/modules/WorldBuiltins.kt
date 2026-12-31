package io.github.bszapp.wifitoolbox.contract.world.modules

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.WorldPortSide.LEFT
import io.github.bszapp.wifitoolbox.contract.world.WorldPortSide.RIGHT
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection.*

sealed class BuiltinContract(id: String, label: String) : WorldModuleContract {
    final override val kind = ModuleKind(id, label)
    final override val recipes = emptyList<WorldRecipe>()
    final override val actions = emptySet<WorldAction>()
}

private val junctionPorts = listOf(
    WorldModulePort("west", LINE, LEFT), WorldModulePort("north", LINE, LEFT),
    WorldModulePort("east", LINE, RIGHT), WorldModulePort("south", LINE, RIGHT),
)

object JunctionModule : BuiltinContract("junction", "分汇流器") {
    override val ports = junctionPorts
    override val map = WorldModuleMap(
        sprite = "item_log_splitter",
        ports = mapOf(
            "west" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.WEST, flexible = true)),
            "north" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.NORTH, flexible = true)),
            "east" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.EAST, flexible = true)),
            "south" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.SOUTH, flexible = true)),
        ),
        internalPortGroups = listOf(junctionPorts.map(WorldModulePort::id)),
        fixedRotation = true,
    )
}

object PipeJunctionModule : BuiltinContract("pipeJunction", "管道分汇流器") {
    override val ports = junctionPorts.map { it.copy(pipe = true) }
    override val map = JunctionModule.map.copy(sprite = "pipeJunction")
}

object LogisticsBridgeModule : BuiltinContract("logisticsBridge", "物流桥") {
    override val ports = junctionPorts
    override val map = JunctionModule.map.copy(
        sprite = "item_log_connector",
        internalPortGroups = listOf(listOf("west", "east"), listOf("north", "south")),
    )
}

object PipeBridgeModule : BuiltinContract("pipeBridge", "管道桥") {
    override val ports = PipeJunctionModule.ports
    override val map = LogisticsBridgeModule.map.copy(sprite = "pipeBridge")
}

val ModuleKind.isPipeNode get() = this == PipeJunctionModule.kind || this == PipeBridgeModule.kind

object FilterModule : BuiltinContract("filter", "过滤器") {
    override val ports = listOf(WorldModulePort("a", LINE, LEFT), WorldModulePort("b", LINE, RIGHT))
    override val map = WorldModuleMap(
        sprite = "item_log_admission",
        ports = mapOf(
            "a" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.NORTH)),
            "b" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.SOUTH)),
        ),
    )
    override val defaultConfiguration = WorldConfiguration.Filter()
}

object OneWayValveModule : BuiltinContract("oneWayValve", "单向阀") {
    override val ports = listOf(WorldModulePort("in", INPUT), WorldModulePort("out", OUTPUT))
    override val map = WorldModuleMap(
        sprite = "item_log_admission",
        inlineValve = true,
        ports = mapOf(
            "in" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.NORTH)),
            "out" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.SOUTH)),
        ),
    )
    override val defaultConfiguration = WorldConfiguration.Valve()
}

object ControlValveModule : BuiltinContract("controlValve", "逻辑控制阀") {
    override val ports = listOf(
        WorldModulePort("a", LINE, LEFT), WorldModulePort("logic", INPUT), WorldModulePort("b", LINE, RIGHT),
    )
    override val map = WorldModuleMap(
        sprite = "item_port_cmpt_mc_1",
        ports = mapOf(
            "a" to (-1..1).map { y -> WorldModuleMapSocket(-1, y, WorldBeltEdge.WEST) },
            "logic" to listOf(WorldModuleMapSocket(0, -1, WorldBeltEdge.NORTH)),
            "b" to (-1..1).map { y -> WorldModuleMapSocket(1, y, WorldBeltEdge.EAST) },
        ),
    )
}

object WarehouseSource : BuiltinContract("warehouseSource", "存取线源桩") {
    override val ports = emptyList<WorldModulePort>()
    override val map = WorldModuleMap(kind.id, emptyMap(), width = 4, height = 4)
}

object WarehouseSegment : BuiltinContract("warehouseSegment", "存取线基段") {
    override val ports = emptyList<WorldModulePort>()
    override val map = WorldModuleMap(kind.id, emptyMap(), width = 8, height = 4)
}

object WarehouseOutlet : BuiltinContract("warehouseOutlet", "仓库取货口") {
    override val ports = listOf(WorldModulePort("out", OUTPUT))
    override val map = WorldModuleMap(kind.id, mapOf(
        "out" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.SOUTH))
    ), width = 3, height = 1)
    override val defaultConfiguration = WorldConfiguration.Outlet()
}

val warehouseKinds = listOf(WarehouseSource.kind, WarehouseSegment.kind, WarehouseOutlet.kind)
