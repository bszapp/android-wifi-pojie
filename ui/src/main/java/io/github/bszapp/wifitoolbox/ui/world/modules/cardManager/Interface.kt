package io.github.bszapp.wifitoolbox.ui.world.modules.cardManager

import androidx.compose.foundation.layout.*
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.CardStatus
import io.github.bszapp.wifitoolbox.contract.world.ReadCardStatus
import io.github.bszapp.wifitoolbox.ui.world.LocalMapController
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.frequencyToChannel
import kotlinx.coroutines.*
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
        CardInformation(module.id)
        DownstreamSettings(module, update)
    }
}

@Composable
internal fun DownstreamSettings(module: WorldModule, update: (WorldConfiguration) -> Unit) {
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

@Composable
private fun CardInformation(id: Long) {
    val controller = LocalMapController.current ?: return
    var status by remember(id) { mutableStateOf<CardStatus?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(controller, id) {
        while (isActive) {
            try {
                status = withContext(Dispatchers.IO) {
                    PagedDataTransport.decode(controller.transact(id, ReadCardStatus), CardStatus::class.java)
                }
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = null
                error = e.message ?: "读取失败"
            }
            delay(1500)
        }
    }
    val data = status
    if (data == null || data.name.isEmpty()) {
        Caption(error ?: if (data == null) "正在读取网卡" else "等待接入网卡")
        return
    }
    val muted = plannerPaint().muted
    @Composable fun entry(label: String, value: String?) {
        if (value.isNullOrBlank()) return
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Caption(label, Modifier.width(78.dp), 13, muted)
            Caption(value, Modifier.weight(1f), 13, lines = 3)
        }
    }
    entry("网卡", data.name)
    entry("MAC地址", data.mac?.uppercase() ?: "暂不可用")
    data.frequency?.let { freq ->
        entry("信道", frequencyToChannel(freq)?.let { "$it（${freq}MHz）" } ?: "${freq}MHz")
    }
    if (data.monitor) {
        entry("捕获状态", when (val n = data.observers) {
            null -> "未接管"
            0 -> "空闲"
            else -> "捕获中，${n}个订阅"
        })
    } else {
        val link = data.link
        entry("网络", link?.ssid?.ifBlank { "未连接" } ?: "未连接")
        entry("BSSID", link?.bssid)
        entry("认证方式", link?.security)
        entry("信号", link?.signal?.let { "${it}dBm" })
        entry("速率", link?.speed?.let { "${it}Mbps" })
        entry("IPv4", link?.ipv4)
        entry("IPv6", link?.ipv6)
        entry("网关", data.gateway)
        entry("DNS", data.dns.joinToString("，"))
    }
}
