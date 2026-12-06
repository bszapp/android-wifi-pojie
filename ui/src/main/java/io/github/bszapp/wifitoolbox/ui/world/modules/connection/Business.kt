package io.github.bszapp.wifitoolbox.ui.world.modules.connection

import io.github.bszapp.wifitoolbox.contract.wifilist.createScanResultCompat
import io.github.bszapp.wifitoolbox.contract.wifilist.supportsWps
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeTestOutcome
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.ConnectWifiTaskSheet
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.ConnectWifiSheetSubmission
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.ConnectWifiSheetContent
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WpsPbcInputSheet
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WpsPbcTaskSheet
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WpsPinInputSheet
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WpsPinTaskSheet
import io.github.bszapp.wifitoolbox.contract.task.TaskExecutionState
import io.github.bszapp.wifitoolbox.contract.task.TaskLogEntry
import io.github.bszapp.wifitoolbox.contract.task.TaskLogState
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionTrackedTask
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcTaskInput
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcTaskPayload
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcTaskProgress
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinTaskInput
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinTaskPayload
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinTaskProgress
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import io.github.bszapp.wifitoolbox.ui.model.MonitorHandshakeTestUiState
import io.github.bszapp.wifitoolbox.ui.model.WpsPinFormState
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.MonitorDeviceDetailSheet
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
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.formatMonitorByteCount
import androidx.compose.ui.platform.LocalContext
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.RunningTaskCard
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
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WorldSavedNetwork
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionTaskSlot
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsTaskSlot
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
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WorldConnectionStart
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WorldWpsStart
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.RadioButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarDuration
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.window.WindowDialog
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListContent
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListPageActions
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListPageState
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.contract.wifilist.UnderlyingScanData
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.contract.task.*
import io.github.bszapp.wifitoolbox.ui.world.ModuleTaskPanel
import io.github.bszapp.wifitoolbox.ui.world.WorldFeatureLayout
import io.github.bszapp.wifitoolbox.ui.world.WorldEmptyContent
import io.github.bszapp.wifitoolbox.ui.world.WorldToolbarButton
import io.github.bszapp.wifitoolbox.ui.world.WorldToolbarMenu
import io.github.bszapp.wifitoolbox.ui.world.asScanResult
import io.github.bszapp.wifitoolbox.ui.world.moduleTaskItems
import io.github.bszapp.wifitoolbox.ui.world.rememberModuleTasks
import io.github.bszapp.wifitoolbox.ui.world.rememberWorldCommands
import io.github.bszapp.wifitoolbox.ui.world.title

