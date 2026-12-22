package io.github.bszapp.wifitoolbox.ui.world.modules.androidNetwork

import androidx.compose.runtime.Composable
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkSystemRecipe
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleEditorPresentation
import io.github.bszapp.wifitoolbox.ui.world.modules.standardEditorPresentation

object AndroidNetworkModuleUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule): WorldModuleEditorPresentation =
        standardEditorPresentation(module, if (module.recipe == AndroidNetworkSystemRecipe) "系统网络" else null)

    @Composable
    override fun RouteActions(module: WorldModule, busy: Boolean,
        submit: (WorldAction, String, String) -> Unit, remove: () -> Unit) {
        AndroidNetworkRouteActions(busy, remove)
    }
}
