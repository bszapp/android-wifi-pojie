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
}

object LogisticsBridgeModule : BuiltinContract("logisticsBridge", "物流桥") {
    override val ports = junctionPorts
}

fun worldInternalPortGroups(contract: WorldModuleContract): List<List<String>> = when (contract) {
    JunctionModule -> listOf(junctionPorts.map(WorldModulePort::id))
    LogisticsBridgeModule -> listOf(listOf("west", "east"), listOf("north", "south"))
    else -> emptyList()
}

fun WorldModuleContract.isLogisticsJunction(): Boolean =
    this == JunctionModule || this == LogisticsBridgeModule

object FilterModule : BuiltinContract("filter", "过滤器") {
    override val ports = listOf(WorldModulePort("a", LINE, LEFT), WorldModulePort("b", LINE, RIGHT))
    override val defaultConfiguration = WorldConfiguration.Filter()
}

object OneWayValveModule : BuiltinContract("oneWayValve", "单向阀") {
    override val ports = listOf(WorldModulePort("in", LINE, LEFT), WorldModulePort("out", LINE, RIGHT))
    override val defaultConfiguration = WorldConfiguration.Valve()
}

object ControlValveModule : BuiltinContract("controlValve", "控制阀") {
    override val ports = listOf(
        WorldModulePort("a", LINE, LEFT), WorldModulePort("logic", INPUT), WorldModulePort("b", LINE, RIGHT),
    )
}

object LogicGeneratorModule : BuiltinContract("logicGenerator", "逻辑发生器") {
    override val ports = listOf(WorldModulePort("in", INPUT), WorldModulePort("out", OUTPUT))
    override val defaultConfiguration = WorldConfiguration.Generator()
}

object LogicCalculatorModule : BuiltinContract("logicCalculator", "逻辑计算器") {
    override val ports = listOf(
        WorldModulePort("a", INPUT), WorldModulePort("b", INPUT),
        WorldModulePort("c", OUTPUT), WorldModulePort("d", OUTPUT),
    )
    override val defaultConfiguration = WorldConfiguration.Calculator()
}
