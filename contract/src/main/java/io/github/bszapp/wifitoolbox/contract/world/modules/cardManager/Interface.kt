package io.github.bszapp.wifitoolbox.contract.world.modules.cardManager

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.WorldFlowRequirement
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.standardNetworkModuleMap

object CardManagerModule : WorldModuleContract {
    override val kind = CardManagerKind
    override val recipes = listOf(CardManagerManagedRecipe, CardManagerMonitorRecipe)
    override val ports = listOf(CardManagerInputPort, CardManagerOutputPort)
    override val map = standardNetworkModuleMap("item_port_dismantler_1", ports)
    override val actions = emptySet<WorldAction>()
}

val CardManagerInputPort = WorldModulePort("interface", WorldModulePortDirection.INPUT)
val CardManagerOutputPort = WorldModulePort("network", WorldModulePortDirection.OUTPUT)

val CardManagerKind = ModuleKind("cardManager", "网卡管理器")
val CardManagerManagedRecipe = WorldRecipe(
    "cardManager.managed", CardManagerKind,
    requirements = listOf(WorldFlowRequirement(FlowType.INTERFACE)),
    outputs = listOf(FlowType.MANAGED), interfaceMode = 2,
)
val CardManagerMonitorRecipe = WorldRecipe(
    "cardManager.monitor", CardManagerKind,
    requirements = listOf(WorldFlowRequirement(FlowType.INTERFACE)),
    outputs = listOf(FlowType.MONITOR), interfaceMode = 6,
)