@Composable
internal fun WorldFunctionPanel(
    controller: IWorldController,
    world: WorldSnapshot,
    module: WorldModule,
    navigation: @Composable () -> Unit,
    bottom: Dp,
    active: Boolean,
    qr: WifiQrNetwork?,
    consumeQr: () -> Unit,
    onScanQr: () -> Unit,
) {
    val commands = rememberWorldCommands()
    val client = remember(controller, world.worldId, module.id) {
        ConnectionClient(controller, world.worldId, module.id)
    }
    val inputs = world.wires.filter { it.to.moduleId == module.id }
    val hasScan = module.recipe != null
    val canConnect = hasScan && module.recipe == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionConnectRecipe
    var scan by remember { mutableStateOf<WorldScan?>(null) }
    var managedInputs by remember { mutableStateOf(emptyList<WorldManagedInputState>()) }
    var systemWifiEnabled by remember { mutableStateOf<Boolean?>(null) }
    var scanError by remember { mutableStateOf<String?>(null) }
    val taskPanel = rememberModuleTasks(client, active)
    var form by remember { mutableStateOf<ConnectWifiSheetContent?>(null) }
    var localMac by remember(form) { mutableStateOf("") }
    var deviceName by remember(form) { mutableStateOf("") }
    val connectionInputs = managedInputs.filter { it.available }
    val wpsInputs = managedInputs.filter { it.available && it.supportsWps }
    val controls = buildSet {
        if (connectionInputs.isNotEmpty()) {
            add(io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectAction)
            add(io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectReplaceAction)
            add(io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectSavedAction)
            add(io.github.bszapp.wifitoolbox.contract.world.modules.connection.DisconnectAction)
        }
        if (wpsInputs.isNotEmpty()) {
            add(io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction)
            add(io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcAction)
            add(io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsCancelAction)
        }
    }
    val canWps = module.kind == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind && module.recipe == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionConnectRecipe &&
        wpsInputs.isNotEmpty()
    var selectedConnectionInputId by remember(module.id) { mutableStateOf<Long?>(null) }
    var selectedWpsInputId by remember(module.id) { mutableStateOf<Long?>(null) }
    val selectedConnectionInput = connectionInputs.firstOrNull { it.inputId == selectedConnectionInputId }
    val selectedWpsInput = wpsInputs.firstOrNull { it.inputId == selectedWpsInputId }
    LaunchedEffect(connectionInputs.map { it.inputId }) {
        if (selectedConnectionInputId !in connectionInputs.map { it.inputId }) {
            selectedConnectionInputId = connectionInputs.firstOrNull()?.inputId
        }
    }
    LaunchedEffect(wpsInputs.map { it.inputId }) {
        if (selectedWpsInputId !in wpsInputs.map { it.inputId }) {
            selectedWpsInputId = wpsInputs.firstOrNull()?.inputId
        }
    }
    var showWpsPbcInput by remember { mutableStateOf(false) }
    var pinTarget by remember { mutableStateOf<WorldNetwork?>(null) }
    var manual by remember { mutableStateOf(false) }
    var replacement by remember { mutableStateOf<WorldConnectionStart?>(null) }
    var dismissedWpsTaskId by remember { mutableStateOf<Long?>(null) }
    var qrNetwork by remember { mutableStateOf<WifiQrNetwork?>(null) }
    LaunchedEffect(active, qr, canConnect) {
        if (active && qr != null && canConnect) {
            qrNetwork = qr
            consumeQr()
        }
    }
    var forget by remember { mutableStateOf<WorldSavedNetwork?>(null) }
    var editSaved by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<WorldSavedNetwork?>(null) }
    var manageSaved by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(emptyList<WorldSavedNetwork>()) }
    var savedError by remember { mutableStateOf<String?>(null) }
    val connectionTask = taskPanel.rows.firstOrNull { it.slot == ConnectionTaskSlot }
    val currentWpsTask = taskPanel.rows.firstOrNull { it.slot == WpsTaskSlot }
    LaunchedEffect(active, module.id, connectionTask?.id, connectionTask?.phase) {
        if (active && module.kind == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind) {
            try { saved = client.savedNetworks(); savedError = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { savedError = failure.message ?: "读取系统网络配置失败" }
        }
    }
    fun reloadSaved() = commands.run { saved = client.savedNetworks(); manageSaved = true }

    suspend fun readRoutedState() {
        scan = client.scan()
        managedInputs = client.managedInputs()
    }

    LaunchedEffect(world.worldId, module.id, inputs, active) {
        scanError = null
        if (!active) return@LaunchedEffect
        while (true) {
            try {
                readRoutedState()
                scanError = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                scanError = failure.message ?: "读取模块状态失败"
            }
            if (module.kind == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind) {
                runCatching { client.isSystemWifiEnabled() }
                    .onSuccess { systemWifiEnabled = it }
            }
            delay(850)
        }
    }
    fun action(command: WorldAction, arg: String = "", value: String = "") = commands.run {
        controller.action(world.worldId, module.id, command, arg, value)
        readRoutedState()
    }
    fun changeSystemWifi(enabled: Boolean) = commands.run {
        client.setSystemWifiEnabled(enabled)
        systemWifiEnabled = client.isSystemWifiEnabled()
        readRoutedState()
    }
    fun wpsOption(command: WorldAction, enabled: Boolean) = commands.runTaskCommand {
        controller.action(world.worldId, module.id, command, "", enabled.toString())
        taskPanel.refresh()
        readRoutedState()
    }
    suspend fun start(input: WorldConnectionStart) {
        val previousForm = form
        val previousPinTarget = pinTarget
        val previousPbc = showWpsPbcInput
        taskPanel.watchStart(ConnectionTaskSlot)
        form = null
        pinTarget = null
        showWpsPbcInput = false
        replacement = null
        try {
            client.start(input)
            taskPanel.refresh()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            taskPanel.refresh()
            if (taskPanel.waitingForStart()) {
                form = previousForm
                pinTarget = previousPinTarget
                showWpsPbcInput = previousPbc
            }
            throw error
        } finally {
            taskPanel.endStartWatch()
        }
    }
    suspend fun startWps(input: WorldWpsStart) {
        val previousPinTarget = pinTarget
        val previousPbc = showWpsPbcInput
        taskPanel.watchStart(WpsTaskSlot)
        pinTarget = null
        showWpsPbcInput = false
        try {
            client.startWps(input)
            taskPanel.refresh()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            taskPanel.refresh()
            if (taskPanel.waitingForStart()) {
                pinTarget = previousPinTarget
                showWpsPbcInput = previousPbc
            }
            throw error
        } finally {
            taskPanel.endStartWatch()
        }
    }
    fun chooseConnectionInput(ssid: String, append: Boolean = false) {
        val normalized = ssid.removeSurrounding("\"")
        val candidates = if (append) connectionInputs.filter {
            it.link?.ssid?.removeSurrounding("\"") != normalized
        } else connectionInputs
        selectedConnectionInputId = candidates.firstOrNull { it.link?.ssid.isNullOrBlank() }?.inputId
            ?: candidates.firstOrNull { it.link?.ssid?.removeSurrounding("\"") != normalized }?.inputId
            ?: candidates.firstOrNull()?.inputId
    }
    fun submit(input: WorldConnectionStart) = commands.run {
        val selected = connectionInputs.firstOrNull { it.inputId == input.managedInputId }
            ?: error("请选择可用的MANAGED输入")
        if (input.action in setOf(io.github.bszapp.wifitoolbox.contract.world.modules.connection.TestConnectionAction, io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectAction) &&
            client.savedNetworks().any { it.name == input.ssid }) {
            replacement = input
            form = null
        } else start(input)
    }
    fun submitWps(input: WorldWpsStart) = commands.run { startWps(input) }
    fun networkForm(name: String, password: String = "") = ConnectWifiSheetContent.Network(name,
        saved.any { it.name == name }, initialPassword = password, routed = true,
        savedIds = if (io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectSavedAction in controls) saved.filter { it.name == name }.map { it.id } else emptyList())
    fun savedForm(id: Int) {
        saved.find { it.id == id }?.let {
            chooseConnectionInput(it.name)
            form = ConnectWifiSheetContent.Configuration(id, it.name)
        }
    }
    val results = scan?.results.orEmpty().takeIf { hasScan }.orEmpty()
    val connectedInputs = managedInputs.filter { !it.link?.ssid.isNullOrBlank() }.takeIf { canConnect }.orEmpty()
    val connectedNames = connectedInputs.map { it.link?.ssid.orEmpty().removeSurrounding("\"") }.toSet()
    val groups = remember(results, saved, connectedInputs) {
        val configurations = saved.mapNotNull { it.configuration }
        val rows = MergedWifiGroup.buildFrom(results.map(WorldNetwork::asScanResult), configurations, null)
        val visible = rows.map { group ->
            val connection = connectedInputs.firstOrNull {
                it.link?.ssid?.removeSurrounding("\"") == group.ssid
            }
            group.copy(connectedByModule = connection != null, routedLink = connection?.link)
        }.toMutableList()
        connectedInputs.distinctBy { it.link?.ssid?.removeSurrounding("\"") }.forEach { connection ->
            val connectedName = connection.link?.ssid.orEmpty().removeSurrounding("\"")
            if (connectedName.isNotEmpty() && rows.none { it.ssid == connectedName }) {
                visible.add(MergedWifiGroup(connectedName, emptyList(),
                    saved.filter { it.name == connectedName }.mapNotNull { it.configuration },
                    null, null, true, connection.link))
            }
        }
        visible.sortedByDescending { it.isConnected }
    }
    val assets = LocalContext.current.assets
    var catalog by remember { mutableStateOf<WifiDeviceRiskCatalog?>(null) }
    LaunchedEffect(assets, results.isNotEmpty()) {
        if (results.isNotEmpty() && catalog == null) catalog = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            WifiDeviceRiskCatalog(assets)
        }
    }
    val assessments = remember(catalog, results) {
        catalog?.let { c -> results.associate { row -> row.bssid.lowercase() to c.assess(row.bssid, row.wps) } }.orEmpty()
    }
    var detail by remember { mutableStateOf<MergedWifiGroup?>(null) }
    var detailOpen by remember { mutableStateOf(false) }
    var detailConnectionInfo by remember { mutableStateOf(false) }
    var connectionDetails by remember { mutableStateOf(false) }
    val refresh: () -> Unit = {
        if (hasScan && !commands.busy) {
            commands.runScan {
                val failure = client.requestScan()
                readRoutedState()
                failure
            }
        }
    }
    WorldFeatureLayout(module.title(), bottom, navigation, actions = {
        if (module.kind == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind) {
            WorldToolbarButton(ListToolbarAction.QR, canConnect, onScanQr)
            val options = buildList {
                add(ListPageMenuOption("saved", "管理系统已保存网络", onSelect = ::reloadSaved))
                if (canConnect) {
                    add(ListPageMenuOption("manual", "手动连接网络") { manual = true })
                    add(ListPageMenuOption("state", "连接状态") { connectionDetails = true })
                    val enabled = systemWifiEnabled == true
                    add(ListPageMenuOption("wifi", if (enabled) "关闭WiFi" else "开启WiFi") {
                        changeSystemWifi(!enabled)
                    })
                    add(ListPageMenuOption("disconnect", "断开全部连接") { action(io.github.bszapp.wifitoolbox.contract.world.modules.connection.DisconnectAction) })
                }
            }
            WorldToolbarMenu(ListToolbarAction.MORE.icon, "更多", options)
        }
        if (canWps && io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcAction in controls) {
            WorldToolbarButton(ListToolbarAction.PBC, canWps && !commands.busy) {
                selectedWpsInputId = wpsInputs.firstOrNull()?.inputId
                showWpsPbcInput = true
            }
        }
        WorldToolbarButton(ListToolbarAction.REFRESH, hasScan && !commands.busy && scan?.scanning != true, refresh)
    }, refreshing = scan?.scanning == true, refresh = refresh,
        snackbarHostState = commands.snackbarHostState) { modifier, padding ->
        LazyColumn(modifier, contentPadding = padding, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            moduleTaskItems(taskPanel)
            if (canConnect && systemWifiEnabled == false && connectionInputs.isEmpty()) {
                item { io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiDisabledContent { changeSystemWifi(true) } }
                return@LazyColumn
            }
            if (module.status != ModuleStatus.WORKING) item {
                BasicComponent(title = module.status.label, summary = world.errors[module.id])
            }
            savedError?.let { item { BasicComponent(title = "读取配置失败", summary = it) } }
            scanError?.let { reason -> item { BasicComponent(title = "读取失败", summary = reason) } }
            if (groups.isEmpty()) item { WorldEmptyContent(Modifier.fillParentMaxSize()) }
            items(groups, key = { it.ssid }) { group ->
                val groupConnections = connectedInputs.filter {
                    it.link?.ssid?.removeSurrounding("\"") == group.ssid
                }
                WifiGroupCard(
                    group = group, assessments = group.networks.mapNotNull { assessments[it.BSSID.lowercase()] },
                    handshakeDeviceCount = 0, discoveredHiddenNameCount = 0,
                    monitorMode = !canConnect || group.ssid.isEmpty(),
                    onDisconnect = {
                        if (groupConnections.size == 1) {
                            action(io.github.bszapp.wifitoolbox.contract.world.modules.connection.DisconnectAction, value = groupConnections.single().inputId.toString())
                        } else {
                            detail = group
                            detailConnectionInfo = true
                            detailOpen = true
                        }
                    },
                    onAppendConnection = connectionInputs.firstOrNull {
                        it.link?.ssid?.removeSurrounding("\"") != group.ssid
                    }?.takeIf { group.ssid in connectedNames && taskPanel.rows.isEmpty() }?.let {
                        {
                            chooseConnectionInput(group.ssid, append = true)
                            form = networkForm(group.ssid)
                        }
                    },
                    onConnectSaved = if (canConnect && io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectSavedAction in controls) ::savedForm else null,
                    routedPin = true,
                    onManageConfig = { id ->
                        saved.firstOrNull { it.id == id }?.let { editing = it; editSaved = true }
                    },
                    onUpdateConfig = { id, patch -> commands.run {
                        client.changeSavedNetwork(id, patch)
                        saved = client.savedNetworks()
                    } },
                    allowWpsPin = canWps && io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction in controls &&
                        results.any { it.ssid == group.ssid && it.acceptsPin() },
                    onWpsPin = {
                        selectedWpsInputId = wpsInputs.firstOrNull()?.inputId
                        pinTarget = results.filter { row -> row.ssid == group.ssid && row.acceptsPin() }.maxByOrNull { it.level }
                    },
                    onClick = {
                        detail = group
                        detailConnectionInfo = false
                        detailOpen = true
                    },
                    onConnect = {
                        if (canConnect && !commands.busy) {
                            chooseConnectionInput(group.ssid)
                            form = networkForm(group.ssid)
                        }
                    },
                )
            }
        }
    }
    if (connectionDetails) WindowDialog(show = true, title = "连接状态",
        onDismissRequest = { connectionDetails = false }) {
        Column(Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (managedInputs.isEmpty()) Text("没有可用的MANAGED输入")
            managedInputs.forEach { input ->
                val connected = !input.link?.ssid.isNullOrBlank()
                val summary = buildList {
                    add(if (input.available) input.link?.state ?: if (connected) "已连接" else "未连接" else "当前不可用")
                    input.link?.ssid?.takeIf(String::isNotBlank)?.let { add("网络:" + it.removeSurrounding("\"")) }
                    input.link?.ipv4?.takeIf(String::isNotBlank)?.let { add("IP:" + it) }
                }.joinToString("\n")
                Card(Modifier.fillMaxWidth()) {
                    BasicComponent(title = input.displayName(), summary = summary,
                        endActions = if (connected) ({
                            TextButton("断开", { action(io.github.bszapp.wifitoolbox.contract.world.modules.connection.DisconnectAction, value = input.inputId.toString()) })
                        }) else null)
                }
            }
            TextButton("关闭", { connectionDetails = false }, Modifier.fillMaxWidth())
        }
    }
    detail?.let { group ->
        val currentGroup = groups.find { it.ssid == group.ssid } ?: group
        val groupConnections = connectedInputs.filter {
            it.link?.ssid?.removeSurrounding("\"") == currentGroup.ssid
        }
        WifiDetailSheet(
            show = detailOpen,
            group = currentGroup,
            deviceAssessments = assessments,
            managedConnections = groupConnections,
            openConnectionInfo = detailConnectionInfo,
            onDisconnectManagedConnection = { inputId ->
                action(io.github.bszapp.wifitoolbox.contract.world.modules.connection.DisconnectAction, value = inputId.toString())
            },
            onDismiss = { detailOpen = false },
            onDismissFinished = {
                detail = null
                detailConnectionInfo = false
            },
        )
    }
    if (manual) {
        var ssid by remember { mutableStateOf("") }
        var password by remember { mutableStateOf("") }
        WindowDialog(show = true, title = "手动连接网络", onDismissRequest = { manual = false }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextField(value = ssid, onValueChange = { ssid = it }, label = "网络名称")
                TextField(value = password, onValueChange = { password = it }, label = "WiFi密码",
                    visualTransformation = PasswordVisualTransformation())
                TextButton(text = "下一步", enabled = canConnect && ssid.isNotBlank() && !commands.busy, onClick = {
                    chooseConnectionInput(ssid)
                    form = networkForm(ssid, password)
                    manual = false
                })
            }
        }
    }
    replacement?.let { input ->
        val testing = input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.TestConnectionAction
        WindowDialog(show = true, title = if (testing) "移除同名配置并测试" else "覆盖已保存的网络配置",
            summary = if (testing) input.ssid + "的原配置将被移除，测试结束后清除临时配置。" else input.ssid,
            onDismissRequest = { replacement = null }) {
            TextButton(text = if (testing) "确认移除并测试" else "确认覆盖并连接", enabled = canConnect && !commands.busy,
                onClick = { commands.run { start(input.copy(action = if (testing) input.action else io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectReplaceAction, replaceExisting = true)) } })
        }
    }
    form?.let { content ->
        val name = when (content) {
            is ConnectWifiSheetContent.Configuration -> content.ssid
            is ConnectWifiSheetContent.Network -> content.ssid
            ConnectWifiSheetContent.Task -> ""
        }
        ConnectWifiTaskSheet(content = content, trackedTask = null, isSubmitting = commands.busy, dismissRequested = false,
            onSelectSaved = if (canConnect && io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectSavedAction in controls) ::savedForm else null,
            routedSource = ({ ManagedInputSelector(connectionInputs, selectedConnectionInputId) {
                selectedConnectionInputId = it
                localMac = ""
                deviceName = ""
            } }),
            routedAddress = if (selectedConnectionInput?.localMacSupported == true) ({
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    RoutedAddress(localMac) { localMac = it }
                    RoutedDeviceName(deviceName) { deviceName = it }
                }
            }) else null,
            routedSavesOnConnect = selectedConnectionInput != null,
            onSubmit = { submission ->
                val sourceId = selectedConnectionInputId
                val mac = if (selectedConnectionInput?.localMacSupported == true) localMac.trim() else ""
                val routedDeviceName = if (selectedConnectionInput?.localMacSupported == true) deviceName.trim() else ""
                when (submission) {
                    is ConnectWifiSheetSubmission.UseSavedNetwork -> submit(WorldConnectionStart(io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectSavedAction,
                        name, networkId = (content as ConnectWifiSheetContent.Configuration).networkId,
                        localMac = mac, deviceName = routedDeviceName, config = submission.config,
                        managedInputId = sourceId ?: error("请选择可用的MANAGED输入")))
                    is ConnectWifiSheetSubmission.TestConnectivity -> submit(WorldConnectionStart(io.github.bszapp.wifitoolbox.contract.world.modules.connection.TestConnectionAction,
                        name, credential = submission.password, localMac = mac, deviceName = routedDeviceName,
                        config = submission.config,
                        managedInputId = sourceId ?: error("请选择可用的MANAGED输入")))
                    is ConnectWifiSheetSubmission.SaveAndConnect -> submit(WorldConnectionStart(io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectAction,
                        name, credential = submission.password, localMac = mac, deviceName = routedDeviceName,
                        config = submission.config,
                        managedInputId = sourceId ?: error("请选择可用的MANAGED输入")))
                    is ConnectWifiSheetSubmission.SaveOnly -> commands.run {
                        client.saveNetwork(name, submission.password, -1)
                        saved = client.savedNetworks()
                        form = null
                    }
                    is ConnectWifiSheetSubmission.NetworkCardTest -> Unit
                }
            }, onStop = {}, onDismiss = { form = null })
    }
    if (pinTarget != null && selectedWpsInput != null) {
        val chosen = requireNotNull(pinTarget)
        var showPinInput by remember(chosen.bssid) { mutableStateOf(true) }
        WpsPinInputSheet(
            form = WpsPinFormState(chosen.ssid, submitting = commands.busy, visible = showPinInput),
            onStart = { pin, localMac, _ ->
                submitWps(WorldWpsStart(io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction, ssid = chosen.ssid,
                    pin = pin, localMac = localMac.trim(), managedInputId = requireNotNull(selectedWpsInputId)))
            },
            onDismiss = { showPinInput = false },
            onDismissFinished = { pinTarget = null },
            allowLocalMac = selectedWpsInput.localMacSupported,
            routedSource = ({ ManagedInputSelector(wpsInputs, selectedWpsInputId) {
                selectedWpsInputId = it
            } }),
        )
    }
    if (selectedWpsInput != null) {
        WpsPbcInputSheet(show = showWpsPbcInput, isStarting = commands.busy,
            allowLocalMac = selectedWpsInput.localMacSupported,
            routedSource = ({ ManagedInputSelector(wpsInputs, selectedWpsInputId) {
                selectedWpsInputId = it
            } }),
            onStart = { input ->
                submitWps(WorldWpsStart(io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcAction,
                    localMac = input.localMac.orEmpty(), continuousCapture = input.continuousCapture,
                    autoSaveToDevice = input.autoSaveToDevice, useIncompleteProtocol = input.useIncompleteProtocol,
                    ignoreRepeatedDevices = input.ignoreRepeatedDevices,
                    managedInputId = requireNotNull(selectedWpsInputId)))
            },
            onDismiss = { showWpsPbcInput = false })
    }
    val wpsTask = currentWpsTask?.takeIf { it.id != dismissedWpsTaskId }
    if (wpsTask?.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcAction) {
        WpsPbcTaskSheet(trackedTask = wpsTask.asWpsTrackedTask(), isStarting = false,
            onContinuousCaptureChange = { wpsOption(io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsCaptureContinuousAction, it) },
            onAutoSaveToDeviceChange = { wpsOption(io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsAutoSaveAction, it) },
            onUseIncompleteProtocolChange = { wpsOption(io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsIncompleteProtocolAction, it) },
            onIgnoreRepeatedDevicesChange = { wpsOption(io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsIgnoreRepeatedAction, it) },
            onStop = { commands.runTaskCommand {
                client.stop(wpsTask.id)
                taskPanel.refresh()
            } },
            onDismiss = { dismissedWpsTaskId = wpsTask.id })
    }
    if (wpsTask?.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction) {
        WpsPinTaskSheet(task = wpsTask.asWpsTrackedTask(),
            onStop = { commands.runTaskCommand {
                client.stop(wpsTask.id)
                taskPanel.refresh()
            } },
            onDismiss = { dismissedWpsTaskId = wpsTask.id },
            onConnect = { network ->
                chooseConnectionInput(network.ssid)
                form = networkForm(network.ssid, network.password)
            })
    }
    qrNetwork?.let { chosen ->
        LaunchedEffect(chosen) {
            chooseConnectionInput(chosen.ssid)
            form = networkForm(chosen.ssid, chosen.password)
            qrNetwork = null
        }
    }
    if (manageSaved) SingleOverlayBottomSheet(show = true, title = "系统已保存网络", onDismissRequest = { manageSaved = false }) {
        LazyColumn(contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            item { BasicComponent(title = "新增网络配置", onClick = { editing = null; editSaved = true }) }
            if (saved.isEmpty()) item { WorldEmptyContent(Modifier.fillParentMaxSize()) }
            items(saved, key = { it.id }) { entry ->
                val options = buildList {
                    if (canConnect && io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectSavedAction in controls) {
                        add(ListPageMenuOption("connect", "连接") {
                            savedForm(entry.id)
                            manageSaved = false
                        })
                    }
                    add(ListPageMenuOption("edit", "修改密码") { editing = entry; editSaved = true })
                    add(ListPageMenuOption("enable", "启用配置", selected = entry.enabled) { commands.run {
                        client.changeSavedNetwork(entry.id, WifiConfigPatch(enabled = !entry.enabled))
                        saved = client.savedNetworks()
                    } })
                    entry.autoJoin?.let { auto ->
                        add(ListPageMenuOption("auto", "自动连接", selected = auto) { commands.run {
                            client.changeSavedNetwork(entry.id, WifiConfigPatch(autoJoin = !auto))
                            saved = client.savedNetworks()
                        } })
                    }
                    add(ListPageMenuOption("remove", "移除配置") { forget = entry })
                }
                Card { BasicComponent(title = entry.name, summary = "已保存的配置#" + entry.id,
                    onClick = { editing = entry; editSaved = true },
                    endActions = { WorldToolbarMenu(ListToolbarAction.MORE.icon, "管理配置", options) }) }
            }
        }
    }
    if (editSaved) {
        var name by remember(editing) { mutableStateOf(editing?.name.orEmpty()) }
        var password by remember(editing) { mutableStateOf("") }
        WindowDialog(show = true, title = if (editing == null) "新增网络配置" else "修改网络配置",
            onDismissRequest = { editSaved = false }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (editing == null) TextField(value = name, onValueChange = { name = it }, label = "网络名称")
                else Text(text = name)
                TextField(value = password, onValueChange = { password = it }, label = "密码，开放网络留空",
                    visualTransformation = PasswordVisualTransformation())
                TextButton(text = if (editing == null) "保存" else "确认修改", enabled = !commands.busy && name.isNotBlank(),
                    onClick = { commands.run {
                        client.saveNetwork(name, password, editing?.id ?: -1)
                        saved = client.savedNetworks()
                        editSaved = false
                    } })
            }
        }
    }
    forget?.let { stored ->
        WindowDialog(show = true, title = "移除已保存网络", summary = stored.name, onDismissRequest = { forget = null }) {
            TextButton(text = "确认移除", modifier = Modifier.fillMaxWidth(), onClick = {
                commands.run {
                    client.forgetSavedNetwork(stored.id)
                    saved = client.savedNetworks()
                    forget = null
                }
            })
        }
    }
    taskPanel.Detail(commands)
    commands.FailureDialog()
}

