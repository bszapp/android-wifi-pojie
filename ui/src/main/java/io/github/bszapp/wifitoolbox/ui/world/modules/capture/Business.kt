package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorHandshakeTestOutcome
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.ui.Alignment
import io.github.bszapp.wifitoolbox.ui.world.ListPageMenuOption
import io.github.bszapp.wifitoolbox.ui.world.ListToolbarAction
import top.yukonga.miuix.kmp.basic.FloatingActionButton
import top.yukonga.miuix.kmp.basic.Icon
import io.github.bszapp.wifitoolbox.ui.model.MergedWifiGroup
import io.github.bszapp.wifitoolbox.ui.model.WifiDeviceRiskCatalog
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiGroupCard
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiDetailSheet
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureParserOptions
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.WorldCaptureState
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import androidx.compose.ui.platform.LocalContext
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.ui.component.RandomMacButton
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import top.yukonga.miuix.kmp.basic.TabRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiConfigPatch
import kotlin.math.roundToInt
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.recipes
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.RadioButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarDuration
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListContent
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListPageActions
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListPageState
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.contract.wifilist.UnderlyingScanData
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.ui.world.WorldEmptyContent
import io.github.bszapp.wifitoolbox.ui.world.WorldFeatureLayout
import io.github.bszapp.wifitoolbox.ui.world.WorldToolbarButton
import io.github.bszapp.wifitoolbox.ui.world.WorldToolbarMenu
import io.github.bszapp.wifitoolbox.ui.world.asScanResult
import io.github.bszapp.wifitoolbox.ui.world.rememberWorldCommands
import io.github.bszapp.wifitoolbox.ui.world.title

