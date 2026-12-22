package io.github.bszapp.wifitoolbox.contract.world.modules.connection

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.WorldFlowRequirement
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.standardNetworkModuleMap

object ConnectionModule : WorldModuleContract {
    override val kind = ConnectionKind
    override val recipes = listOf(ConnectionDisplayRecipe, ConnectionConnectRecipe)
    override val ports = listOf(ConnectionInputPort)
    override val map = standardNetworkModuleMap("item_port_mix_pool_1", ports)
    override val actions = setOf(
        ConnectionScanAction,
        ConnectAction,
        ConnectSavedAction,
        TestConnectionAction,
        DisconnectAction,
        WpsPbcAction,
        WpsPinAction,
        WpsCancelAction,
        WpsCaptureContinuousAction,
        WpsAutoSaveAction,
        WpsIncompleteProtocolAction,
        WpsIgnoreRepeatedAction,
    )
}

val ConnectionInputPort = WorldModulePort("inputs", WorldModulePortDirection.INPUT)

val ConnectionKind = ModuleKind("connection", "网络连接", panel = true)
val ConnectionDisplayRecipe = WorldRecipe(
    "connection.display", ConnectionKind,
    requirements = listOf(WorldFlowRequirement(FlowType.SCAN)),
)
val ConnectionConnectRecipe = WorldRecipe(
    "connection.connect", ConnectionKind,
    requirements = listOf(
        WorldFlowRequirement(FlowType.SCAN),
        WorldFlowRequirement(FlowType.MANAGED, maximum = Int.MAX_VALUE),
    ),
)
val ConnectionScanAction = WorldAction("connection.scan")
val ConnectAction = WorldAction("connection.connect")
val ConnectSavedAction = WorldAction("connection.connectSaved")
val TestConnectionAction = WorldAction("connection.test")
val DisconnectAction = WorldAction("connection.disconnect")
val WpsPbcAction = WorldAction("connection.wpsPbc")
val WpsPinAction = WorldAction("connection.wpsPin")
val WpsCancelAction = WorldAction("connection.wpsCancel")
val WpsCaptureContinuousAction = WorldAction("connection.wpsCaptureContinuous")
val WpsAutoSaveAction = WorldAction("connection.wpsAutoSave")
val WpsIncompleteProtocolAction = WorldAction("connection.wpsIncompleteProtocol")
val WpsIgnoreRepeatedAction = WorldAction("connection.wpsIgnoreRepeated")
