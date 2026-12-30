package io.github.bszapp.wifitoolbox.ui.world.modules

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
private fun Field(label: String, value: String, number: Boolean = false, change: (String) -> Unit) {
    TextField(value = value, onValueChange = change, label = label, singleLine = true,
        keyboardOptions = if (number) KeyboardOptions(keyboardType = KeyboardType.Number) else KeyboardOptions.Default,
        modifier = Modifier.fillMaxWidth())
}

@Composable
private fun Details(content: @Composable ColumnScope.() -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 12.dp), content = content)
    }
}

@Composable
private fun SaveActions(
    controller: IWorldController, page: RouterPage, done: () -> Unit,
    removeTitle: String? = null, remove: ((HotspotConfig) -> HotspotConfig)? = null,
    transform: (HotspotConfig) -> HotspotConfig,
) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf(false) }
    fun applyChange(change: (HotspotConfig) -> HotspotConfig) {
        if (saving) return
        saving = true
        failure = null
        scope.launch {
            try {
                val latest = controller.snapshot.value?.modules?.find { it.id == page.id }?.configuration as? HotspotConfig
                    ?: error("路由器不可用")
                val next = change(latest)
                if (latest != next) controller.patch(WorldPatch(
                    configureModules = listOf(WorldModuleConfiguration(page.id, next))))
                done()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: "保存失败"
            } finally {
                saving = false
            }
        }
    }
    failure?.let { Message(it, true) }
    TextButton(text = if (saving) "正在保存" else "保存", enabled = !saving,
        modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary(),
        onClick = { applyChange(transform) })
    if (remove != null && removeTitle != null) {
        TextButton(text = removeTitle, enabled = !saving, modifier = Modifier.fillMaxWidth(), onClick = { confirm = true })
        if (confirm) WindowDialog(show = true, title = "确认$removeTitle？", onDismissRequest = { confirm = false }) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(text = "取消", modifier = Modifier.weight(1f), onClick = { confirm = false })
                TextButton(text = "删除", modifier = Modifier.weight(1f), onClick = {
                    confirm = false
                    applyChange(remove)
                })
            }
        }
    }
}

@Composable
internal fun RouterSettings(controller: IWorldController, page: RouterPage, module: WorldModule,
                            config: HotspotConfig, info: RouterStatus?, done: () -> Unit) {
    when (page.section) {
        RouterSection.WAN -> {
            var fixed by rememberSaveable { mutableStateOf(config.fixed) }
            var ipv4 by rememberSaveable { mutableStateOf(config.requestedV4) }
            var ipv6 by rememberSaveable { mutableStateOf(config.requestedV6) }
            if (info != null) Details {
                Detail("上游", if (info.ipv4 == null) "未连接" else "已连接")
                info.ipv4?.let { Detail("分配的IPv4", it) }
                info.ipv6?.let { Detail("分配的IPv6", it) }
                info.exitV4?.let { Detail("出口IPv4", it) }
                info.exitV6?.let { Detail("出口IPv6", it) }
                info.dns.forEach { Detail("DNS", it) }
            }
            Card(Modifier.fillMaxWidth()) {
                OverlayDropdownPreference(title = "地址分配", items = listOf("自动分配", "请求固定IP"),
                    selectedIndex = if (fixed) 1 else 0, onSelectedIndexChange = { fixed = it == 1 })
            }
            if (fixed) {
                Field("IPv4地址", ipv4) { ipv4 = it }
                Field("IPv6地址", ipv6) { ipv6 = it }
                Message("至少填写一个地址，留空的地址自动分配")
            }
            SaveActions(controller, page, done) { it.copy(fixed = fixed, requestedV4 = ipv4.trim(), requestedV6 = ipv6.trim()) }
        }
        RouterSection.WIFI -> WiFiSettings(controller, page, module, config, info.radio(page.input), done)
        RouterSection.LAN -> {
            val current = config.outputs[page.index]
            var enabled by rememberSaveable { mutableStateOf(current.enabled) }
            Card(Modifier.fillMaxWidth()) {
                SwitchPreference(title = "启用管口", checked = enabled, onCheckedChange = { enabled = it })
            }
            val range = NetworkFields(current, enabled, false)
            SaveActions(controller, page, done) { latest ->
                latest.copy(outputs = latest.outputs.toMutableList().apply { set(page.index, range()) })
            }
        }
        RouterSection.RULE -> RuleSettings(controller, page, config, info, done)
        else -> Unit
    }
}

