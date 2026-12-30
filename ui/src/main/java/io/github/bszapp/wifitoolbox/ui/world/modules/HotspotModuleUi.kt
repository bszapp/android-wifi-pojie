package io.github.bszapp.wifitoolbox.ui.world.modules

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton

internal object HotspotModuleUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule) = WorldModuleEditorPresentation(module.name, module.error)

    @Composable
    override fun EditorProperties(module: WorldModule, update: (WorldConfiguration) -> Unit) {
        val navigator = LocalNavigator.current
        TextButton(text = "管理路由器", modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColorsPrimary(),
            onClick = { navigator.push(RouterPage(module.id)) })
    }

    @Composable
    override fun Content(controller: IWorldController, world: WorldSnapshot, module: WorldModule,
        navigation: @Composable () -> Unit, bottom: Dp, active: Boolean, qr: WifiQrNetwork?,
        consumeQr: () -> Unit, onScanQr: () -> Unit) {
        RouterScreen(controller, RouterPage(module.id), module, navigation, bottom, active)
    }
}