@Composable
internal fun WorldCapturePanel(
    controller: IWorldController,
    world: WorldSnapshot,
    module: WorldModule,
    navigation: @Composable () -> Unit,
    bottom: Dp,
    active: Boolean,
) {
    val commands = rememberWorldCommands()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val client = remember(controller, module.id, context.applicationContext) {
        CaptureClient(controller, module.id, context.applicationContext)
    }
    var capture by remember(client) { mutableStateOf<WorldCaptureState?>(null) }
    val stateMutex = remember(client) { Mutex() }
    suspend fun refreshState(): WorldCaptureState = stateMutex.withLock {
        client.state().also { capture = it }
    }
    var accessPoints by remember(module.id) { mutableStateOf(emptyList<io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorAccessPointSummary>()) }
    var nonHandshakeBytes by remember(module.id) { mutableStateOf(0L) }
    var savedConfigurations by remember(module.id) {
        mutableStateOf(emptyList<android.net.wifi.WifiConfiguration>())
    }
    var riskCatalog by remember { mutableStateOf<WifiDeviceRiskCatalog?>(null) }
    var handshakeTest by remember(module.id) { mutableStateOf(MonitorHandshakeTestUiState()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context.applicationContext) {
        riskCatalog = withContext(Dispatchers.IO) { WifiDeviceRiskCatalog(context.assets) }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.tcpdump.pcap")) { uri ->
        if (uri != null) commands.run { client.export(uri) }
    }
    var hc22000Target by rememberSaveable { mutableStateOf<Array<String>?>(null) }
    val hc22000Saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val target = hc22000Target
        hc22000Target = null
        if (uri != null && target != null) commands.run {
            client.saveHc22000(target[0], uri)
        }
    }
    LaunchedEffect(module.id, active, controller) {
        if (!active) return@LaunchedEffect
        controller.moduleChanges
            .filter { it.moduleId == module.id }
            .onStart { emit(io.github.bszapp.wifitoolbox.contract.world.WorldModuleChange(module.id, -1L)) }
            .conflate()
            .collect {
            try {
                val state = refreshState()
                accessPoints = client.accessPoints(state.communicationSession)
                nonHandshakeBytes = if (state.communicationSession == 0L) 0L else runCatching {
                    client.nonHandshakeBytes()
                }.getOrDefault(0L)
                error = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "读取录制状态失败"
            }
        }
    }
    // 只在扫描尚未结束时补读状态。即使结束通知与页面切换重叠，也能退出刷新状态。
    LaunchedEffect(client, active, capture?.scanning) {
        if (!active) return@LaunchedEffect
        while (capture?.scanning == true) {
            delay(850)
            try {
                refreshState()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "读取监听扫描状态失败"
            }
        }
    }
    LaunchedEffect(module.id, active) {
        if (!active) return@LaunchedEffect
        try {
            savedConfigurations = client.savedNetworks()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "读取已保存网络失败"
        }
    }
    var exportTarget by rememberSaveable { mutableStateOf<Array<String>?>(null) }
    val exportSelection = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.tcpdump.pcap")) { uri ->
        val target = exportTarget
        exportTarget = null
        if (uri != null && target != null) commands.run {
            client.exportSelection(target[0], target[1], target[2], target[3], target.drop(4), uri)
        }
    }
    fun exportFrames(bssid: String, device: String, handshake: String = "", event: String = "", subtypes: Set<String> = emptySet()) {
        exportTarget = (listOf(bssid, device, handshake, event) + subtypes).toTypedArray()
        exportSelection.launch("监听-${module.id}-${device.replace(":", "")}.pcap")
    }
    val current = capture
    var requestedOptions by remember(client) { mutableStateOf<CaptureParserOptions?>(null) }
    val parserOptions = requestedOptions ?: current?.parserOptions
    val parserBacklog = if (parserOptions?.frameTypes == current?.parserOptions?.frameTypes)
        current?.backlogBytes ?: 0L else 0L
    fun configureParser(options: CaptureParserOptions) {
        requestedOptions = options
        commands.runTaskCommand {
            stateMutex.withLock {
                if (requestedOptions != options) return@withLock
                try {
                    capture = client.configure(options)
                } finally {
                    if (requestedOptions == options) requestedOptions = null
                }
            }
        }
    }
    val navigator = io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator.current
    var frequencySource by remember { mutableStateOf<String?>(null) }
    var selectSource by remember { mutableStateOf(false) }
    fun channels(source: String) = commands.run {
        controller.action(module.id, io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorChannelsAction, value = source)
        refreshState()
        frequencySource = source
    }
    val sources = current?.sources.orEmpty()
    val refresh: () -> Unit = {
        if (sources.isNotEmpty() && current?.scanning != true) commands.run {
            controller.action(module.id, io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorScanAction)
            refreshState()
        }
    }
    val overviewPoints = remember(accessPoints) { accessPoints.map { it.asAccessPoint() } }
    val assessments = remember(current?.networks, accessPoints, riskCatalog) {
        val catalog = riskCatalog
        if (catalog == null) emptyMap() else buildMap {
            for (point in accessPoints) {
                put(point.bssid.lowercase(), catalog.assess(point.bssid))
            }
            for (network in current?.networks.orEmpty()) {
                put(network.bssid.lowercase(), catalog.assess(network.bssid, network.wps))
            }
        }
    }
    val groups = remember(current?.networks, overviewPoints, savedConfigurations) {
        MergedWifiGroup.buildFrom(current?.networks.orEmpty().map(WorldNetwork::asScanResult),
            savedConfigurations, null, overviewPoints)
    }
    var detail by remember { mutableStateOf<MergedWifiGroup?>(null) }
    var detailOpen by remember { mutableStateOf(false) }
    var disconnections by remember { mutableStateOf(false) }
    var showInjection by rememberSaveable { mutableStateOf(false) }
    var detailPoints by remember(module.id) { mutableStateOf(emptyList<io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorAccessPoint>()) }
    var disconnectionRecords by remember(module.id) { mutableStateOf(emptyList<io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorDisconnectionRecord>()) }
    val latestCapture by androidx.compose.runtime.rememberUpdatedState(capture)
    val latestAccessPoints by androidx.compose.runtime.rememberUpdatedState(accessPoints)
    val latestDetail by androidx.compose.runtime.rememberUpdatedState(detail)
    LaunchedEffect(detailOpen, detail?.ssid, module.id, controller) {
        if (!detailOpen) {
            detailPoints = emptyList()
            return@LaunchedEffect
        }
        controller.moduleChanges
            .filter { it.moduleId == module.id }
            .onStart { emit(io.github.bszapp.wifitoolbox.contract.world.WorldModuleChange(module.id, -1L)) }
            .conflate()
            .collect {
                val state = latestCapture ?: return@collect
                val group = latestDetail ?: return@collect
                val bssids = group.networks.mapNotNull { it.BSSID?.lowercase() }.toSet()
                val summaries = latestAccessPoints.filter {
                    it.bssid.lowercase() in bssids || it.ssid.orEmpty() == group.ssid
                }
                detailPoints = summaries.map { summary ->
                    summary.asAccessPoint().copy(devices = client.devices(state.communicationSession, summary.bssid))
                }
            }
    }
    LaunchedEffect(disconnections, module.id, controller) {
        if (!disconnections) {
            disconnectionRecords = emptyList()
            return@LaunchedEffect
        }
        controller.moduleChanges
            .filter { it.moduleId == module.id }
            .onStart { emit(io.github.bszapp.wifitoolbox.contract.world.WorldModuleChange(module.id, -1L)) }
            .conflate()
            .collect {
                disconnectionRecords = client.disconnections(latestCapture?.communicationSession ?: 0L)
            }
    }
    val openCommunication: (String, String) -> Unit = { bssid, device ->
        navigator.push(Route.Capture(bssid, device, module.id))
    }
    fun testHandshake(device: io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorDevice, id: String, password: String) {
        val record = device.handshakes.firstOrNull { it.id == id }
            ?: return commands.report(IllegalArgumentException("找不到指定的握手记录"))
        val requestId = UUID.randomUUID().toString()
        handshakeTest = MonitorHandshakeTestUiState(requestId = requestId)
        scope.launch {
            try {
                val outcome = client.testHandshake(record, password)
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
    WorldFeatureLayout(module.title(), bottom, navigation, actions = {
        WorldToolbarButton(ListToolbarAction.DEAUTH, true) { showInjection = true }
        WorldToolbarButton(ListToolbarAction.CAPTURE, current != null) {
            navigator.push(Route.Capture(module = module.id))
        }
        CaptureParserMenu(parserOptions, parserBacklog,
            ListPageMenuOption("export", ListToolbarAction.EXPORT.description, enabled = (current?.bytes ?: 0L) > 0L) {
                export.launch("监听-${module.id}.pcap")
            }, ::configureParser)

        WorldToolbarMenu(ListToolbarAction.CLEAR.icon, "清理抓取数据", listOf(
            ListPageMenuOption("all", "清空抓取数据（${formatMonitorByteCount(current?.bytes ?: 0L)}）",
                enabled = (current?.bytes ?: 0) > 0) { commands.run {
                    controller.action(module.id, io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearCaptureAction)
                    refreshState()
                } },
            ListPageMenuOption("keep", "仅清空非握手数据（${formatMonitorByteCount(nonHandshakeBytes)}）",
                enabled = (current?.bytes ?: 0) > 0) { commands.run {
                    controller.action(module.id, io.github.bszapp.wifitoolbox.contract.world.modules.capture.ClearNonHandshakeAction)
                    refreshState()
                } },
        ))
        WorldToolbarButton(ListToolbarAction.REFRESH, sources.isNotEmpty() && !commands.busy, refresh)
    }, refreshing = current?.scanning == true, refresh = refresh, floating = {
        Box(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottom + 16.dp)) {
            FloatingActionButton(onClick = {
                if (current != null) commands.run {
                    controller.action(module.id, if (current.recording) io.github.bszapp.wifitoolbox.contract.world.modules.capture.StopRecordingAction else io.github.bszapp.wifitoolbox.contract.world.modules.capture.RecordAction)
                    refreshState()
                }
            }) {
                Icon(if (current?.recording == true) Icons.Outlined.StopCircle else Icons.Rounded.RocketLaunch,
                    if (current?.recording == true) "停止持续抓取" else "持续抓取", tint = MiuixTheme.colorScheme.onPrimary)
            }
        }
        Box(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottom + 92.dp)) {
            FloatingActionButton(onClick = { if (sources.size == 1) channels(sources.single()) else selectSource = true }) {
                Icon(Icons.Rounded.Tune, "设置监听频率", tint = MiuixTheme.colorScheme.onPrimary)
            }
        }
    }) { modifier, padding ->
        LazyColumn(modifier, contentPadding = PaddingValues(start = 12.dp, end = 12.dp,
            top = padding.calculateTopPadding(), bottom = bottom + 160.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (parserOptions != null) parserBacklogWarning(parserOptions, parserBacklog, ::configureParser)
            current?.errors?.forEach { (source, reason) -> item { BasicComponent(title = source, summary = reason) } }
            error?.let { item { BasicComponent(title = "读取失败", summary = it) } }
            if (module.status != ModuleStatus.WORKING || current?.recording == true) item {
                val recording = current?.recording == true
                BasicComponent(
                    title = if (recording) "录制中" else module.status.label,
                    summary = listOfNotNull(
                        world.errors[module.id],
                        current?.takeIf { recording }?.let { formatMonitorByteCount(it.bytes) },
                    ).joinToString("，").ifBlank { null },
                )
            }
            if ((current?.disconnectionCount ?: 0) > 0) item {
                BasicComponent(title = "断开连接记录", onClick = { disconnections = true })
            }
            if (groups.isEmpty()) item { WorldEmptyContent(Modifier.fillParentMaxSize()) }
            items(groups, key = { it.ssid }) { group ->
                val networks = accessPoints.filter { ap -> group.networks.any { it.BSSID.equals(ap.bssid, true) } }
                WifiGroupCard(group, assessments = group.networks.mapNotNull { assessments[it.BSSID?.lowercase()] },
                    handshakeDeviceCount = networks.sumOf { it.handshakeDeviceCount },
                    discoveredHiddenNameCount = networks.count { group.ssid.isEmpty() && !it.ssid.isNullOrBlank() },
                    monitorMode = true, onClick = { detail = group; detailOpen = true }, onConnect = {})
            }
        }
    }
    detail?.let { initial ->
        val group = groups.firstOrNull { it.ssid == initial.ssid } ?: initial
        WifiDetailSheet(show = detailOpen, group = group, deviceAssessments = assessments, captureMode = true,
            onDismiss = { detailOpen = false }, onDismissFinished = { detail = null },
            capturedAccessPoints = detailPoints,
            onOpenCommunication = openCommunication, deviceDetailContent = { ap, device ->
                var liveRecords by remember(ap.bssid, device.mac, current?.communicationSession) { mutableStateOf(device.handshakes) }
                LaunchedEffect(ap.bssid, device.mac, controller, current?.communicationSession) {
                    controller.moduleChanges
                        .filter { it.moduleId == module.id }
                        .onStart { emit(io.github.bszapp.wifitoolbox.contract.world.WorldModuleChange(module.id, -1L)) }
                        .conflate()
                        .collect {
                            liveRecords = client.handshakes(
                                current?.communicationSession ?: 0L,
                                ap.bssid,
                                device.mac,
                            )
                        }
                }
                val liveDevice = device.copy(handshakes = liveRecords)
                MonitorDeviceDetailSheet(ap, liveDevice, savedNetworks = savedConfigurations, handshakeTest = handshakeTest,
                    onClearHandshakeTestResult = { handshakeTest = MonitorHandshakeTestUiState() },
                    onDismiss = { detailOpen = false },
                    onExport = { exportFrames(ap.bssid, device.mac, subtypes = it) },
                    onTestHandshake = { id, password -> testHandshake(liveDevice, id, password) },
                    onExportHandshake = { exportFrames(ap.bssid, device.mac, handshake = it) },
                    onSaveHc22000 = { content, name -> hc22000Target = arrayOf(content, name); hc22000Saver.launch(name) },
                    renderSheet = false, onOpenCommunication = openCommunication)
            })
    }
    if (selectSource) SingleOverlayBottomSheet(show = true, title = "选择监听输入", onDismissRequest = { selectSource = false }) {
        LazyColumn {
            if (sources.isEmpty()) item { BasicComponent(title = "没有有效监听输入") }
            items(sources) { source -> BasicComponent(title = source, summary = current?.errors?.get(source), onClick = {
                selectSource = false
                channels(source)
            }) }
        }
    }
    if (disconnections) SingleOverlayBottomSheet(show = true, title = "断开连接记录", onDismissRequest = { disconnections = false }) {
        LazyColumn {
            items(disconnectionRecords) { event ->
                BasicComponent(title = if (event.type.name == "DEAUTHENTICATION") "解除认证" else "解除关联",
                    summary = event.bssid + "，" + event.deviceMac + (event.reasonCode?.let { "，原因码$it" } ?: ""),
                    onClick = { exportFrames(event.bssid, event.deviceMac, event = event.id) })
            }
        }
    }
    MonitorCaptureClearSheet(current?.clearProgress) { id ->
        commands.run { controller.action(module.id, io.github.bszapp.wifitoolbox.contract.world.modules.capture.InterruptClearAction, id.toString()) }
    }
    MonitorInjectionSheet(
        show = showInjection,
        onDismiss = { showInjection = false },
        client = client,
        scanResults = current?.networks.orEmpty(),
        accessPoints = accessPoints,
        communicationSession = current?.communicationSession ?: 0L,
    )
    frequencySource?.let { source ->
        val scanRows = remember(current?.networks) { current?.networks.orEmpty().map(WorldNetwork::asScanResult) }
        MonitorCaptureSheet(
            show = true, channels = current?.channels?.get(source).orEmpty(), scanResults = scanRows,
            frequencyMhz = current?.frequencies?.get(source) ?: 0, configuredFrequencyMhz = current?.frequencies?.get(source) ?: 0,
            hopping = source in current?.hopping.orEmpty(), capturing = source in current?.activeSources.orEmpty(),
            enabled = !commands.busy && source in current?.sources.orEmpty(), onDismiss = { frequencySource = null },
            onChange = { mhz, hop -> commands.run {
                val action = if (hop || mhz == 0) io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorHopAction else io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorFrequencyAction
                controller.action(module.id, action, if (action == io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorHopAction) hop.toString() else mhz.toString(), source)
                refreshState()
            } },
        )
    }
    commands.FailureDialog()
}


