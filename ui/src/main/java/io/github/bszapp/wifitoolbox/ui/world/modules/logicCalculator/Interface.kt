package io.github.bszapp.wifitoolbox.ui.world.modules.logicCalculator

import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.ui.state.ToggleableState
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorRecipe
import io.github.bszapp.wifitoolbox.ui.world.modules.ModuleEditorSection
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleEditorPresentation
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi
import io.github.bszapp.wifitoolbox.ui.world.modules.standardEditorPresentation
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Text

object LogicCalculatorModuleUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule): WorldModuleEditorPresentation =
        standardEditorPresentation(module, if (module.recipe == LogicCalculatorRecipe) "逻辑计算" else null)

    @Composable
    override fun EditorProperties(module: WorldModule, update: (WorldConfiguration) -> Unit) {
        val value = module.configuration as? LogicCalculatorConfiguration ?: return
        ModuleEditorSection("逻辑计算器真值表") {
            value.rows.forEachIndexed { index, row ->
                val a = index / 2
                val b = index % 2
                BasicComponent(
                    title = "输入A$a/输入B$b",
                    endActions = {
                        fun set(output: String, checked: Boolean) {
                            val rows = value.rows.toMutableList()
                            rows[index] = if (output == "C") row.copy(c = checked) else row.copy(d = checked)
                            update(value.copy(rows = rows))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("C")
                            Checkbox(
                                state = ToggleableState(row.c),
                                onClick = { set("C", !row.c) },
                            )
                            Text("D")
                            Checkbox(
                                state = ToggleableState(row.d),
                                onClick = { set("D", !row.d) },
                            )
                        }
                    },
                )
            }
        }
    }
}
