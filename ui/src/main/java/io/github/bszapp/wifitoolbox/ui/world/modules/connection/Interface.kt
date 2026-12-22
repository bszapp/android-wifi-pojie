package io.github.bszapp.wifitoolbox.ui.world.modules.connection

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionConnectRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionDisplayRecipe
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleEditorPresentation
import io.github.bszapp.wifitoolbox.ui.world.modules.standardEditorPresentation

object ConnectionModuleUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule): WorldModuleEditorPresentation =
        standardEditorPresentation(module, when (module.recipe) {
            ConnectionDisplayRecipe -> "显示网络"
            ConnectionConnectRecipe -> "连接网络"
            else -> null
        })

    @Composable
    override fun Content(controller: IWorldController, world: WorldSnapshot, module: WorldModule,
        navigation: @Composable () -> Unit, bottom: Dp, active: Boolean, qr: WifiQrNetwork?,
        consumeQr: () -> Unit, onScanQr: () -> Unit) {
        WorldFunctionPanel(controller, world, module, navigation, bottom, active, qr, consumeQr, onScanQr)
    }
}
