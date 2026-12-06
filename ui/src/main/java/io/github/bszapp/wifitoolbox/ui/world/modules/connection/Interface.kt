package io.github.bszapp.wifitoolbox.ui.world.modules.connection

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi

object ConnectionModuleUi : WorldModuleUi {
    @Composable
    override fun Content(controller: IWorldController, world: WorldSnapshot, module: WorldModule,
        navigation: @Composable () -> Unit, bottom: Dp, active: Boolean, qr: WifiQrNetwork?,
        consumeQr: () -> Unit, onScanQr: () -> Unit) {
        WorldFunctionPanel(controller, world, module, navigation, bottom, active, qr, consumeQr, onScanQr)
    }
}
