package io.github.bszapp.wifitoolbox.ui.world.modules

import android.os.Parcelable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation3.runtime.NavKey
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.world.title
import kotlinx.coroutines.*
import kotlinx.parcelize.Parcelize
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme

internal enum class RouterSection(val title: String) {
    ACCESS("访问控制"), HOME("路由器"), DEVICES("接入设备"), WAN("上游网络"), WIFI("WiFi设置"),
    LAN("管口设置"), FORWARDS("端口转发"), RULE("转发规则")
}

@Parcelize
internal data class RouterPage(
    val id: Long,
    val section: RouterSection = RouterSection.HOME,
    val input: String = "",
    val index: Int = -1,
) : NavKey, Parcelable

@Composable
internal fun RouterDestination(controller: IWorldController, page: RouterPage) {
    val world by controller.snapshot.collectAsStateWithLifecycle()
    val module = world?.modules?.find { it.id == page.id && it.configuration is HotspotConfig }
    val navigator = LocalNavigator.current
    val back: @Composable () -> Unit = {
        IconButton(onClick = { if (navigator.current() == page) navigator.pop() }) {
            Icon(imageVector = MiuixIcons.Back, contentDescription = "返回")
        }
    }
    if (module == null) {
        Scaffold(topBar = { TopAppBar(title = "路由器", navigationIcon = back) }) { padding ->
            BasicComponent(modifier = Modifier.padding(padding),
                title = if (world == null) "正在读取路由器" else "路由器已移除")
        }
    } else RouterScreen(controller, page, module, back, 0.dp, navigator.current() == page)
}

@Composable
internal fun RouterScreen(controller: IWorldController, page: RouterPage, module: WorldModule,
                          navigation: @Composable () -> Unit, bottom: Dp, active: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var status by remember(module.id) { mutableStateOf<RouterStatus?>(null) }
    var failure by remember(module.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(controller, module.id, active, lifecycle, page.section) {
        if (!active || page.section == RouterSection.FORWARDS) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                try {
                    status = withContext(Dispatchers.IO) {
                        PagedDataTransport.decode(controller.transact(module.id, ReadRouterStatus), RouterStatus::class.java)
                    }
                    failure = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status = null
                    failure = e.message ?: "无法读取网络状态"
                }
                delay(2000)
            }
        }
    }
    RouterBody(controller, page, module, navigation, bottom, status, failure)
}

@Composable
internal fun RouterBody(controller: IWorldController, page: RouterPage, module: WorldModule,
                        navigation: @Composable () -> Unit, bottom: Dp, info: RouterStatus?, failure: String?) {
    val navigator = LocalNavigator.current
    val config = module.configuration as HotspotConfig
    val title = when (page.section) {
        RouterSection.HOME -> module.title()
        RouterSection.LAN -> "管口L${page.index + 1}"
        RouterSection.WIFI -> "WiFi设置（${page.input}）"
        RouterSection.RULE -> if (page.index == -1) "添加转发规则" else "编辑转发规则"
        else -> page.section.title
    }
    Scaffold(topBar = { TopAppBar(title = title, navigationIcon = navigation) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            val body = Modifier.widthIn(max = 680.dp).fillMaxSize()
            val footer = bottom + 20.dp
            if (page.section == RouterSection.DEVICES) {
                DeviceList(controller, page, body, info, module, config, failure, footer)
            } else Column(body.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)
                .padding(top = 8.dp, bottom = footer), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (page.section == RouterSection.HOME) {
                    NetworkOverview(info, module, config, failure)
                    module.error?.let { Message(it, true) }
                }
                failure?.let { Message(it, true) }
                when (page.section) {
                    RouterSection.HOME -> RouterMenu(module, config, info)
                    RouterSection.ACCESS -> AccessSettings(controller, page, config, info)
                    RouterSection.FORWARDS -> ForwardList(page, config)
                    else -> RouterSettings(controller, page, module, config, info) {
                        if (navigator.current() == page) navigator.pop()
                    }
                }
            }
        }
    }
}

@Composable
internal fun Message(text: String, error: Boolean = false) {
    Text(text, modifier = Modifier.padding(horizontal = 12.dp), fontSize = 14.sp,
        color = if (error) colorScheme.error else colorScheme.onSurfaceVariantSummary)
}

@Composable
internal fun Detail(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, color = colorScheme.onSurfaceVariantSummary, fontSize = 14.sp)
        Text(value, Modifier.weight(1f), textAlign = TextAlign.End, fontSize = 14.sp)
    }
}

