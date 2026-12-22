package io.github.bszapp.wifitoolbox.ui.world.modules.filter

import androidx.compose.runtime.Composable
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.ui.world.modules.ModuleEditorSection
import io.github.bszapp.wifitoolbox.ui.world.modules.ModuleEditorTypeSelection
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi

object FilterModuleUi : WorldModuleUi {
    @Composable
    override fun EditorProperties(module: WorldModule, update: (WorldConfiguration) -> Unit) {
        val value = module.configuration as? WorldConfiguration.Filter ?: return
        ModuleEditorSection("允许通过的类型") {
            ModuleEditorTypeSelection(value.types) { update(value.copy(types = it)) }
        }
    }
}
