package io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.WorldBeltEdge
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldFlowRequirement
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleMap
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleMapSocket
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import kotlinx.parcelize.Parcelize

@Parcelize
data class LogicRow(val c: Boolean = false, val d: Boolean = false) : android.os.Parcelable

@Parcelize
data class LogicCalculatorConfiguration(
    val rows: List<LogicRow> = List(4) { LogicRow() },
) : WorldConfiguration {
    init { require(rows.size == 4) { "真值表需要四行" } }
}

object LogicCalculatorModule : WorldModuleContract {
    override val kind = LogicCalculatorKind
    override val recipes = listOf(LogicCalculatorRecipe)
    override val ports = listOf(
        LogicCalculatorInputA,
        LogicCalculatorInputB,
        LogicCalculatorOutputC,
        LogicCalculatorOutputD,
    )
    override val map = WorldModuleMap(
        sprite = "item_port_magic_balancer_1",
        ports = mapOf(
            "a" to listOf(WorldModuleMapSocket(-1, -1, WorldBeltEdge.WEST, label = "A")),
            "b" to listOf(WorldModuleMapSocket(-1, 1, WorldBeltEdge.WEST, label = "B")),
            "c" to listOf(WorldModuleMapSocket(1, -1, WorldBeltEdge.EAST, label = "C")),
            "d" to listOf(WorldModuleMapSocket(1, 1, WorldBeltEdge.EAST, label = "D")),
        ),
    )
    override val actions = emptySet<WorldAction>()
    override val defaultConfiguration = LogicCalculatorConfiguration()
}

val LogicCalculatorKind = ModuleKind("logicCalculator", "逻辑计算器")
val LogicCalculatorInputA = WorldModulePort("a", WorldModulePortDirection.INPUT)
val LogicCalculatorInputB = WorldModulePort("b", WorldModulePortDirection.INPUT)
val LogicCalculatorOutputC = WorldModulePort("c", WorldModulePortDirection.OUTPUT)
val LogicCalculatorOutputD = WorldModulePort("d", WorldModulePortDirection.OUTPUT)
val LogicCalculatorRecipe = WorldRecipe(
    "logicCalculator.calculate", LogicCalculatorKind,
    requirements = listOf(
        WorldFlowRequirement(FlowType.LOGIC, minimum = 0, inputPort = LogicCalculatorInputA.id),
        WorldFlowRequirement(FlowType.LOGIC, minimum = 0, inputPort = LogicCalculatorInputB.id),
    ),
    outputs = listOf(FlowType.LOGIC, FlowType.LOGIC),
    outputPorts = listOf(LogicCalculatorOutputC.id, LogicCalculatorOutputD.id),
)