private fun WorldNetwork.acceptsPin(): Boolean = asScanResult().supportsWps()

@Composable
private fun ManagedInputSelector(
    inputs: List<WorldManagedInputState>,
    selectedId: Long?,
    select: (Long) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("MANAGED输入源", style = MiuixTheme.textStyles.subtitle)
        Card(Modifier.fillMaxWidth()) {
            if (inputs.isEmpty()) BasicComponent(title = "没有可用的MANAGED输入", enabled = false)
            inputs.forEach { input ->
                val summary = buildList {
                    add(if (input.available) input.link?.state ?: "可用" else "当前不可用")
                    input.link?.ssid?.takeIf(String::isNotBlank)?.let {
                        add("已连接:" + it.removeSurrounding("\""))
                    }
                    if (input.supportsWps) add("支持WPS")
                }.joinToString("\n")
                BasicComponent(
                    title = input.displayName(),
                    summary = summary,
                    role = Role.RadioButton,
                    enabled = input.available,
                    onClick = { select(input.inputId) },
                    endActions = {
                        RadioButton(selected = input.inputId == selectedId, onClick = null,
                            enabled = input.available)
                    },
                )
            }
        }
    }
}

private fun WorldManagedInputState.displayName() = name

@Composable
private fun RoutedAddress(value: String, change: (String) -> Unit) {
    TextField(value = value, onValueChange = change, label = "本机MAC（留空沿用当前地址）", singleLine = true,
        modifier = Modifier.fillMaxWidth(), trailingIcon = { RandomMacButton(change) })
}

