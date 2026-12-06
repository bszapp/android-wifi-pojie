package io.github.bszapp.wifitoolbox.contract.world.modules.cardManager

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract

object CardManagerModule : WorldModuleContract {
    override val kind = CardManagerKind
    override val recipes = listOf(CardManagerManagedRecipe, CardManagerMonitorRecipe)
    override val inputCount = 1
    override val outputCount = Int.MAX_VALUE
    override val actions = emptySet<WorldAction>()
}

val CardManagerKind = ModuleKind("cardManager", "网卡管理器")
val CardManagerManagedRecipe = WorldRecipe(
    "cardManager.managed", CardManagerKind, FlowType.INTERFACE,
    output = FlowType.MANAGED, interfaceMode = 2,
)
val CardManagerMonitorRecipe = WorldRecipe(
    "cardManager.monitor", CardManagerKind, FlowType.INTERFACE,
    output = FlowType.MONITOR, interfaceMode = 6,
)
