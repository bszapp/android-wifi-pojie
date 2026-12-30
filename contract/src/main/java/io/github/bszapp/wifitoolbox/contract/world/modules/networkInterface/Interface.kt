package io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.standardNetworkModuleMap

object NetworkInterfaceModule : WorldModuleContract {
    override val kind = NetworkInterfaceKind
    override val recipes = listOf(NetworkInterfaceRadioRecipe)
    override val ports = listOf(NetworkInterfaceOutputPort)
    override val map = standardNetworkModuleMap("item_port_furnance_1", ports)
    override val actions = setOf(
        CreateInterfaceAction,
        DeleteInterfaceAction,
        InterfaceModeAction,
        InterfacePowerAction,
    )
}

val NetworkInterfaceOutputPort = WorldModulePort("interface", WorldModulePortDirection.OUTPUT)

val NetworkInterfaceKind = ModuleKind("networkInterface", "网卡接口", external = true)
val NetworkInterfaceRadioRecipe = WorldRecipe(
    "networkInterface.radio", NetworkInterfaceKind, outputs = listOf(FlowType.INTERFACE),
)
val CreateInterfaceAction = WorldAction("networkInterface.create")
val DeleteInterfaceAction = WorldAction("networkInterface.delete")
val InterfaceModeAction = WorldAction("networkInterface.mode")
val InterfacePowerAction = WorldAction("networkInterface.power")
