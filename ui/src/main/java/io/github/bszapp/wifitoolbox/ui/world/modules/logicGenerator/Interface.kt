package io.github.bszapp.wifitoolbox.ui.world.modules.logicGenerator

import androidx.compose.runtime.Composable
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicMatch
import io.github.bszapp.wifitoolbox.ui.world.modules.ModuleEditorSection
import io.github.bszapp.wifitoolbox.ui.world.modules.ModuleEditorTypeSelection
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleEditorPresentation
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.standardEditorPresentation
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.RadioButton

object LogicGeneratorModuleUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule): WorldModuleEditorPresentation =
        standardEditorPresentation(module, null)

    @Composable
    override fun EditorProperties(module: WorldModule, update: (WorldConfiguration) -> Unit) {
        val value = module.configuration as? LogicGeneratorConfiguration ?: return
        ModuleEditorSection("逻辑发生器") {
            LogicMatch.entries.forEach { mode ->
                val label = when (mode) {
                    LogicMatch.ANY -> "任意"
                    LogicMatch.ALL -> "全部"
                    LogicMatch.EXACT -> "严格"
                }
                BasicComponent(
                    title = label,
                    endActions = {
                        RadioButton(
                            selected = mode == value.match,
                            onClick = { update(value.copy(match = mode)) },
                        )
                    },
                    onClick = { update(value.copy(match = mode)) },
                )
            }
            val description = when (value.match) {
                LogicMatch.ANY -> "输入含任意一种选中类型时输出逻辑流"
                LogicMatch.ALL -> "输入含全部选中类型时输出逻辑流"
                LogicMatch.EXACT -> "输入类型与选中类型完全相同时输出逻辑流"
            }
            BasicComponent(summary = description)
            ModuleEditorTypeSelection(value.types) { update(value.copy(types = it)) }
        }
    }
}
