package io.github.bszapp.wifitoolbox.ui.world.modules.networkInterface

import androidx.compose.runtime.Composable
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi

object NetworkInterfaceModuleUi : WorldModuleUi {
    @Composable
    override fun RouteActions(module: WorldModule, busy: Boolean,
        submit: (WorldAction, String, String) -> Unit, remove: () -> Unit) {
        NetworkInterfaceRouteActions(module, busy, submit)
    }
}
