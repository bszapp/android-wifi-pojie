package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Key
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorAccessPointSummary
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorDisconnectionType
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import io.github.bszapp.wifitoolbox.ui.model.MergedWifiGroup
import io.github.bszapp.wifitoolbox.ui.model.WifiDeviceRiskCatalog
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiDetailSheet
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiGroupCard
import io.github.bszapp.wifitoolbox.ui.world.ListPageMenuOption
import io.github.bszapp.wifitoolbox.ui.world.ListToolbarAction
import io.github.bszapp.wifitoolbox.ui.world.WorldEmptyContent
import io.github.bszapp.wifitoolbox.ui.world.WorldFeatureLayout
import io.github.bszapp.wifitoolbox.ui.world.WorldToolbarButton
import io.github.bszapp.wifitoolbox.ui.world.WorldToolbarMenu
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun PcapToolScreen(model: PcapToolViewModel, onBack: () -> Unit) {
    val navigator = LocalNavigator.current
    val bottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    // 返回已提交时固定最后一帧，取消导入和释放文件都不会把退出动画切回空列表。
    val frame = model.closingFrame ?: PcapFrame(
        model.overview.collectAsStateWithLifecycle().value,
        model.progress.collectAsStateWithLifecycle().value,
        model.errors.collectAsStateWithLifecycle().value,
    )
    SideEffect { model.displayed(frame) }
    val (state, progress, errors) = frame
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), model::importFiles)
    val idle = progress == null
    val canClear = idle && state.packets > 0
    LaunchedEffect(model) { model.open() }

    val assets = LocalContext.current.assets
    val catalog by produceState<WifiDeviceRiskCatalog?>(null, assets) {
        value = withContext(Dispatchers.IO) { WifiDeviceRiskCatalog(assets) }
    }
    val byBssid = remember(state.points) { state.points.associateBy { it.bssid.lowercase() } }
    val assessments = remember(byBssid, catalog) {
        catalog?.let { local -> byBssid.mapValues { local.assess(it.key) } }.orEmpty()
    }
    val groups = remember(state.points) {
        MergedWifiGroup.buildFrom(emptyList(), emptyList(), null, state.points.map { it.asAccessPoint() })
    }
    var selected by remember { mutableStateOf<MergedWifiGroup?>(null) }
    var detailOpen by remember { mutableStateOf(false) }
    var eventsOpen by remember { mutableStateOf(false) }
    val openCommunication: (String, String) -> Unit = { bssid, mac ->
        navigator.push(Route.Capture(bssid, mac, module = null))
    }
    WorldFeatureLayout("PCAP解析器", bottom, navigation = { CaptureBackButton(onBack) }, actions = {
        WorldToolbarButton(ListToolbarAction.CAPTURE, idle && state.session != 0L) {
            navigator.push(Route.Capture(module = null))
        }
        // 部分文档提供方把PCAP标记为通用二进制，具体格式按文件头判断。
        IconButton(enabled = idle, onClick = { importer.launch(arrayOf("*/*")) }) {
            Icon(Icons.Rounded.FileUpload, "导入PCAP", tint = MiuixTheme.colorScheme.onSurface)
        }
        WorldToolbarMenu(ListToolbarAction.CLEAR.icon, "清理抓取数据", listOf(
            ListPageMenuOption("all", "清空抓取数据（" + formatMonitorByteCount(state.bytes) + "）",
                enabled = canClear) { model.clear(false) },
            ListPageMenuOption("keep", "仅清空非握手数据（" + formatMonitorByteCount(state.nonHandshakeBytes) + "）",
                enabled = canClear) { model.clear(true) },
        ))
        WorldToolbarButton(ListToolbarAction.REFRESH, idle, model::refresh)
        IconButton(onClick = { if (navigator.current() is Route.PcapParser) navigator.push(Route.PcapPasswords) }) {
            Icon(Icons.Rounded.Key, "密码管理", tint = MiuixTheme.colorScheme.onSurface)
        }
    }, refreshing = false, refresh = model::refresh) { modifier, padding ->
        // 单独显示任务，避免在已经滚到列表中部时看不到文件进度。
        val task = progress
        if (task != null) {
            LazyColumn(modifier, contentPadding = padding) { item { PcapProgressCard(task) } }
        } else {
            LazyColumn(modifier, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(errors) { message -> BasicComponent(title = "解析提示", summary = message) }
                if (state.packets > 0) item {
                    BasicComponent(title = "已载入" + state.packets + "个包，" + formatMonitorByteCount(state.bytes),
                        summary = state.points.size.toString() + "个接入点，" + state.records + "条通信记录")
                }
                if (state.disconnections > 0) item {
                    BasicComponent(title = "断开连接记录", onClick = { eventsOpen = true })
                }
                if (groups.isEmpty()) item { WorldEmptyContent(Modifier.fillParentMaxSize()) }
                items(groups, key = { it.ssid }) { group ->
                    val points = group.points(byBssid)
                    WifiGroupCard(group, assessments = points.mapNotNull { assessments[it.bssid.lowercase()] },
                        handshakeDeviceCount = points.sumOf { it.handshakeDeviceCount },
                        discoveredHiddenNameCount = points.count { group.ssid.isEmpty() && !it.ssid.isNullOrBlank() },
                        monitorMode = true, onClick = { selected = group; detailOpen = true }, onConnect = {})
                }
            }
        }
    }

    selected?.let { initial ->
        val group = groups.firstOrNull { it.ssid == initial.ssid } ?: initial
        val points = remember(group, byBssid) { group.points(byBssid) }
        val details = loadPcapDetails(state, group.ssid) {
            points.map { point ->
                point.asAccessPoint().copy(devices = model.devices(state.session, point.bssid))
            }
        }
        if (details?.isSuccess == true) {
            WifiDetailSheet(show = detailOpen, group = group, deviceAssessments = assessments,
                onDismiss = { detailOpen = false }, onDismissFinished = { selected = null },
                capturedAccessPoints = details.getOrThrow(), onOpenCommunication = openCommunication,
                deviceDetailContent = { ap, device ->
                    val records = loadPcapDetails(state, ap.bssid to device.mac) {
                        model.handshakes(state.session, ap.bssid, device.mac)
                    }
                    if (records?.isSuccess == true) {
                        MonitorDeviceDetailSheet(ap, device.copy(handshakes = records.getOrThrow()),
                            savedNetworks = emptyList(), handshakeTest = MonitorHandshakeTestUiState(),
                            onClearHandshakeTestResult = {}, onDismiss = { detailOpen = false },
                            onExport = null, onTestHandshake = null, onExportHandshake = null,
                            onSaveHc22000 = { _, _ -> }, renderSheet = false, onOpenCommunication = openCommunication)
                    } else PcapDetailStatus(records)
                })
        } else {
            SingleOverlayBottomSheet(show = detailOpen, title = group.displaySsid,
                onDismissRequest = { detailOpen = false; selected = null }) { PcapDetailStatus(details) }
        }
    }
    if (eventsOpen) SingleOverlayBottomSheet(show = true, title = "断开连接记录", onDismissRequest = { eventsOpen = false }) {
        val records = loadPcapDetails(state, "events") {
            model.disconnections(state.session).sortedByDescending { it.timestampUnixMillis }
        }
        if (records?.isSuccess == true) {
            LazyColumn {
                items(records.getOrThrow()) { event ->
                    val type = if (event.type == MonitorDisconnectionType.DEAUTHENTICATION) "解除认证" else "解除关联"
                    BasicComponent(title = type + "，" + formatHandshakeStartTime(event.timestampUnixMillis),
                        summary = event.bssid + "，" + event.deviceMac + (event.reasonCode?.let { "，原因码$it" } ?: ""))
                }
            }
        } else PcapDetailStatus(records)
    }
}

