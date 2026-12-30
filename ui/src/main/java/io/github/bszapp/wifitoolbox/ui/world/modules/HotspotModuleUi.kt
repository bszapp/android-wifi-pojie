package io.github.bszapp.wifitoolbox.ui.world.modules

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.ui.world.Caption
import io.github.bszapp.wifitoolbox.ui.world.plannerPaint
import top.yukonga.miuix.kmp.basic.*

private class RangeInput(segment: NetworkSegment) {
    var enabled by mutableStateOf(segment.enabled)
    var v4 by mutableStateOf(segment.ipv4)
    var v6 by mutableStateOf(segment.ipv6)
    fun value() = NetworkSegment(v4.trim(), v6.trim(), enabled)
}

private class AccessPointInput(ap: WirelessAccessPoint) {
    val input = ap.input
    val range = RangeInput(ap.segment)
    var name by mutableStateOf(ap.ssid)
    var password by mutableStateOf(ap.passphrase)
    var band by mutableStateOf(ap.band)
    var channel by mutableStateOf(ap.channel.toString())
    var auth by mutableStateOf(ap.auth)
    fun value() = WirelessAccessPoint(input, range.value(), name,
        if (auth == HotspotAuth.OPEN) "" else password, band, channel.toIntOrNull() ?: 0, auth)
}

@Composable
private fun AccessPointFields(ap: AccessPointInput, connected: Boolean) {
    val p = plannerPaint()
    var expanded by remember(ap) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Caption(ap.input + if (connected) "，已接入" else "，等待网卡流", bold = true)
            Caption(ap.name + "，" + ap.band.title, size = 12, color = p.muted)
        }
        TextButton(text = if (expanded) "收起" else "设置", onClick = { expanded = !expanded })
    }
    Toggle("启用接入点", ap.range.enabled) { ap.range.enabled = it; expanded = it }
    if (!expanded) return
    Field("热点名称", ap.name) { ap.name = it }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (band in HotspotBand.entries) TextButton(text = band.title, modifier = Modifier.weight(1f),
            colors = if (ap.band == band) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors(),
            onClick = {
                if (ap.band != band) {
                    ap.band = band
                    ap.channel = if (band == HotspotBand.BAND_5) "36" else "6"
                }
            })
    }
    Field("信道", ap.channel) { ap.channel = it }
    Caption(if (ap.band == HotspotBand.BAND_24) "可填1至13，实际以网卡支持为准" else
        "常用信道36、40、44、48、149、153、157、161，实际以网卡支持为准", lines = 3, size = 12, color = p.muted)
    Caption("认证方式", bold = true)
    for (row in HotspotAuth.entries.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (mode in row) TextButton(text = mode.title, modifier = Modifier.weight(1f),
            colors = if (mode == ap.auth) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors(),
            onClick = { ap.auth = mode })
    }
    if (ap.auth != HotspotAuth.OPEN) Field("热点口令", ap.password) { ap.password = it }
    Field("IPv4网段", ap.range.v4) { ap.range.v4 = it }
    Field("IPv6网段", ap.range.v6) { ap.range.v6 = it }
    val gateway = runCatching { NetworkPrefix(ap.range.v4.trim(), 32).last().hostAddress }.getOrNull()
    if (gateway != null) Caption("IPv4网关$gateway", color = p.muted, size = 12)
}

private class ForwardInput(rule: PortForward? = null) {
    var protocol by mutableStateOf(rule?.protocol ?: "TCP")
    var port by mutableStateOf(rule?.external?.toString().orEmpty())
    var target by mutableStateOf(rule?.destination.orEmpty())
    var inside by mutableStateOf(rule?.internalPort?.toString().orEmpty())
    fun value() = PortForward(protocol, port.toIntOrNull() ?: 0, target.trim(), inside.toIntOrNull() ?: 0)
}

@Composable
private fun Field(label: String, value: String, change: (String) -> Unit) {
    TextField(value = value, onValueChange = change, label = label, singleLine = true, modifier = Modifier.fillMaxWidth())
}

@Composable
private fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Caption(label, Modifier.weight(1f), bold = true)
        Switch(checked = checked, onCheckedChange = change)
    }
}