@Composable
private fun NetworkFields(current: NetworkSegment, enabled: Boolean, wireless: Boolean): () -> NetworkSegment {
    var ipv4 by rememberSaveable { mutableStateOf(current.ipv4) }
    var ipv6 by rememberSaveable { mutableStateOf(current.ipv6) }
    SmallTitle(text = "地址分配")
    Field("IPv4网段", ipv4) { ipv4 = it }
    Field("IPv6网段", ipv6) { ipv6 = it }
    fun prefix(value: String, bits: Int) = runCatching { NetworkPrefix(value.trim(), bits) }.getOrNull()
    val v4 = remember(ipv4) { prefix(ipv4, 32) }
    val v6 = remember(ipv6) { prefix(ipv6, 128) }
    if (v4 == null) Message("IPv4网段格式示例：192.168.1.0/24", true)
    if (v6 == null) Message("IPv6网段格式示例：fd50::/64", true)
    if (wireless && v4 != null && v6 != null) Details {
        Detail("IPv4网关", v4.last().hostAddress.orEmpty())
        Detail("IPv6网关", v6.last().hostAddress.orEmpty())
    }
    return {
        require(v4 != null && v6 != null) { "请检查网段起始地址和前缀长度" }
        NetworkSegment(ipv4.trim(), ipv6.trim(), enabled)
    }
}

@Composable
private fun WiFiSettings(controller: IWorldController, page: RouterPage, module: WorldModule, config: HotspotConfig,
                         radio: RouterRadio?, done: () -> Unit) {
    val input = page.input
    val ap = config.access(input)
    var enabled by rememberSaveable { mutableStateOf(ap.segment.enabled) }
    var ssid by rememberSaveable { mutableStateOf(ap.ssid) }
    var password by rememberSaveable { mutableStateOf(ap.passphrase) }
    var auth by rememberSaveable { mutableStateOf(ap.auth) }
    var band by rememberSaveable { mutableStateOf(ap.band) }
    var channel by rememberSaveable { mutableIntStateOf(ap.channel) }
    Details {
        Detail("当前状态", radioState(ap, module, radio))
        if (radio != null) {
            Detail("MAC地址", radio.mac.uppercase())
            radio.frequency?.let { Detail("工作频率", "${it}MHz") }
            radio.channel?.let { Detail("当前信道", it.toString()) }
            Detail("在线设备", "${radio.clients.count { it.online }}台")
        }
    }
    Card(Modifier.fillMaxWidth()) {
        SwitchPreference(title = "启用WiFi", checked = enabled, onCheckedChange = { enabled = it })
        OverlayDropdownPreference(title = "频段", items = HotspotBand.entries.map { it.title },
            selectedIndex = band.ordinal, onSelectedIndexChange = {
                if (it != band.ordinal) {
                    band = HotspotBand.entries[it]
                    channel = if (band == HotspotBand.BAND_5) 36 else 6
                }
            })
        OverlayDropdownPreference(title = "信道", items = band.channels.map { it.toString() },
            selectedIndex = band.channels.indexOf(channel), onSelectedIndexChange = { channel = band.channels[it] })
        OverlayDropdownPreference(title = "认证方式", items = HotspotAuth.entries.map { it.title },
            selectedIndex = auth.ordinal, onSelectedIndexChange = { auth = HotspotAuth.entries[it] })
    }
    Field("WiFi名称", ssid) { ssid = it }
    if (auth != HotspotAuth.OPEN) Field("WiFi密码", password) { password = it }
    val range = NetworkFields(ap.segment, enabled, true)
    val removable = input !in module.interfaceInputs && config.accessPoints.any { it.input == input }
    SaveActions(controller, page, done, if (removable) "删除网卡配置" else null,
        remove = { latest -> latest.copy(accessPoints = latest.accessPoints.filterNot { it.input == input }) }) { latest ->
        val next = WirelessAccessPoint(input, range(), ssid, if (auth == HotspotAuth.OPEN) "" else password,
            band, channel, auth)
        val profiles = latest.accessPoints.toMutableList()
        val index = profiles.indexOfFirst { it.input == input }
        if (index == -1) profiles.add(next) else profiles[index] = next
        latest.copy(accessPoints = profiles)
    }
}