private val RouterStatus.devices get() = wired + radios.flatMap { it.clients }
internal fun HotspotConfig.access(input: String) = accessPoints.find { it.input == input } ?: WirelessAccessPoint(input)
internal fun RouterStatus?.radio(input: String) = this?.radios?.find { it.input == input }

internal fun radioState(ap: WirelessAccessPoint, module: WorldModule, radio: RouterRadio?): String = when {
    ap.input !in module.interfaceInputs -> "未接入网卡"
    !ap.segment.enabled -> "已关闭"
    radio?.state == "ENABLED" -> "已开启"
    radio?.state == "DISABLED" -> "已停用"
    radio?.state == "DFS" -> "检测信道中"
    radio != null -> "启动中"
    else -> "未获取状态"
}

@Composable
private fun NetworkOverview(info: RouterStatus?, module: WorldModule, config: HotspotConfig, failure: String?) {
    val navigator = LocalNavigator.current
    val clients = info?.devices?.count { it.online }
    val uplink = info?.ipv4 != null
    val primary = colorScheme.primary
    val muted = colorScheme.onSurfaceVariantActions
    val idle = if (failure == null) "读取中" else "未知"
    val waiting = config.accessPoints.any { it.segment.enabled && it.input in module.interfaceInputs && info.radio(it.input) == null }
    Card(modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().padding(vertical = 22.dp)) {
            Canvas(Modifier.fillMaxWidth().height(38.dp)) {
                val unit = size.width / 6
                val space = 24.dp.toPx()
                for (i in 0..1) {
                    val linked = if (i == 0) uplink else (clients ?: 0) > 0
                    drawLine(if (linked) primary else muted, Offset((1 + i * 2) * unit + space, center.y),
                        Offset((3 + i * 2) * unit - space, center.y), 1.5.dp.toPx(),
                        pathEffect = if (linked) null else PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())))
                }
            }
            Row {
                for (i in 0..2) {
                    val section = if (i == 0) RouterSection.WAN else RouterSection.DEVICES
                    val enabled = when (i) { 0 -> uplink; 1 -> module.error == null; else -> (clients ?: 0) > 0 }
                    val ink = if (i == 1 && module.error != null) colorScheme.error else if (enabled) primary else muted
                    val action = if (i == 1) Modifier else Modifier.clickable { navigator.push(RouterPage(module.id, section)) }
                    Column(Modifier.weight(1f).then(action), horizontalAlignment = Alignment.CenterHorizontally) {
                        Canvas(Modifier.size(38.dp)) {
                            val w = size.width
                            val stroke = Stroke(2.dp.toPx())
                            fun box(x: Float, y: Float, a: Float, b: Float) = drawRoundRect(ink, Offset(w*x,w*y),
                                Size(w*a,w*b), CornerRadius(4.dp.toPx()), style = stroke)
                            fun line(x: Float, y: Float, a: Float, b: Float) =
                                drawLine(ink, Offset(w*x,w*y), Offset(w*a,w*b), stroke.width)
                            when (i) {
                                0 -> {
                                    drawCircle(ink,w*.4f,style=stroke)
                                    drawOval(ink,Offset(w*.33f,w*.1f),Size(w*.34f,w*.8f),style=stroke)
                                    line(.1f,.5f,.9f,.5f)
                                }
                                1 -> {
                                    box(.06f,.45f,.88f,.37f)
                                    line(.19f,.45f,.12f,.09f)
                                    line(.81f,.45f,.88f,.09f)
                                    for (x in listOf(.23f,.38f,.53f)) drawCircle(ink,w*.035f,Offset(w*x,w*.64f))
                                }
                                else -> {
                                    box(.06f,.1f,.54f,.58f)
                                    line(.33f,.68f,.33f,.82f)
                                    line(.14f,.82f,.52f,.82f)
                                    box(.69f,.32f,.26f,.57f)
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(listOf("上游设置","路由器","接入设备")[i], color = if (i == 1) colorScheme.onSurface else primary, fontWeight = FontWeight.Medium, fontSize = 16.sp)
                        Text(when (i) {
                            0 -> when { info == null -> idle; !uplink -> "未连接"; else -> info.ipv4.orEmpty() }
                            1 -> when { module.error != null -> "异常"; info == null -> idle; info.exitV6 != null -> "双栈出口"; info.exitV4 != null -> "IPv4出口"; else -> "局域网" }
                            else -> when { clients == null -> idle; waiting -> "状态不全"; else -> "${clients}台在线" }
                        }, color = colorScheme.onSurfaceVariantSummary, fontSize = 13.sp, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
private fun RouterMenu(module: WorldModule, config: HotspotConfig, info: RouterStatus?) {
    val navigator = LocalNavigator.current
    fun open(section: RouterSection, input: String = "", index: Int = -1) =
        navigator.push(RouterPage(module.id, section, input, index))
    val interfaces = (module.interfaceInputs + config.accessPoints.map { it.input }).distinct()
    SmallTitle(text = "无线网络")
    Card(Modifier.fillMaxWidth()) {
        if (interfaces.isEmpty()) BasicComponent(title = "未接入网卡", summary = "用传送带将网卡接口流接到路由器的网卡入口")
        for (input in interfaces) {
            val ap = config.access(input)
            val radio = info.radio(input)
            val channel = radio?.channel ?: ap.channel
            ArrowPreference(title = ap.ssid, summary = "$input，${ap.band.title}，信道$channel",
                endActions = { Text(radioState(ap, module, radio), fontSize = 13.sp,
                    color = if (radio?.state == "ENABLED") colorScheme.primary else colorScheme.onSurfaceVariantSummary) },
                onClick = { open(RouterSection.WIFI, input) })
        }
    }
    Card(Modifier.fillMaxWidth()) {
        val pending = info?.pending.orEmpty().size
        ArrowPreference(title = "访问控制", summary = if (config.access.whitelist) "仅允许白名单设备" else "允许黑名单以外的设备",
            endActions = { if (pending > 0) Text("${pending}台待批准", color = colorScheme.primary) },
            onClick = { open(RouterSection.ACCESS) })
    }
    SmallTitle(text = "局域网")
    Card(Modifier.fillMaxWidth()) {
        config.outputs.forEachIndexed { i, segment ->
            val count = info?.wired?.count { it.port == "lan${i+1}" }
            ArrowPreference(title = "管口L${i+1}", summary = if (segment.enabled) segment.ipv4 else null,
                endActions = {
                    Text(when { !segment.enabled -> "已关闭"; count == null -> "已启用"; else -> "${count}台在线" },
                        color = colorScheme.onSurfaceVariantSummary, fontSize = 14.sp)
                }, onClick = { open(RouterSection.LAN, index = i) })
        }
        ArrowPreference(title = "端口转发", summary = "${config.forwards.size}条手动规则",
            onClick = { open(RouterSection.FORWARDS) })
    }
}

private fun elapsed(seconds: Long): String = buildString {
    if (seconds >= 3600) append("${seconds / 3600}小时")
    if (seconds >= 60) append("${seconds / 60 % 60}分")
    append("${seconds % 60}秒")
}

@Composable
private fun DeviceList(controller: IWorldController, page: RouterPage, modifier: Modifier, info: RouterStatus?, module: WorldModule, config: HotspotConfig, error: String?, bottom: Dp) {
    val devices = info?.devices.orEmpty()
    LazyColumn(modifier, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = bottom),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (info == null) item { Message(error ?: "正在读取设备", error != null) }
        val unknown = config.accessPoints.filter { it.segment.enabled && it.input in module.interfaceInputs && info.radio(it.input) == null }
        if (info != null && unknown.isNotEmpty()) item { Message("未取得无线设备列表，" + unknown.joinToString("、") { it.input }) }
        if (info != null && devices.isEmpty() && unknown.isEmpty()) item { BasicComponent(title = "暂无接入设备") }
        for (online in listOf(true, false)) {
            val group = devices.filter { it.online == online }
            if (group.isEmpty()) continue
            item { SmallTitle(text = if (online) "在线（${group.size}）" else "已离线，仍保留租约（${group.size}）") }
            items(group) { device ->
                Card(Modifier.fillMaxWidth()) {
                    val access = if (device.mac == null) "管口L" + device.port.removePrefix("lan") else {
                        val ap = config.access(device.port)
                        "${ap.ssid}（${ap.band.title}，${ap.input}）"
                    }
                    BasicComponent(title = device.name.ifBlank { "未命名设备" }, summary = access)
                    device.seconds?.let { Detail("在线时长", elapsed(it)) }
                    device.signal?.let { Detail("信号强度", "${it}dBm") }
                    device.mac?.let { Detail("MAC地址", it.uppercase()) }
                    if (device.addresses.isEmpty()) Detail("IP地址", "暂无地址")
                    device.addresses.forEach { Detail(if (':' in it) "IPv6" else "IPv4", it) }
                    if (device.mac != null) DeviceAccessAction(controller, page, device, config)
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}
