package io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.WorldFlowRequirement
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.standardNetworkModuleMap

object AndroidNetworkModule : WorldModuleContract {
    override val kind = AndroidNetworkKind
    override val recipes = listOf(AndroidNetworkSystemRecipe)
    override val ports = listOf(AndroidNetworkOutputPort)
    override val map = standardNetworkModuleMap("item_port_storager_1", ports)
    override val actions = emptySet<WorldAction>()
}

val AndroidNetworkOutputPort = WorldModulePort("managed", WorldModulePortDirection.OUTPUT)

val AndroidNetworkKind = ModuleKind("androidNetwork", "Android网络管理", external = true)
val AndroidNetworkSystemRecipe = WorldRecipe(
    "androidNetwork.system", AndroidNetworkKind, outputs = listOf(FlowType.MANAGED),
)
