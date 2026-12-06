package io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract

object AndroidNetworkModule : WorldModuleContract {
    override val kind = AndroidNetworkKind
    override val recipes = listOf(AndroidNetworkSystemRecipe)
    override val inputCount = 0
    override val outputCount = Int.MAX_VALUE
    override val actions = emptySet<WorldAction>()
}

val AndroidNetworkKind = ModuleKind("androidNetwork", "Android网络管理", external = true)
val AndroidNetworkSystemRecipe = WorldRecipe(
    "androidNetwork.system", AndroidNetworkKind, output = FlowType.MANAGED,
)
