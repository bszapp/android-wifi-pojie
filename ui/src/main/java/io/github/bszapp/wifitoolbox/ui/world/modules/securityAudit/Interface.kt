package io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditRecipe
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleEditorPresentation
import io.github.bszapp.wifitoolbox.ui.world.modules.standardEditorPresentation

object SecurityAuditModuleUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule): WorldModuleEditorPresentation =
        standardEditorPresentation(module, if (module.recipe == SecurityAuditRecipe) "安全测试" else null)

    @Composable
    override fun Content(controller: IWorldController, world: WorldSnapshot, module: WorldModule,
        navigation: @Composable () -> Unit, bottom: Dp, active: Boolean, qr: WifiQrNetwork?,
        consumeQr: () -> Unit, onScanQr: () -> Unit) {
        WorldAuditPanel(controller, world, module, navigation, bottom, active)
    }
}
