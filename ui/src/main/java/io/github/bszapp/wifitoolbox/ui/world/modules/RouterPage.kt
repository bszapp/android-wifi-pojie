package io.github.bszapp.wifitoolbox.ui.world.modules

import android.os.Parcelable
import android.os.SystemClock
import java.util.WeakHashMap
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.Date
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
    RADIOS("无线接入点"), DEVICE("设备详情"), LAN("管口设置"), FORWARDS("端口转发"), RULE("转发规则")
}

@Parcelize
internal data class RouterPage(
    val id: Long,
    val section: RouterSection = RouterSection.HOME,
    val input: String = "",
    val index: Int = -1,
    val client: String = "",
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

// 只有前台页轮询，同一控制器下的同一路由器跨页面复用最后一份快照。
private class RouterCache {
    var status by mutableStateOf<RouterStatus?>(null)
    var failure by mutableStateOf<String?>(null)
    var lastSuccess = 0L
}

private val routerCaches = WeakHashMap<IWorldController, MutableMap<Long, RouterCache>>()

private fun lastUpdate(at: Long): String {
    val time = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(at))
    return "上次更新于$time"
}

@Composable
internal fun RouterScreen(controller: IWorldController, page: RouterPage, module: WorldModule,
                          navigation: @Composable () -> Unit, bottom: Dp, active: Boolean) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val cache = remember(controller, module.id) {
        val entries = routerCaches.getOrPut(controller) { mutableMapOf() }
        val ids = controller.snapshot.value?.modules?.mapTo(hashSetOf()) { it.id }.orEmpty()
        entries.keys.retainAll(ids)
        entries.getOrPut(module.id) { RouterCache() }
    }
    LaunchedEffect(controller, module.id, active, lifecycle, page.section) {
        if (!active || page.section == RouterSection.FORWARDS) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                val start = SystemClock.elapsedRealtime()
                try {
                    cache.status = withContext(Dispatchers.IO) {
                        RouterStatusTransport.decode(controller.transact(module.id, ReadRouterStatus))
                    }
                    cache.lastSuccess = System.currentTimeMillis()
                    cache.failure = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val reason = e.message ?: "无法读取网络状态"
                    cache.failure = if (cache.lastSuccess == 0L) reason
                        else "$reason，数据已过期，${lastUpdate(cache.lastSuccess)}"
                }
                delay((500L - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(1L))
            }
        }
    }
    RouterBody(controller, page, module, navigation, bottom, cache.status, cache.failure)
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
        RouterSection.DEVICES -> if (page.input.isEmpty()) "接入设备" else "接入设备（${page.input}）"
        RouterSection.RULE -> if (page.index == -1) "添加转发规则" else "编辑转发规则"
        else -> page.section.title
    }
    Scaffold(topBar = { TopAppBar(title = title, navigationIcon = navigation) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding).imePadding(), contentAlignment = Alignment.TopCenter) {
            val body = Modifier.widthIn(max = 680.dp).fillMaxSize()
            val footer = bottom + 20.dp
            val radios = remember(module.interfaceInputs, config.accessPoints, info) {
                RadioIndex(module.interfaceInputs, config, info)
            }
            if (page.section == RouterSection.RADIOS) {
                RadioList(page, body, radios, failure, footer)
            } else if (page.section == RouterSection.DEVICES) {
                DeviceList(page, body, info, radios, failure, footer)
            } else Column(body.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)
                .padding(top = 8.dp, bottom = footer), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (page.section == RouterSection.HOME) {
                    NetworkOverview(info, module, radios, failure)
                    module.error?.let { Message(it, true) }
                }
                failure?.let { Message(it, true) }
                when (page.section) {
                    RouterSection.HOME -> RouterMenu(module, config, info, radios)
                    RouterSection.DEVICE -> DeviceDetails(controller, page, info, config, failure)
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

private class RadioIndex(inputs: List<String>, config: HotspotConfig, info: RouterStatus?) {
    val connected = inputs.toSet()
    val profiles = config.accessPoints.associateBy { it.input }
    val live = info?.radios.orEmpty().associateBy { it.input }
    val names = (connected + profiles.keys + live.keys).toList()
    private val now = System.currentTimeMillis()
    val enabled = connected.filter { profiles[it]?.segment?.enabled == true }
    val failed = enabled.count { live[it]?.error != null }
    val missing = enabled.count { name ->
        val radio = live[name]
        radio == null || radio.error == null && (radio.stateUpdatedAt == 0L || radio.stateStale(now))
    }
    val broadcasting = enabled.count { name ->
        val radio = live[name]
        radio?.state == "ENABLED" && !radio.stateStale(now)
    }
    val online = info?.let {
        it.wired.count { device -> device.online } + live.values.sumOf { radio ->
            if (radio.clientsUpdatedAt == 0L || radio.clientsStale(now)) 0 else radio.clients.count { device -> device.online }
        }
    }
    val warnings = enabled.mapNotNull { name ->
        val radio = live[name]
        val text = if (radio == null) "正在读取设备列表" else radio.clientWarning()
        text?.let { name to it }
    }
}

internal fun RouterRadio.stateWarning(): String? = when {
    error != null -> error
    stateFailed && stateUpdatedAt == 0L -> "状态读取失败，正在重试"
    stateStale(System.currentTimeMillis()) -> "状态已过期，${lastUpdate(stateUpdatedAt)}"
    else -> null
}

internal fun RouterRadio.clientWarning(): String? = when {
    error != null -> "接入点异常"
    clientsUpdatedAt == 0L -> if (clientsFailed) "设备列表读取失败，正在重试" else "正在读取设备列表"
    clientsStale(System.currentTimeMillis()) -> "设备列表已过期，${lastUpdate(clientsUpdatedAt)}"
    else -> null
}

internal fun RouterRadio.clientSummary(): String =
    clientWarning() ?: "${clients.count { it.online }}台在线"

internal fun radioState(ap: WirelessAccessPoint, connected: Boolean, radio: RouterRadio?): String = when {
    !connected -> "未接入网卡"
    !ap.segment.enabled -> "已关闭"
    radio?.error != null -> "异常"
    radio == null -> "正在读取"
    radio.stateStale(System.currentTimeMillis()) -> "等待更新"
    radio.state == "ENABLED" -> "已开启"
    radio.state == "DISABLED" -> "已停用"
    radio.state == "DFS" -> "检测信道中"
    else -> "启动中"
}

@Composable
private fun NetworkOverview(info: RouterStatus?, module: WorldModule, radios: RadioIndex, failure: String?) {
    val navigator = LocalNavigator.current
    val clients = radios.online
    val uplink = info?.ipv4 != null
    val primary = colorScheme.primary
    val muted = colorScheme.onSurfaceVariantActions
    val idle = if (failure == null) "读取中" else "未知"
    val waiting = radios.warnings.isNotEmpty()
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
                    val section = when (i) {
                        0 -> RouterSection.WAN
                        1 -> RouterSection.RADIOS
                        else -> RouterSection.DEVICES
                    }
                    val enabled = when (i) { 0 -> uplink; 1 -> module.error == null; else -> (clients ?: 0) > 0 }
                    val ink = if (i == 1 && module.error != null) colorScheme.error else if (enabled) primary else muted
                    val action = Modifier.clickable { navigator.push(RouterPage(module.id, section)) }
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
                            1 -> when {
                                module.error != null -> "异常"
                                module.status == ModuleStatus.IDLE -> "空闲"
                                else -> module.status.label
                            }
                            else -> when { clients == null -> idle; waiting -> "已确认${clients}台在线"; else -> "${clients}台在线" }
                        }, color = colorScheme.onSurfaceVariantSummary, fontSize = 13.sp, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
private fun RouterMenu(module: WorldModule, config: HotspotConfig, info: RouterStatus?, radios: RadioIndex) {
    val navigator = LocalNavigator.current
    fun open(section: RouterSection, input: String = "", index: Int = -1) =
        navigator.push(RouterPage(module.id, section, input, index))
    Card(Modifier.fillMaxWidth()) {
        ArrowPreference(title = "接入设备", summary = "查看有线和无线设备详情",
            onClick = { open(RouterSection.DEVICES) })
        ArrowPreference(title = "无线接入点", summary = when {
            radios.names.isEmpty() -> "未接入网卡"
            info == null -> "已接入${radios.connected.size}张网卡"
            radios.failed > 0 -> "${radios.broadcasting}个已开启，${radios.failed}个异常"
            radios.missing > 0 -> "${radios.broadcasting}个已开启，${radios.missing}个等待更新"
            else -> "已接入${radios.connected.size}张网卡，${radios.broadcasting}个已开启"
        }, onClick = { open(RouterSection.RADIOS) })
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
private fun RadioList(page: RouterPage, modifier: Modifier, radios: RadioIndex, error: String?, bottom: Dp) {
    val navigator = LocalNavigator.current
    LazyColumn(modifier, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = bottom),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (error != null) item { Message(error, true) }
        if (radios.names.isEmpty()) item {
            BasicComponent(title = "未接入网卡", summary = "将多张网卡的接口流通过分汇流器接到路由器的网卡入口")
        }
        items(radios.names, key = { it }) { input ->
            val ap = radios.profiles[input] ?: WirelessAccessPoint(input)
            val radio = radios.live[input]
            val state = radioState(ap, input in radios.connected, radio)
            Card(Modifier.fillMaxWidth()) {
                ArrowPreference(title = input, summary = "${ap.ssid}，${ap.band.title}，信道${radio?.channel ?: ap.channel}",
                    endActions = { Text(state, fontSize = 13.sp,
                        color = when {
                            radio?.error != null -> colorScheme.error
                            radio?.state == "ENABLED" && !radio.stateStale(System.currentTimeMillis()) -> colorScheme.primary
                            else -> colorScheme.onSurfaceVariantSummary
                        }) },
                    onClick = { navigator.push(page.copy(section = RouterSection.WIFI, input = input)) })
                radio?.stateWarning()?.let { reason ->
                    Message(reason.lineSequence().first(), true)
                    Spacer(Modifier.height(10.dp))
                }
                if (radio != null && radio.error == null) {
                    ArrowPreference(title = "接入设备", summary = radio.clientSummary(),
                        onClick = { navigator.push(page.copy(section = RouterSection.DEVICES, input = input)) })
                }
            }
        }
    }
}

private val RouterClient.identity: String
    get() = mac?.let { "wifi/$it" } ?: "lan/${addresses.joinToString(",")}"

@Composable
private fun DeviceList(page: RouterPage, modifier: Modifier, info: RouterStatus?, radios: RadioIndex,
                       error: String?, bottom: Dp) {
    val navigator = LocalNavigator.current
    val devices = if (page.input.isEmpty()) info?.devices.orEmpty() else radios.live[page.input]?.clients.orEmpty()
    val unknown = radios.warnings.filter { page.input.isEmpty() || page.input == it.first }
    LazyColumn(modifier, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = bottom),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (error != null) item { Message(error, true) }
        if (info == null && error == null) item { Message("正在读取设备") }
        if (info != null) items(unknown) { (name, reason) -> Message("$name，$reason") }
        if (info != null && devices.isEmpty() && unknown.isEmpty()) item { BasicComponent(title = "暂无接入设备") }
        val outdated = unknown.mapTo(hashSetOf()) { it.first }
        val groups = devices.groupBy { device ->
            when {
                error != null || device.mac != null && device.port in outdated -> "上次记录"
                device.online -> "在线"
                else -> "已离线，仍保留租约"
            }
        }
        for (label in listOf("在线", "已离线，仍保留租约", "上次记录")) {
            val group = groups[label] ?: continue
            item { SmallTitle(text = "$label（${group.size}）") }
            items(group, key = { "${it.port}/${it.identity}" }) { device ->
                val ap = if (device.mac == null) null else radios.profiles[device.port]
                val connection = when {
                    device.mac == null -> "管口L" + device.port.removePrefix("lan")
                    ap == null -> device.port
                    else -> "${ap.ssid}（${ap.band.title}，${device.port}）"
                }
                val address = device.addresses.firstOrNull() ?: device.mac?.uppercase() ?: "暂无地址"
                Card(Modifier.fillMaxWidth()) {
                    ArrowPreference(title = device.name.ifBlank { device.mac?.uppercase() ?: "未命名设备" },
                        summary = if (device.name.isBlank() && device.addresses.isEmpty()) connection else "$connection\n$address",
                        onClick = { navigator.push(page.copy(section = RouterSection.DEVICE,
                            input = device.port, client = device.identity)) })
                }
            }
        }
    }
}

@Composable
private fun DeviceDetails(controller: IWorldController, page: RouterPage, info: RouterStatus?,
                          config: HotspotConfig, failure: String?) {
    if (info == null) {
        if (failure == null) Message("正在读取设备详情")
        return
    }
    val radio = info.radio(page.input)
    val wireless = page.client.startsWith("wifi/")
    val warning = if (wireless) radio?.clientWarning() else null
    warning?.let { Message(it) }
    val devices = if (wireless) radio?.clients.orEmpty() else info.wired
    val device = devices.find { it.port == page.input && it.identity == page.client }
    if (device == null) {
        if (warning != null) return
        Message(if (wireless && radio == null) "暂时无法获取${page.input}的设备列表" else "设备已断开，租约已失效")
        return
    }
    Card(Modifier.fillMaxWidth()) {
        BasicComponent(title = device.name.ifBlank { "未命名设备" },
            summary = when {
                warning != null || failure != null -> if (device.online) "上次在线" else "上次离线"
                device.online -> "在线"
                else -> "已离线，仍保留租约"
            })
        if (wireless) {
            val ap = config.access(page.input)
            Detail("接入网卡", page.input)
            Detail("WiFi名称", ap.ssid)
            Detail("频段", ap.band.title)
            radio?.channel?.let { Detail("信道", it.toString()) }
            radio?.frequency?.let { Detail("工作频率", "${it}MHz") }
        } else Detail("接入管口", "L" + device.port.removePrefix("lan"))
        device.seconds?.let { Detail("在线时长", elapsed(it)) }
        device.signal?.let { Detail("信号强度", "${it}dBm") }
        Spacer(Modifier.height(12.dp))
    }
    Card(Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(12.dp))
        device.mac?.let { Detail("MAC地址", it.uppercase()) }
        if (device.addresses.isEmpty()) Detail("IP地址", "暂无地址")
        device.addresses.forEach { Detail(if (':' in it) "IPv6" else "IPv4", it) }
        Spacer(Modifier.height(12.dp))
    }
    if (wireless) DeviceAccessAction(controller, page, device, config)
}
