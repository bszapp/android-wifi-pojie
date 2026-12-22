package io.github.bszapp.wifitoolbox.ui.world.modules.networkInterface

import androidx.compose.runtime.Composable
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceRadioRecipe
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleEditorPresentation
import io.github.bszapp.wifitoolbox.ui.world.modules.standardEditorPresentation

object NetworkInterfaceModuleUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule): WorldModuleEditorPresentation =
        standardEditorPresentation(module, if (module.recipe == NetworkInterfaceRadioRecipe) "无线网卡" else null)

    @Composable
    override fun RouteActions(module: WorldModule, busy: Boolean,
        submit: (WorldAction, String, String) -> Unit, remove: () -> Unit) {
        NetworkInterfaceRouteActions(module, busy, submit)
    }
}
