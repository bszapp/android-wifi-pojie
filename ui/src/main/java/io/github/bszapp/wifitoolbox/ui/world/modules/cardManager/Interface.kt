package io.github.bszapp.wifitoolbox.ui.world.modules.cardManager

import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerManagedRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerMonitorRecipe
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleEditorPresentation
import io.github.bszapp.wifitoolbox.ui.world.modules.standardEditorPresentation

object CardManagerModuleUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule): WorldModuleEditorPresentation =
        standardEditorPresentation(module, when (module.recipe) {
            CardManagerManagedRecipe -> "托管模式"
            CardManagerMonitorRecipe -> "监听模式"
            else -> null
        })
}
