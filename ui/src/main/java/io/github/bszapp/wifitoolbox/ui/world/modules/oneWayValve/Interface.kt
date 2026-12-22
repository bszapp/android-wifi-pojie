package io.github.bszapp.wifitoolbox.ui.world.modules.oneWayValve

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.ui.world.modules.ModuleEditorSection
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleUi
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.TextField

object OneWayValveModuleUi : WorldModuleUi {
    @Composable
    override fun EditorProperties(module: WorldModule, update: (WorldConfiguration) -> Unit) {
        val value = module.configuration as? WorldConfiguration.Valve ?: return
        var input by remember(module.id, value.limit) { mutableStateOf(value.limit?.toString().orEmpty()) }
        ModuleEditorSection("单向阀需求限额") {
            TextField(
                value = input,
                onValueChange = { text ->
                    val limit = text.toIntOrNull()
                    if (text.isEmpty() || limit != null && limit >= 0) {
                        input = text
                        update(value.copy(limit = limit))
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = "每个输入数据流的需求限额",
                useLabelAsPlaceholder = true,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            BasicComponent(title = "留空表示不限额", summary = "填0表示不申请供给")
        }
    }
}
