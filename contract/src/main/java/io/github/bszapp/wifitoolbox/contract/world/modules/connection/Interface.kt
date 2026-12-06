package io.github.bszapp.wifitoolbox.contract.world.modules.connection

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract

object ConnectionModule : WorldModuleContract {
    override val kind = ConnectionKind
    override val recipes = listOf(ConnectionDisplayRecipe, ConnectionConnectRecipe)
    override val inputCount = Int.MAX_VALUE
    override val outputCount = 0
    override val actions = setOf(
        ConnectionScanAction,
        ConnectAction,
        ConnectSavedAction,
        ConnectReplaceAction,
        TestConnectionAction,
        DisconnectAction,
        ForgetNetworkAction,
        WpsPbcAction,
        WpsPinAction,
        WpsCancelAction,
        WpsCaptureContinuousAction,
        WpsAutoSaveAction,
        WpsIncompleteProtocolAction,
        WpsIgnoreRepeatedAction,
    )
}

val ConnectionKind = ModuleKind("connection", "网络连接", panel = true)
val ConnectionDisplayRecipe = WorldRecipe("connection.display", ConnectionKind, FlowType.SCAN)
val ConnectionConnectRecipe = WorldRecipe(
    "connection.connect", ConnectionKind, FlowType.SCAN,
    extra = FlowType.MANAGED, extraMaximum = Int.MAX_VALUE,
)
val ConnectionScanAction = WorldAction("connection.scan")
val ConnectAction = WorldAction("connection.connect")
val ConnectSavedAction = WorldAction("connection.connectSaved")
val ConnectReplaceAction = WorldAction("connection.connectReplace")
val TestConnectionAction = WorldAction("connection.test")
val DisconnectAction = WorldAction("connection.disconnect")
val ForgetNetworkAction = WorldAction("connection.forget")
val WpsPbcAction = WorldAction("connection.wpsPbc")
val WpsPinAction = WorldAction("connection.wpsPin")
val WpsCancelAction = WorldAction("connection.wpsCancel")
val WpsCaptureContinuousAction = WorldAction("connection.wpsCaptureContinuous")
val WpsAutoSaveAction = WorldAction("connection.wpsAutoSave")
val WpsIncompleteProtocolAction = WorldAction("connection.wpsIncompleteProtocol")
val WpsIgnoreRepeatedAction = WorldAction("connection.wpsIgnoreRepeated")