@Composable
internal fun ForwardList(page: RouterPage, config: HotspotConfig) {
    val navigator = LocalNavigator.current
    fun open(index: Int) = navigator.push(page.copy(section = RouterSection.RULE, index = index))
    Message("手动规则优先。模块监听、UPnP和NAT-PMP按登记顺序分配端口。")
    if (config.forwards.isNotEmpty()) Card(Modifier.fillMaxWidth()) {
        config.forwards.forEachIndexed { i, rule ->
            ArrowPreference(title = "${rule.protocol}外部端口${rule.external}",
                summary = "${rule.destination}，内部端口${rule.internalPort}", onClick = { open(i) })
        }
    }
    TextButton(text = "添加转发规则", modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary(),
        onClick = { open(-1) })
}

@Composable
private fun RuleSettings(controller: IWorldController, page: RouterPage, config: HotspotConfig, info: RouterStatus?,
                         done: () -> Unit) {
    val old by rememberSaveable { mutableStateOf(config.forwards.getOrNull(page.index)) }
    var protocol by rememberSaveable { mutableStateOf(old?.protocol ?: "TCP") }
    var external by rememberSaveable { mutableStateOf(old?.external?.toString().orEmpty()) }
    var target by rememberSaveable { mutableStateOf(old?.destination.orEmpty()) }
    var inside by rememberSaveable { mutableStateOf(old?.internalPort?.toString().orEmpty()) }
    val clients = info?.let { it.wired + it.radios.flatMap { ap -> ap.clients } }.orEmpty()
    val options = clients.filter { it.online }.flatMap { client ->
        client.addresses.map { it to "${client.name.ifBlank { client.port }}（$it）" }
    }
    Card(Modifier.fillMaxWidth()) {
        OverlayDropdownPreference(title = "协议", items = listOf("TCP", "UDP"), selectedIndex = if (protocol == "TCP") 0 else 1,
            onSelectedIndexChange = { protocol = if (it == 0) "TCP" else "UDP" })
        if (options.isNotEmpty()) OverlayDropdownPreference(title = "目标设备",
            items = listOf("手动填写") + options.map { it.second },
            selectedIndex = options.indexOfFirst { it.first == target } + 1,
            onSelectedIndexChange = { target = options.getOrNull(it - 1)?.first.orEmpty() })
    }
    Field("外部端口", external, true) { external = it }
    Field("下游IP地址", target) { target = it }
    Field("内部端口", inside, true) { inside = it }
    fun rules(latest: HotspotConfig): MutableList<PortForward> {
        if (page.index >= 0) require(old != null && latest.forwards.getOrNull(page.index) == old) { "规则已更改，请重新打开" }
        return latest.forwards.toMutableList()
    }
    SaveActions(controller, page, done, if (old != null) "删除规则" else null,
        remove = { latest -> latest.copy(forwards = rules(latest).apply { removeAt(page.index) }) }) { latest ->
        val next = PortForward(protocol, external.toIntOrNull() ?: 0, target.trim(), inside.toIntOrNull() ?: 0)
        latest.copy(forwards = rules(latest).apply { if (old == null) add(next) else set(page.index, next) })
    }
}
