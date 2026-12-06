package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule

internal object CardManagerServiceModule : WorldServiceModule {
    override val contract = CardManagerModule
}
