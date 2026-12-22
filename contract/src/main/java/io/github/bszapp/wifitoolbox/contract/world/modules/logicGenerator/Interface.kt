package io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.standardNetworkModuleMap
import kotlinx.parcelize.Parcelize

enum class LogicMatch { ANY, ALL, EXACT }

@Parcelize
data class LogicGeneratorConfiguration(
    val types: Set<FlowType> = emptySet(),
    val match: LogicMatch = LogicMatch.ANY,
) : WorldConfiguration

object LogicGeneratorModule : WorldModuleContract {
    override val kind = LogicGeneratorKind
    override val recipes = emptyList<WorldRecipe>()
    override val ports = listOf(LogicGeneratorInputPort, LogicGeneratorOutputPort)
    override val map = standardNetworkModuleMap("item_port_magic_spawner_1", ports)
    override val actions = emptySet<WorldAction>()
    override val defaultConfiguration = LogicGeneratorConfiguration()
}

val LogicGeneratorKind = ModuleKind("logicGenerator", "逻辑发生器")
val LogicGeneratorInputPort = WorldModulePort("in", WorldModulePortDirection.INPUT)
val LogicGeneratorOutputPort = WorldModulePort("out", WorldModulePortDirection.OUTPUT)
