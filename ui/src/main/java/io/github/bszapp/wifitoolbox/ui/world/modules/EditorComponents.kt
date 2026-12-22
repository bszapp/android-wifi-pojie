package io.github.bszapp.wifitoolbox.ui.world.modules

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.state.ToggleableState
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.SmallTitle

internal fun standardEditorPresentation(
    module: WorldModule,
    recipeName: String?,
): WorldModuleEditorPresentation {
    val caption = if (recipeName == null) module.status.label else module.status.label + "/" + recipeName
    val color = when (module.status) {
        ModuleStatus.IDLE -> Color(0xff64748b)
        ModuleStatus.WORKING -> Color(0xff16815d)
        ModuleStatus.BLOCKED -> Color(0xffb55d00)
        ModuleStatus.ERROR -> Color(0xffc23a3a)
    }
    return WorldModuleEditorPresentation(module.kind.label, caption, color)
}

@Composable
internal fun ModuleEditorSummary(presentation: WorldModuleEditorPresentation) {
    BasicComponent(
        title = presentation.caption,
        summary = presentation.name,
    )
}

@Composable
internal fun ModuleEditorSection(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        SmallTitle(text = title)
        content()
    }
}

@Composable
internal fun ModuleEditorTypeSelection(
    types: Set<FlowType>,
    onChange: (Set<FlowType>) -> Unit,
) {
    FlowType.entries.forEach { type ->
        val checked = type in types
        BasicComponent(
            title = type.label,
            endActions = {
                Checkbox(
                    state = ToggleableState(checked),
                    onClick = { onChange(if (checked) types - type else types + type) },
                )
            },
            onClick = { onChange(if (checked) types - type else types + type) },
        )
    }
}

