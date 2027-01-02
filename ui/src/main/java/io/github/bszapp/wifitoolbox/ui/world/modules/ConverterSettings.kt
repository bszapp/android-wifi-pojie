package io.github.bszapp.wifitoolbox.ui.world.modules

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.NetworkAccessConfig
import io.github.bszapp.wifitoolbox.contract.world.NetworkConverterConfig
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.validateNetworkInterfaceName
import java.net.NetworkInterface
import io.github.bszapp.wifitoolbox.ui.world.Caption
import io.github.bszapp.wifitoolbox.ui.world.plannerPaint
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField

@Composable
internal fun AccessSettings(config: NetworkAccessConfig, update: (WorldConfiguration) -> Unit) {
    val palette = plannerPaint()
    key(config) {
        var interfaceName by remember { mutableStateOf(config.interfaceName) }
        var error by remember { mutableStateOf<String?>(null) }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(value = interfaceName, onValueChange = { interfaceName = it }, label = "接口名",
                singleLine = true, modifier = Modifier.fillMaxWidth())
            error?.let { Caption(it, color = palette.error, lines = 3) }
            TextButton(text = "保存配置", modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                    runCatching {
                        val target = validateNetworkInterfaceName(interfaceName)
                        if (target != config.interfaceName) {
                            val exists = runCatching { NetworkInterface.getByName(target) != null }.getOrDefault(false)
                            check(!exists) { "接口名已存在：$target" }
                        }
                        NetworkAccessConfig(target)
                    }.onSuccess { error = null; update(it) }
                        .onFailure { error = it.message ?: "配置无效" }
                })
        }
    }
}

@Composable
internal fun ConverterSettings(config: NetworkConverterConfig, update: (WorldConfiguration) -> Unit) {
    val palette = plannerPaint()
    key(config) {
        var ipv4 by remember { mutableStateOf(config.ipv4) }
        var ipv6 by remember { mutableStateOf(config.ipv6) }
        var uid by remember { mutableStateOf(config.uid.toString()) }
        var enabled by remember { mutableStateOf(config.enabled) }
        var error by remember { mutableStateOf<String?>(null) }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Caption("下游网络流", Modifier.weight(1f), bold = true)
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
            TextField(value = uid, onValueChange = { uid = it }, label = "目标UID",
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth())
            TextField(value = ipv4, onValueChange = { ipv4 = it }, label = "下游IPv4网段",
                singleLine = true, modifier = Modifier.fillMaxWidth())
            TextField(value = ipv6, onValueChange = { ipv6 = it }, label = "下游IPv6网段",
                singleLine = true, modifier = Modifier.fillMaxWidth())
            error?.let { Caption(it, color = palette.error, lines = 3) }
            TextButton(text = "保存配置", modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary(), onClick = {
                    runCatching {
                        val target = uid.trim().toIntOrNull() ?: error("请填写数字UID")
                        NetworkConverterConfig(ipv4.trim(), ipv6.trim(), enabled, target)
                    }.onSuccess { error = null; update(it) }
                        .onFailure { error = it.message ?: "配置无效" }
                })
        }
    }
}
