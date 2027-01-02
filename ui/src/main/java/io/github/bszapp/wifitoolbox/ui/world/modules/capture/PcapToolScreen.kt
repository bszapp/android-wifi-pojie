package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorAccessPointSummary
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorDevice
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorDisconnectionType
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorHandshakeTestOutcome
import java.util.UUID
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
import io.github.bszapp.wifitoolbox.ui.world.rememberWorldCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton

@Composable
internal fun PcapToolScreen(model: PcapToolViewModel, onBack: () -> Unit) {
    val navigator = LocalNavigator.current
    val bottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    // 返回已提交时固定最后一帧，取消导入和释放文件都不会把退出动画切回空列表。
    val frame = model.closingFrame ?: PcapFrame(
        model.overview.collectAsStateWithLifecycle().value,
        model.busy.collectAsStateWithLifecycle().value,
        model.errors.collectAsStateWithLifecycle().value,
    )
    SideEffect { model.displayed(frame) }
    val (state, busy, errors) = frame
    val commands = rememberWorldCommands()
    commands.FailureDialog()
    val scope = rememberCoroutineScope()
    val savedNetworks by model.savedNetworks.collectAsStateWithLifecycle()
    var handshakeTest by remember(model) { mutableStateOf(MonitorHandshakeTestUiState()) }
    var exportTarget by rememberSaveable { mutableStateOf<Array<String>?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.tcpdump.pcap")) { uri ->
        val target = exportTarget
        exportTarget = null
        if (uri != null && target != null) commands.run {
            model.exportFrames(target[0].toLong(), target[1], target[2], target.drop(4), uri, target[3])
        }
    }
    var hc22000Target by rememberSaveable { mutableStateOf<Array<String>?>(null) }
    val hc22000Saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val target = hc22000Target
        hc22000Target = null
        if (uri != null && target != null) commands.run {
            model.reader.saveHc22000(target[0], uri)
        }
    }
    fun exportFrames(bssid: String, mac: String, handshake: String = "", subtypes: Set<String> = emptySet()) {
        exportTarget = (listOf(state.session.toString(), bssid, mac, handshake) + subtypes).toTypedArray()
        exporter.launch("设备-${mac.replace(":", "")}.pcap")
    }
    fun testHandshake(device: MonitorDevice, id: String, password: String) {
        val record = device.handshakes.firstOrNull { it.id == id }
            ?: return commands.report(IllegalArgumentException("找不到指定的握手记录"))
        val requestId = UUID.randomUUID().toString()
        handshakeTest = MonitorHandshakeTestUiState(requestId = requestId)
        scope.launch {
            try {
                val outcome = model.reader.testHandshake(record, password)
                if (handshakeTest.requestId == requestId) {
                    handshakeTest = MonitorHandshakeTestUiState(outcome = outcome)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (handshakeTest.requestId == requestId) {
                    handshakeTest = MonitorHandshakeTestUiState(outcome = MonitorHandshakeTestOutcome.FAILED)
                }
                commands.report(failure)
            }
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), model::importFiles)
    // 部分文档提供方把PCAP标记为通用二进制，具体格式按文件头判断。
    val openFiles = { importer.launch(arrayOf("*/*")) }
    val backlog by model.replayBytes.collectAsStateWithLifecycle()
    val idle = !busy
    val canClear = idle && (state.packets > 0 || state.deferredBytes > 0)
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
    LaunchedEffect(detailOpen, model) {
        if (!detailOpen) return@LaunchedEffect
        try {
            model.reader.savedNetworks()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            commands.report(failure)
        }
    }
    val openCommunication: (String, String) -> Unit = { bssid, mac ->
        navigator.push(Route.Capture(bssid, mac, module = null))
    }
    WorldFeatureLayout("PCAP解析器", bottom, navigation = { CaptureBackButton(onBack) }, actions = {
        WorldToolbarButton(ListToolbarAction.CAPTURE, state.session != 0L) {
            navigator.push(Route.Capture(module = null))
        }
        CaptureParserMenu(model.parserOptions, state.frameBytes, backlog, state.skippedBytes,
            ListPageMenuOption("append", "追加数据", enabled = idle, onSelect = openFiles),
            model::configure)
        WorldToolbarMenu(ListToolbarAction.CLEAR.icon, "清理抓取数据", listOf(
            ListPageMenuOption("all", "清空抓取数据（" + formatMonitorByteCount(state.bytes) + "）",
                enabled = canClear) { model.clear(false) },
            ListPageMenuOption("keep", "仅清空非握手数据（" + formatMonitorByteCount(state.nonHandshakeBytes) + "）",
                enabled = canClear) { model.clear(true) },
        ))
        WorldToolbarButton(ListToolbarAction.REFRESH, idle, model::refresh)
    }, refreshing = false, refresh = model::refresh) { modifier, padding ->
        LazyColumn(modifier, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            parserBacklogWarning(model.parserOptions, backlog, state.skippedBytes, model::configure)
            items(errors) { message -> BasicComponent(title = "解析提示", summary = message) }
            if (state.packets > 0) item {
                BasicComponent(title = "已载入" + state.packets + "个包，" + formatMonitorByteCount(state.bytes),
                    summary = state.points.size.toString() + "个接入点，" + state.records + "条通信记录")
            }
            if (state.disconnections > 0) item {
                BasicComponent(title = "断开连接记录", onClick = { eventsOpen = true })
            }
            if (groups.isEmpty() && !busy) item {
                if (state.packets == 0L) {
                    Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                        TextButton(text = "打开文件", onClick = openFiles,
                            colors = ButtonDefaults.textButtonColorsPrimary())
                    }
                } else {
                    WorldEmptyContent(Modifier.fillParentMaxSize())
                }
            }
            items(groups, key = { it.ssid }) { group ->
                val points = group.points(byBssid)
                WifiGroupCard(group, assessments = points.mapNotNull { assessments[it.bssid.lowercase()] },
                    handshakeDeviceCount = points.sumOf { it.handshakeDeviceCount },
                    discoveredHiddenNameCount = points.count { group.ssid.isEmpty() && !it.ssid.isNullOrBlank() },
                    monitorMode = true, onClick = { selected = group; detailOpen = true }, onConnect = {})
            }
        }
    }

    selected?.let { initial ->
        val group = groups.firstOrNull { it.ssid == initial.ssid } ?: initial
        val points = remember(group, byBssid) { group.points(byBssid) }
        val probeOnly = model.parserOptions.showProbeOnly
        val details = loadPcapDetails(state, listOf(group.ssid), probeOnly) {
            points.map { point ->
                point.asAccessPoint().copy(devices = model.devices(state.session, point.bssid))
            }
        }
        if (details?.isSuccess == true) {
            WifiDetailSheet(show = detailOpen, group = group, deviceAssessments = assessments, captureMode = true,
                onDismiss = { detailOpen = false }, onDismissFinished = { selected = null },
                capturedAccessPoints = details.getOrThrow(), onOpenCommunication = openCommunication,
                deviceDetailContent = { ap, device ->
                    val records = loadPcapDetails(state, ap.bssid to device.mac, probeOnly) {
                        model.handshakes(state.session, ap.bssid, device.mac)
                    }
                    if (records?.isSuccess == true) {
                        val liveDevice = device.copy(handshakes = records.getOrThrow())
                        MonitorDeviceDetailSheet(ap, liveDevice,
                            savedNetworks = savedNetworks, handshakeTest = handshakeTest,
                            onClearHandshakeTestResult = { handshakeTest = MonitorHandshakeTestUiState() },
                            onDismiss = { detailOpen = false },
                            onExport = { types -> exportFrames(ap.bssid, device.mac, subtypes = types) },
                            onTestHandshake = { id, password -> testHandshake(liveDevice, id, password) },
                            onExportHandshake = { exportFrames(ap.bssid, device.mac, handshake = it) },
                            onSaveHc22000 = { content, name -> hc22000Target = arrayOf(content, name); hc22000Saver.launch(name) },
                            renderSheet = false, onOpenCommunication = openCommunication)
                    } else PcapDetailStatus(records)
                })
        } else {
            SingleOverlayBottomSheet(show = detailOpen, title = group.displaySsid,
                onDismissRequest = { detailOpen = false; selected = null }) { PcapDetailStatus(details) }
        }
    }
    if (eventsOpen) SingleOverlayBottomSheet(show = true, title = "断开连接记录", onDismissRequest = { eventsOpen = false }) {
        val records = loadPcapDetails(state, "events", model.parserOptions.showProbeOnly) {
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
private fun <T> loadPcapDetails(state: PcapOverview, id: Any, probeOnly: Boolean, read: suspend () -> T): Result<T>? {
    var result by remember(state.session, probeOnly, id) { mutableStateOf<Result<T>?>(null) }
    val revision by rememberUpdatedState(when (id) {
        is Pair<*, *> -> state.handshakesVersion
        "events" -> state.disconnectionsVersion
        else -> state.devicesVersion
    })
    val latestRead by rememberUpdatedState(read)
    LaunchedEffect(state.session, probeOnly, id) {
        snapshotFlow { revision }.conflate().collect {
            result = try {
                Result.success(withContext(Dispatchers.IO) { latestRead() })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
    }
    return result
}

@Composable
private fun PcapDetailStatus(result: Result<*>?) {
    if (result == null) BasicComponent(title = "正在读取详情")
    else BasicComponent(title = "读取详情失败", summary = result.exceptionOrNull()?.message)
}
