package io.github.bszapp.wifitoolbox.ui.world.modules.cardManager

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.NetworkSegment
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.ui.world.Caption
import io.github.bszapp.wifitoolbox.ui.world.plannerPaint
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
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

    @Composable
    override fun EditorProperties(module: WorldModule, update: (WorldConfiguration) -> Unit) {
        val config = module.configuration as NetworkSegment
        val palette = plannerPaint()
        key(module.id, config) {
            var ipv4 by remember { mutableStateOf(config.ipv4) }
            var ipv6 by remember { mutableStateOf(config.ipv6) }
            var enabled by remember { mutableStateOf(config.enabled) }
            var error by remember { mutableStateOf<String?>(null) }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Caption("下游网络流", Modifier.weight(1f), bold = true)
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                TextField(value = ipv4, onValueChange = { ipv4 = it }, label = "下游IPv4网段",
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                TextField(value = ipv6, onValueChange = { ipv6 = it }, label = "下游IPv6网段",
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                error?.let { Caption(it, color = palette.error, lines = 3) }
                TextButton(text = "保存配置", modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                        runCatching { NetworkSegment(ipv4.trim(), ipv6.trim(), enabled) }
                            .onSuccess { error = null; update(it) }
                            .onFailure { error = it.message ?: "网段无效" }
                    })
            }
        }
    }
}
