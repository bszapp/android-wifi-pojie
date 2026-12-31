package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeviceHub
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.SettingsInputAntenna
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.WorldFlowRequirement
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun WorldRecipeRow(recipe: WorldRecipe, active: Boolean = false) {
    val colors = MiuixTheme.colorScheme
    val frame = RoundedCornerShape(8.dp)
    Box(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}
        .background(if (active) colors.primary.copy(alpha = .12f) else colors.surface, frame)
        .border(if (active) 2.dp else 1.dp, if (active) colors.primary else colors.dividerLine, frame)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            val mode = when (recipe.interfaceMode) {
                2 -> "managed"
                6 -> "monitor"
                else -> null
            }
            if (recipe.requirements.isEmpty()) {
                RecipeSlot(null, Modifier.weight(1f), emptyLabel = "无输入", mode = mode)
            } else {
                recipe.requirements.forEachIndexed { index, requirement ->
                    if (index > 0) {
                        Icon(Icons.Rounded.Add, "加", Modifier.padding(top = 15.dp).size(16.dp),
                            tint = colors.onSurfaceVariantSummary)
                    }
                    RecipeSlot(
                        requirement.type,
                        Modifier.weight(1f),
                        emptyLabel = "无输入",
                        quantity = requirement.quantityLabel(),
                        mode = mode.takeIf { index == 0 },
                        port = requirement.inputPort?.uppercase(),
                    )
                }
            }
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, "输出", Modifier.padding(top = 13.dp).size(20.dp),
                tint = colors.onSurfaceVariantSummary)
            if (recipe.outputs.isEmpty()) {
                RecipeSlot(null, Modifier.weight(1f), emptyLabel = "无输出")
            } else {
                recipe.outputs.forEachIndexed { index, output ->
                    if (index > 0) {
                        Icon(Icons.Rounded.Add, "加", Modifier.padding(top = 15.dp).size(16.dp),
                            tint = colors.onSurfaceVariantSummary)
                    }
                    RecipeSlot(output, Modifier.weight(1f), emptyLabel = "无输出",
                        port = recipe.outputPorts.getOrNull(index)?.uppercase(),
                        mode = if (output == FlowType.LOGIC && recipe.outputPorts.isNotEmpty()) "真值表" else null)
                }
            }
        }
    }
}

private fun WorldFlowRequirement.quantityLabel(): String = when {
    maximum == Int.MAX_VALUE -> minimum.toString() + "+"
    minimum == maximum -> minimum.toString()
    else -> minimum.toString() + "-" + maximum
}

@Composable
private fun RecipeSlot(type: FlowType?, modifier: Modifier, emptyLabel: String, quantity: String? = null, mode: String? = null, port: String? = null) {
    val colors = MiuixTheme.colorScheme
    val shape = RoundedCornerShape(8.dp)
    val icon = when (type) {
        FlowType.INTERFACE, FlowType.ANDROID_CONTROL -> Icons.Rounded.Memory
        FlowType.MANAGED -> Icons.Rounded.Wifi
        FlowType.MONITOR -> Icons.Rounded.SettingsInputAntenna
        FlowType.SCAN -> Icons.Rounded.Radar
        FlowType.LOGIC -> Icons.Rounded.DeviceHub
        FlowType.NETWORK -> Icons.Rounded.DeviceHub
        null -> Icons.Rounded.Remove
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (port != null) Text(port, style = MiuixTheme.textStyles.subtitle)
        Box(Modifier.widthIn(max = 46.dp).fillMaxWidth().aspectRatio(1f).background(colors.secondaryVariant, shape)
            .border(1.dp, colors.dividerLine, shape), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(24.dp), tint = if (type == null) colors.onSurfaceVariantSummary else colors.onSurface)
            if (type != null && quantity != null) {
                Text(text = quantity, modifier = Modifier.align(Alignment.BottomEnd)
                    .background(colors.surface, RoundedCornerShape(4.dp)).padding(horizontal = 3.dp),
                    style = MiuixTheme.textStyles.footnote2, color = colors.onSurface)
            }
        }
        Text(text = type?.label ?: emptyLabel, style = MiuixTheme.textStyles.footnote1, textAlign = TextAlign.Center)
        if (mode != null) Text(text = mode, style = MiuixTheme.textStyles.footnote2, color = colors.onSurfaceVariantSummary)
    }
}
