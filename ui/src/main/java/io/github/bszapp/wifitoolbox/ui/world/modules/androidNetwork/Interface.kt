package io.github.bszapp.wifitoolbox.ui.world.modules.androidNetwork

import androidx.compose.runtime.Composable
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi

object AndroidNetworkModuleUi : WorldModuleUi {
    @Composable
    override fun RouteActions(module: WorldModule, busy: Boolean,
        submit: (WorldAction, String, String) -> Unit, remove: () -> Unit) {
        AndroidNetworkRouteActions(busy, remove)
    }
}
