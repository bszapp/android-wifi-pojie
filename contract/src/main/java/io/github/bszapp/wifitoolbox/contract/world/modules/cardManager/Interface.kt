package io.github.bszapp.wifitoolbox.contract.world.modules.cardManager

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.NetworkSegment
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.WorldFlowRequirement
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.standardNetworkModuleMap
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleMapSocket
import io.github.bszapp.wifitoolbox.contract.world.WorldBeltEdge

object CardManagerModule : WorldModuleContract {
    override val kind = CardManagerKind
    override val defaultConfiguration = NetworkSegment("192.168.100.0/24", "fd00:100::/64")
    override val recipes = listOf(CardManagerManagedRecipe, CardManagerMonitorRecipe)
    override val ports = listOf(CardManagerInputPort, CardManagerOutputPort,
        WorldModulePort("lan", WorldModulePortDirection.OUTPUT, pipe = true))
    override val map = standardNetworkModuleMap("item_port_dismantler_1", ports.take(2)).let {
        it.copy(ports = it.ports + ("lan" to listOf(WorldModuleMapSocket(1, 0, WorldBeltEdge.EAST, label = "IP"))))
    }
    override val actions = emptySet<WorldAction>()
}

val CardManagerInputPort = WorldModulePort("interface", WorldModulePortDirection.INPUT)
val CardManagerOutputPort = WorldModulePort("network", WorldModulePortDirection.OUTPUT)

val CardManagerKind = ModuleKind("cardManager", "网卡管理器")
val CardManagerManagedRecipe = WorldRecipe(
    "cardManager.managed", CardManagerKind,
    requirements = listOf(WorldFlowRequirement(FlowType.INTERFACE)),
    outputs = listOf(FlowType.MANAGED, FlowType.NETWORK), outputPorts = listOf("network", "lan"), interfaceMode = 2,
)
val CardManagerMonitorRecipe = WorldRecipe(
    "cardManager.monitor", CardManagerKind,
    requirements = listOf(WorldFlowRequirement(FlowType.INTERFACE)),
    outputs = listOf(FlowType.MONITOR), outputPorts = listOf("network"), interfaceMode = 6,
)
