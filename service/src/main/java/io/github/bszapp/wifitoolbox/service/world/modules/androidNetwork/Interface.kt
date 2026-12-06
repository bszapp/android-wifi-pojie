package io.github.bszapp.wifitoolbox.service.world.modules.androidNetwork

import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule

internal object AndroidNetworkServiceModule : WorldServiceModule {
    override val contract = AndroidNetworkModule
}