@Composable
private fun RoutedDeviceName(value: String, change: (String) -> Unit) {
    TextField(value = value, onValueChange = change, label = "设备名称（留空使用设备默认名称）", singleLine = true,
        modifier = Modifier.fillMaxWidth())
}

private fun WorldTaskState.asWpsTrackedTask(): ConnectionTrackedTask {
    val wps = detail as? io.github.bszapp.wifitoolbox.contract.world.modules.connection.WorldWpsState
        ?: error("WPS任务缺少状态")
    val inputName = wps.inputName.takeIf(String::isNotBlank)
        ?: error("WPS任务缺少MANAGED线路来源")
    val payload = if (action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction) {
        WpsPinTaskPayload(WpsPinTaskInput(wps.ssid, wps.pin,
            wps.localMac.takeIf(String::isNotBlank), inputName))
    } else {
        WpsPbcTaskPayload(WpsPbcTaskInput(
            continuousCapture = wps.continuousCapture,
            autoSaveToDevice = wps.autoSaveToDevice,
            useIncompleteProtocol = wps.useIncompleteProtocol,
            ignoreRepeatedDevices = wps.ignoreRepeatedDevices,
            interfaceName = inputName,
            localMac = wps.localMac.takeIf(String::isNotBlank),
        ))
    }
    val progress = if (action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction) {
        WpsPinTaskProgress(wps.targetMac.takeIf(String::isNotBlank), wps.networkCount,
            wps.handshake ?: io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress(
                io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeStage.PREPARING))
    } else {
        WpsPbcTaskProgress(wps.continuousCapture, wps.autoSaveToDevice,
            wps.useIncompleteProtocol, wps.ignoreRepeatedDevices, wps.networkCount, wps.handshake)
    }
    return ConnectionTrackedTask(
        snapshot = TaskSnapshot(
            taskId = id,
            request = TaskStartRequest(payload),
            state = if (phase == WorldTaskPhase.RUNNING) TaskExecutionState.RUNNING else TaskExecutionState.FINISHED,
            progress = progress,
        ),
        logs = TaskLogState(scopeTaskId = id, lineCount = events.size, latestId = events.size.toLong(),
            entries = events.mapIndexed { index, event ->
                TaskLogEntry(id, index.toLong() + 1, index.toLong() + 1, event.time, event.text)
            }),
        capturedNetworks = wps.networks,
    )
}