internal object HotspotModuleUi : WorldModuleUi {
    override val displaysInEditor = true
    override fun EditorPresentation(module: WorldModule) = WorldModuleEditorPresentation(module.name, module.error)

    @Composable
    override fun EditorProperties(module: WorldModule, update: (WorldConfiguration) -> Unit) {
        val value = module.configuration as HotspotConfig
        val p = plannerPaint()
        var page by remember(module.id) { mutableIntStateOf(0) }
        key(module.id, value) {
            var fixed by remember { mutableStateOf(value.fixed) }
            var v4 by remember { mutableStateOf(value.requestedV4) }
            var v6 by remember { mutableStateOf(value.requestedV6) }
            val ranges = remember { value.outputs.map(::RangeInput) }
            val aps = remember { value.accessPoints.map(::AccessPointInput).toMutableStateList() }
            LaunchedEffect(module.interfaceInputs) {
                for (name in module.interfaceInputs) if (aps.none { it.input == name }) {
                    aps.add(AccessPointInput(WirelessAccessPoint(name)))
                }
            }
            val rules = remember { value.forwards.map(::ForwardInput).toMutableStateList() }
            var error by remember { mutableStateOf<String?>(null) }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("上游", "管口", "无线", "转发").chunked(2).forEachIndexed { row, titles ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((index, title) in titles.withIndex()) {
                            val num = row * 2 + index
                            TextButton(text = title, modifier = Modifier.weight(1f),
                                colors = if (num == page) ButtonDefaults.textButtonColorsPrimary() else ButtonDefaults.textButtonColors(),
                                onClick = { page = num })
                        }
                    }
                }
                when (page) {
                    0 -> {
                        Toggle(if (fixed) "请求固定IP" else "自动分配IP", fixed) { fixed = it }
                        if (fixed) {
                            Field("上游IPv4", v4) { v4 = it }
                            Field("上游IPv6", v6) { v6 = it }
                            Caption("留空的地址族自动分配", color = p.muted, size = 12)
                        }
                    }
                    1 -> {
                        for ((i, range) in ranges.withIndex()) {
                            Toggle("输出L${i+1}", range.enabled) { range.enabled = it }
                            if (range.enabled) {
                                Field("IPv4网段", range.v4) { range.v4 = it }
                                Field("IPv6网段", range.v6) { range.v6 = it }
                            }
                        }
                    }
                    2 -> {
                        if (module.interfaceInputs.isEmpty()) Caption("从传送带接入网卡接口流后，可分别设置每张网卡的热点。",
                            color = p.muted, size = 13, lines = 3)
                        for (ap in aps) key(ap.input) {
                            AccessPointFields(ap, ap.input in module.interfaceInputs)
                            if (ap.input !in module.interfaceInputs) TextButton(text = "移除此配置",
                                onClick = { aps.remove(ap) })
                        }
                    }
                    3 -> {
                        Caption("手动规则优先。模块监听、UPnP和NAT-PMP按登记顺序分配。", color = p.muted, lines = 3, size = 12)
                        for (rule in rules) key(rule) {
                            Toggle(if (rule.protocol == "UDP") "使用UDP" else "使用TCP", rule.protocol == "UDP") {
                                rule.protocol = if (it) "UDP" else "TCP"
                            }
                            Field("外部端口", rule.port) { rule.port = it }
                            Field("下游IP", rule.target) { rule.target = it }
                            Field("下游端口", rule.inside) { rule.inside = it }
                            TextButton(text = "移除此规则", onClick = { rules.remove(rule) })
                        }
                        TextButton(text = "添加转发规则", modifier = Modifier.fillMaxWidth(), onClick = { rules.add(ForwardInput()) })
                    }
                }
                error?.let { Caption(it, color = p.error, lines = 3) }
                TextButton(text = "保存配置", colors = ButtonDefaults.textButtonColorsPrimary(), modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        runCatching {
                            HotspotConfig(ranges.map { it.value() }, aps.map { it.value() }, fixed, v4.trim(), v6.trim(), rules.map { it.value() })
                        }.onSuccess { error = null; update(it) }.onFailure { error = it.message ?: "配置无效" }
                    })
            }
        }
    }
}
