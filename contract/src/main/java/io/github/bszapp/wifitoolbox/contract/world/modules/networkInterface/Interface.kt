package io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract

object NetworkInterfaceModule : WorldModuleContract {
    override val kind = NetworkInterfaceKind
    override val recipes = listOf(NetworkInterfaceRadioRecipe)
    override val inputCount = 0
    override val outputCount = Int.MAX_VALUE
    override val actions = setOf(
        CreateInterfaceAction,
        DeleteInterfaceAction,
        InterfaceModeAction,
    )
}

val NetworkInterfaceKind = ModuleKind("networkInterface", "网卡接口", external = true)
val NetworkInterfaceRadioRecipe = WorldRecipe(
    "networkInterface.radio", NetworkInterfaceKind, output = FlowType.INTERFACE,
)
val CreateInterfaceAction = WorldAction("networkInterface.create")
val DeleteInterfaceAction = WorldAction("networkInterface.delete")
val InterfaceModeAction = WorldAction("networkInterface.mode")