private fun MergedWifiGroup.points(byBssid: Map<String, MonitorAccessPointSummary>) =
    networks.mapNotNull { byBssid[it.BSSID?.lowercase()] }

@Composable
private fun <T> loadPcapDetails(state: PcapOverview, id: Any, read: suspend () -> T): Result<T>? {
    var result by remember(state.session, state.revision, id) { mutableStateOf<Result<T>?>(null) }
    LaunchedEffect(state.session, state.revision, id) {
        result = try {
            Result.success(withContext(Dispatchers.IO) { read() })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
    }
    return result
}

@Composable
private fun PcapDetailStatus(result: Result<*>?) {
    if (result == null) BasicComponent(title = "正在读取详情")
    else BasicComponent(title = "读取详情失败", summary = result.exceptionOrNull()?.message)
}

@Composable
internal fun PcapProgressCard(task: PcapProgress) {
    val colors = MiuixTheme.colorScheme
    val styles = MiuixTheme.textStyles
    val fileFraction = task.size?.takeIf { it > 0 }?.let { (task.bytes.toDouble() / it).coerceIn(0.0, 1.0) }
    val fraction = fileFraction ?: task.mergedPoints?.takeIf { task.points > 0 }?.let {
        (it.toDouble() / task.points).coerceIn(0.0, 1.0)
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(task.stage, style = styles.body1)
            if (task.total > 0) {
                Text("文件" + task.number + "/" + task.total + "，" + task.file, style = styles.body2,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), progress = fraction?.toFloat())
            if (task.total > 0) {
                val total = if (fileFraction != null) {
                    " / " + formatMonitorByteCount(task.size) + "，" + (fileFraction * 100).toInt() + "%"
                } else "，文件大小未知"
                Text("已读取" + formatMonitorByteCount(task.bytes) + total,
                    style = styles.footnote1, color = colors.onSurfaceVariantSummary)
            }
            if (task.total > 0 || task.batchPackets > 0) {
                val current = if (task.total > 0) "当前文件" + task.packets + "个包，" else ""
                Text(current + "本批共" + task.batchPackets + "个包", style = styles.footnote1,
                    color = colors.onSurfaceVariantSummary)
            }
            if (task.total > 0 || task.points > 0 || task.records > 0 || task.indexed != null) {
                val index = task.indexed?.let { "，已索引" + it + "条可见记录" }.orEmpty()
                val merged = task.mergedPoints?.let { "已合并" + it + "/" }.orEmpty()
                Text(merged + task.points + "个接入点，" + task.records + "条解析记录" + index,
                    style = styles.footnote1, color = colors.onSurfaceVariantSummary)
            }
        }
    }
}
