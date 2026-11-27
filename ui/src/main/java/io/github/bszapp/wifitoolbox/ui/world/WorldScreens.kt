package io.github.bszapp.wifitoolbox.ui.world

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
import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.TaskRequestPayload
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import io.github.bszapp.wifitoolbox.contract.task.TrackedTaskState
import io.github.bszapp.wifitoolbox.contract.task.WpsPbcTaskInput
import io.github.bszapp.wifitoolbox.contract.task.WpsPinTaskInput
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
import io.github.bszapp.wifitoolbox.ui.screen.old.ListPageMenuOption
import io.github.bszapp.wifitoolbox.ui.screen.old.ListToolbarAction
import top.yukonga.miuix.kmp.basic.FloatingActionButton
import top.yukonga.miuix.kmp.basic.Icon
import io.github.bszapp.wifitoolbox.ui.model.MergedWifiGroup
import io.github.bszapp.wifitoolbox.ui.model.WifiDeviceRiskCatalog
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiGroupCard
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiDetailSheet
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import io.github.bszapp.wifitoolbox.contract.world.WorldCaptureState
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
import io.github.bszapp.wifitoolbox.contract.world.WorldSavedNetwork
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
import io.github.bszapp.wifitoolbox.contract.world.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.WorldScan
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
import io.github.bszapp.wifitoolbox.ui.model.PskSecurityAuditUiState
import io.github.bszapp.wifitoolbox.ui.model.NormalWifiSubmode
import io.github.bszapp.wifitoolbox.ui.psksecurityaudit.old.PskSecurityAuditSheets
import io.github.bszapp.wifitoolbox.ui.psksecurityaudit.old.WpsAuditSheets
import io.github.bszapp.wifitoolbox.ui.psksecurityaudit.old.PskSecurityAuditTaskSheet
import io.github.bszapp.wifitoolbox.ui.screen.old.AuditTaskFab
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListContent
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListPageActions
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListPageState
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.contract.wifilist.UnderlyingScanData
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.contract.task.*

@Composable
internal fun WorldRoutesScreen(controller: IWorldController, bottom: Dp) {
    val snapshot by controller.snapshot.collectAsStateWithLifecycle()
    val state = snapshot
    val commands = rememberWorldCommands()
    var focusAt by remember(state?.worldId) { mutableStateOf<Offset?>(null) }
    var addAt by remember(state?.worldId) { mutableStateOf<Offset?>(null) }
    var moduleId by remember(state?.worldId) { mutableStateOf<Long?>(null) }
    var wireId by remember(state?.worldId) { mutableStateOf<Long?>(null) }
    var targetInterface by remember(state?.worldId) { mutableStateOf<WorldModule?>(null) }

    Scaffold(topBar = { TopAppBar(title = "路由") }) { padding ->
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding(), bottom = bottom)) {
            if (state == null) {
                BasicComponent(title = "正在读取路由世界")
            } else key(state.worldId) {
                WorldRouteCanvas(
                    world = state, busy = commands.busy, focusAt = focusAt, onFocusHandled = { focusAt = null },
                    onAdd = { addAt = it }, onModule = { moduleId = it }, onWire = { wireId = it },
                    onConnect = { from, to -> commands.run { controller.wire(state.worldId, from, to) } },
                    onMove = { id, point -> commands.run { controller.move(state.worldId, id, point.x.roundToInt(), point.y.roundToInt()) } },
                )
            }
        }
    }
    val selected = state?.modules?.find { it.id == moduleId }
    if (state != null && selected != null) {
        WindowDialog(show = true, title = selected.title(), onDismissRequest = { moduleId = null }) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = selected.status.label)
                state.errors[selected.id]?.let { Text(text = it) }
                Text(text = "支持的配方", style = MiuixTheme.textStyles.headline1)
                selected.kind.recipes.forEach { recipe ->
                    val current = selected.recipe == recipe && selected.status == ModuleStatus.WORKING
                    WorldRecipeRow(recipe, current)
                }
                if (selected.id in state.lockedModules) Text(text = "持有分流锁")
                if (selected.kind == ModuleKind.SCANNER) {
                    TextButton(text = "扫描", enabled = !commands.busy && selected.recipe == WorldRecipe.SCAN, onClick = {
                        commands.run { controller.action(state.worldId, selected.id, WorldAction.SCAN) }
                    })
                }
                if (selected.kind == ModuleKind.INTERFACE) {
                    TextButton(text = "管理接口", onClick = { moduleId = null; targetInterface = selected })
                }
                if (selected.kind == ModuleKind.ANDROID) {
                    TextButton(text = "请求删除映射", enabled = !commands.busy, onClick = {
                        moduleId = null
                        commands.run { controller.remove(state.worldId, selected.id) }
                    })
                }
                if (!selected.kind.external) {
                    TextButton(text = "删除模块", enabled = !commands.busy, onClick = {
                        commands.run { controller.remove(state.worldId, selected.id); moduleId = null }
                    })
                }
            }
        }
    }
    val wire = state?.wires?.find { it.id == wireId }
    if (state != null && wire != null) {
        val from = state.modules.first { it.id == wire.from.moduleId }
        val to = state.modules.first { it.id == wire.to.moduleId }
        WindowDialog(show = true, title = wire.type?.label ?: "空类型", onDismissRequest = { wireId = null }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = "从" + from.title() + "到" + to.title())
                if (wire.readOnly) Text(text = "系统只读映射")
                else TextButton(text = "拔线", enabled = !commands.busy, onClick = {
                    commands.run { controller.unwire(state.worldId, wire.id); wireId = null }
                })
            }
        }
    }
    WindowDialog(show = addAt != null, title = "添加模块", onDismissRequest = { addAt = null }) {
        LazyColumn {
            items(ModuleKind.entries.filterNot { it.external }, key = { it.name }) { kind ->
                BasicComponent(title = kind.label, onClick = {
                    val position = addAt
                    addAt = null
                    if (position != null && state != null) commands.run {
                        controller.add(state.worldId, kind, position.x.roundToInt(), position.y.roundToInt())
                        focusAt = position
                    }
                })
            }
        }
    }
    val selectedInterface = targetInterface
    if (selectedInterface != null && state != null) {
        WorldInterfaceDialog(selectedInterface, commands, { targetInterface = null }) { action, argument, value ->
            controller.action(state.worldId, selectedInterface.id, action, argument, value)
        }
    }
    commands.FailureDialog()
}

@Composable
private fun WorldInterfaceDialog(
    module: WorldModule,
    commands: WorldCommands,
    dismiss: () -> Unit,
    run: suspend (WorldAction, String, String) -> Unit,
) {
    var name by remember(module.id) { mutableStateOf("") }
    var confirmDelete by remember(module.id) { mutableStateOf(false) }
    fun submit(command: WorldAction, argument: String = "", value: String = "") = commands.run {
        run(command, argument, value)
        dismiss()
    }
    WindowDialog(show = true, title = module.name, onDismissRequest = dismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextField(value = name, onValueChange = { name = it.take(15) }, label = "新接口名称", modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(text = "新增managed", enabled = name.isNotBlank() && !commands.busy,
                    onClick = { submit(WorldAction.CREATE_INTERFACE, name, "managed") })
                TextButton(text = "新增monitor", enabled = name.isNotBlank() && !commands.busy,
                    onClick = { submit(WorldAction.CREATE_INTERFACE, name, "monitor") })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(text = "切换managed", enabled = !commands.busy, onClick = { submit(WorldAction.INTERFACE_MODE, value = "managed") })
                TextButton(text = "切换monitor", enabled = !commands.busy, onClick = { submit(WorldAction.INTERFACE_MODE, value = "monitor") })
            }
            TextButton(
                text = if (confirmDelete) "确认请求删除接口" else "请求删除接口",
                enabled = !commands.busy,
                onClick = { if (confirmDelete) submit(WorldAction.DELETE_INTERFACE) else confirmDelete = true },
            )
        }
    }
}

@Composable
internal fun WorldFunctionsScreen(
    controller: IWorldController, bottom: Dp, active: Boolean, qr: WifiQrNetwork?,
    consumeQr: () -> Unit, onScanQr: () -> Unit,
) {
    val snapshot by controller.snapshot.collectAsStateWithLifecycle()
    val state = snapshot
    var selectedId by rememberSaveable(state?.worldId) { mutableStateOf<Long?>(null) }
    var qrOwner by rememberSaveable { mutableStateOf<Long?>(null) }
    var qrWorld by rememberSaveable { mutableStateOf<String?>(null) }
    val modules = state?.modules.orEmpty().filter { it.kind.panel }
    val selected = modules.find { it.id == selectedId } ?: modules.firstOrNull()
    LaunchedEffect(selected?.id) { selectedId = selected?.id }
    LaunchedEffect(qr, state?.worldId, modules.map { it.id }) {
        if (qr != null && state != null && (qrWorld != state.worldId || modules.none { it.id == qrOwner })) consumeQr()
    }
    val navigation: @Composable () -> Unit = {
        WorldFeatureMenu(modules.map { entry ->
            ListPageMenuOption(entry.id, entry.title(), selected = selected?.id == entry.id) { selectedId = entry.id }
        })
    }
    if (state == null || selected == null) {
        Scaffold(topBar = { TopAppBar(title = "功能", navigationIcon = { navigation() }) }) { padding ->
            if (state == null) Box(Modifier.padding(padding)) { BasicComponent(title = "正在读取路由世界") }
        }
        return
    }
    key(state.worldId, selected.id, selected.recipe) {
        when (selected.recipe) {
            WorldRecipe.CAPTURE -> WorldCapturePanel(controller, state, selected, navigation, bottom, active)
            WorldRecipe.AUDIT -> WorldAuditPanel(controller, state, selected, navigation, bottom, active)
            WorldRecipe.DISPLAY, WorldRecipe.CONNECT -> WorldFunctionPanel(controller, state, selected, navigation, bottom, active,
                qr.takeIf { qrWorld == state.worldId && qrOwner == selected.id }, consumeQr) {
                qrOwner = selected.id
                qrWorld = state.worldId
                onScanQr()
            }
            else -> WorldNullRecipePanel(selected, navigation, bottom)
        }
    }
}

@Composable
private fun WorldNullRecipePanel(module: WorldModule, navigation: @Composable () -> Unit, bottom: Dp) {
    Scaffold(topBar = { TopAppBar(title = module.title(), navigationIcon = navigation) }) { padding ->
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding(), bottom = bottom))
    }
}

@Composable
private fun WorldAuditPanel(
    controller: IWorldController,
    world: WorldSnapshot,
    module: WorldModule,
    navigation: @Composable () -> Unit,
    bottom: Dp,
    active: Boolean,
) {
    val commands = rememberWorldCommands()
    val scope = rememberCoroutineScope()
    val navigator = io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator.current
    val application = LocalContext.current.applicationContext as android.app.Application
    val taskController = remember(controller, world.worldId, module.id) {
        controller.auditTasks(world.worldId, module.id)
    }
    val scanResults = remember { kotlinx.coroutines.flow.MutableStateFlow<List<android.net.wifi.ScanResult>>(emptyList()) }
    val savedNetworks = remember { kotlinx.coroutines.flow.MutableStateFlow<SavedWifiList?>(null) }
    val managedSources = remember {
        kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())
    }
    val model = remember(taskController, world.worldId, module.id) {
        PskSecurityAuditUiState(application, taskController, scanResults, savedNetworks, managedSources, scope)
    }
    var scan by remember { mutableStateOf<WorldScan?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val taskState by taskController.state.collectAsStateWithLifecycle()
    val auditBatch by model.batch.collectAsStateWithLifecycle()
    val auditTasks by model.auditTasks.collectAsStateWithLifecycle()
    val history by model.history.collectAsStateWithLifecycle()
    val auditConfig by model.config.collectAsStateWithLifecycle()
    val logPanel by model.logPanelConfig.collectAsStateWithLifecycle()
    var showTask by rememberSaveable { mutableStateOf(false) }
    var displayedTaskId by rememberSaveable { mutableStateOf<Long?>(null) }

    suspend fun readState() {
        scan = controller.scanState(world.worldId, module.id)
        scanResults.value = scan?.results.orEmpty().map(WorldNetwork::asScanResult)
        managedSources.value = controller.managedInputStates(world.worldId, module.id).map { it.name }
        savedNetworks.value = SavedWifiList(controller.savedNetworks().mapNotNull { it.configuration })
        error = null
    }

    LaunchedEffect(active, world.worldId, module.id, world.wires) {
        if (!active) return@LaunchedEffect
        while (true) {
            try { readState() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "读取漏洞检测状态失败" }
            delay(850)
        }
    }

    fun refresh() = commands.runScan {
        val failure = controller.requestScan(world.worldId, module.id)
        readState()
        failure
    }

    val actions = remember(model, taskController, controller, world.worldId, module.id) {
        object : WifiListPageActions {
            override fun setWifiEnabled(enabled: Boolean) = Unit
            override fun disconnectCurrentNetwork(networkId: Int) = Unit
            override fun updateWifiConfig(networkId: Int, patch: WifiConfigPatch) = Unit
            override suspend fun saveWifiNetwork(ssid: String, password: String) =
                kotlin.error("漏洞检测页不提供保存网络操作")
            override suspend fun startSavedNetworkConnectTask(networkId: Int, type: ConnectWifiTaskType,
                config: ConnectWifiTaskConfig) = kotlin.error("漏洞检测页不提供连接任务")
            override suspend fun startTemporaryNetworkConnectTask(ssid: String, password: String,
                config: ConnectWifiTaskConfig) = kotlin.error("漏洞检测页不提供连接任务")
            override suspend fun startNetworkCardConnectTask(ssid: String, passwords: List<String>, mac: String?,
                name: String?, config: ConnectWifiTaskConfig) = kotlin.error("漏洞检测页不提供连接任务")
            override fun confirmSavedConfigurationConnectivityTest(sheetInstanceId: String, ssid: String,
                password: String, config: ConnectWifiTaskConfig) = Unit
            override fun displayTask(taskId: Long) {
                displayedTaskId = taskId
                showTask = true
            }
            override fun consumeWifiQrNetwork() = Unit
            override fun consumeConnectWifiSheetCloseRequest(requestId: Long) = Unit
            override fun auditOpenNetwork(ssid: String, saved: Boolean, append: Boolean) =
                model.openNetwork(ssid, saved, append)
            override fun auditOpenWpsNetwork(ssid: String, saved: Boolean,
                accessPoints: List<android.net.wifi.ScanResult>) = model.openWpsNetwork(ssid, saved, accessPoints)
            override fun auditStopNetwork(ssid: String, mac: String?) = model.stopNetwork(ssid, mac)
            override fun auditStopDictionaryNetwork(ssid: String) = model.stopDictionaryNetwork(ssid)
            override fun auditStopGroup(ssid: String, groupId: String) = model.stopGroup(ssid, groupId)
            override fun auditStopRecord(recordId: String) = model.stopRecord(recordId)
            override fun auditAddMember(ssid: String, groupId: String) = model.addMember(ssid, groupId)
            override fun auditManualNetwork() = model.manualNetwork()
            override fun openWpsPin(ssid: String) = Unit
            override fun clearMonitorHandshakeTestResult() = Unit
            override fun exportMonitorDevicePcap(bssid: String, deviceMac: String, subtypeIds: Set<String>) = ""
            override fun testMonitorHandshake(bssid: String, deviceMac: String, handshakeId: String, password: String) = Unit
            override fun exportMonitorHandshakePcap(bssid: String, deviceMac: String, handshakeId: String) = ""
            override fun stopDisplayedTask() { taskState.currentTaskId?.let(taskController::stopTask) }
            override fun closeDisplayedTask() { showTask = false }
        }
    }

    val runningTask = taskState.currentTaskId?.let(taskState.tasks::get)
    val latestTask = taskState.tasks.values.maxByOrNull { it.snapshot.taskId }
    LaunchedEffect(taskState.currentTaskId, taskState.tasks.keys) {
        if (taskState.currentTaskId != null) displayedTaskId = taskState.currentTaskId
        else if (displayedTaskId !in taskState.tasks) displayedTaskId = latestTask?.snapshot?.taskId
    }
    val displayedTask = displayedTaskId?.let(taskState.tasks::get) ?: latestTask
    WorldFeatureLayout(module.title(), bottom, navigation, actions = {
        WorldToolbarButton(ListToolbarAction.HISTORY, true) { navigator.push(Route.PskSecurityAuditHistory) }
        WorldToolbarButton(ListToolbarAction.REFRESH,
            module.recipe == WorldRecipe.AUDIT && !commands.busy && scan?.scanning != true, ::refresh)
    }, refreshing = scan?.scanning == true, refresh = ::refresh, floating = {
        Column(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottom + 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.End) {
            if (displayedTask != null) AuditTaskFab(running = runningTask != null) {
                displayedTaskId = runningTask?.snapshot?.taskId ?: latestTask?.snapshot?.taskId
                showTask = true
            }
            FloatingActionButton(onClick = { model.configure(NormalWifiSubmode.SECURITY_AUDIT) }) {
                Icon(Icons.Rounded.Tune, "编辑检测运行行为", tint = MiuixTheme.colorScheme.onPrimary)
            }
        }
    }, snackbarHostState = commands.snackbarHostState) { modifier, padding ->
        WifiListContent(
            state = WifiListPageState(
                wifiState = WifiState.Underlying(UnderlyingScanData(scanResults.value,
                    scan?.scanning == true, null)),
                savedWifiList = savedNetworks.value,
                currentTask = taskState.currentTask,
                submode = NormalWifiSubmode.SECURITY_AUDIT,
                auditBatch = auditBatch,
                auditTasks = auditTasks,
                auditHistory = history,
                displayedTask = displayedTask,
            ),
            actions = actions,
            modifier = modifier,
            contentPadding = padding,
        )
        error?.let { BasicComponent(title = "读取失败", summary = it) }
    }
    PskSecurityAuditSheets(model)
    WpsAuditSheets(model)
    if (showTask && displayedTask != null) PskSecurityAuditTaskSheet(
        task = displayedTask,
        config = auditConfig,
        logPanel = logPanel,
        onLogPanelChanged = model::changeLogPanel,
        onStop = {
            displayedTask.snapshot.takeIf { it.state == TaskExecutionState.RUNNING }
                ?.taskId?.let(taskController::stopTask)
        },
        onDismiss = { showTask = false },
        onDetailedLoggingChanged = model::setDetailedLogging,
        onClearLogPanel = { model.clearLogPanel(displayedTask.snapshot.taskId) },
    )
    commands.FailureDialog()
}

@Composable
private fun WorldFunctionPanel(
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
    val inputs = world.wires.filter { it.to.moduleId == module.id }
    val hasScan = module.recipe != null
    val canConnect = hasScan && module.recipe == WorldRecipe.CONNECT
    var scan by remember { mutableStateOf<WorldScan?>(null) }
    var managedInputs by remember { mutableStateOf(emptyList<WorldManagedInputState>()) }
    var systemWifiEnabled by remember { mutableStateOf<Boolean?>(null) }
    var scanError by remember { mutableStateOf<String?>(null) }
    val taskPanel = rememberModuleTasks(controller, world.worldId, module.id, active)
    var form by remember { mutableStateOf<ConnectWifiSheetContent?>(null) }
    var localMac by remember(form) { mutableStateOf("") }
    var deviceName by remember(form) { mutableStateOf("") }
    val connectionInputs = managedInputs.filter { it.available }
    val wpsInputs = managedInputs.filter { it.available && it.supportsWps }
    val controls = buildSet {
        if (connectionInputs.isNotEmpty()) {
            add(WorldAction.CONNECT)
            add(WorldAction.CONNECT_REPLACE)
            add(WorldAction.CONNECT_SAVED)
            add(WorldAction.DISCONNECT)
        }
        if (wpsInputs.isNotEmpty()) {
            add(WorldAction.WPS_PIN)
            add(WorldAction.WPS_PBC)
            add(WorldAction.WPS_CANCEL)
        }
    }
    val canWps = module.kind == ModuleKind.CONNECTION && module.recipe == WorldRecipe.CONNECT &&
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
    val connectionTask = taskPanel.rows.firstOrNull { it.slot == WorldTaskSlot.CONNECTION }
    val currentWpsTask = taskPanel.rows.firstOrNull { it.slot == WorldTaskSlot.WPS }
    LaunchedEffect(active, module.id, connectionTask?.id, connectionTask?.phase) {
        if (active && module.kind == ModuleKind.CONNECTION) {
            try { saved = controller.savedNetworks(); savedError = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { savedError = failure.message ?: "读取系统网络配置失败" }
        }
    }
    fun reloadSaved() = commands.run { saved = controller.savedNetworks(); manageSaved = true }

    suspend fun readRoutedState() {
        scan = controller.scanState(world.worldId, module.id)
        managedInputs = controller.managedInputStates(world.worldId, module.id)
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
            if (module.kind == ModuleKind.CONNECTION) {
                runCatching { controller.isSystemWifiEnabled() }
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
        controller.setSystemWifiEnabled(enabled)
        systemWifiEnabled = controller.isSystemWifiEnabled()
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
        taskPanel.watchConnectionStart()
        form = null
        pinTarget = null
        showWpsPbcInput = false
        replacement = null
        try {
            controller.startConnection(world.worldId, module.id, input)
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
        taskPanel.watchStart(WorldTaskSlot.WPS)
        pinTarget = null
        showWpsPbcInput = false
        try {
            controller.startWps(world.worldId, module.id, input)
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
        if (input.action in setOf(WorldAction.TEST_CONNECTION, WorldAction.CONNECT) &&
            controller.savedNetworks().any { it.name == input.ssid }) {
            replacement = input
            form = null
        } else start(input)
    }
    fun submitWps(input: WorldWpsStart) = commands.run { startWps(input) }
    fun networkForm(name: String, password: String = "") = ConnectWifiSheetContent.Network(name,
        saved.any { it.name == name }, initialPassword = password, routed = true,
        savedIds = if (WorldAction.CONNECT_SAVED in controls) saved.filter { it.name == name }.map { it.id } else emptyList())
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
            if (module.kind == ModuleKind.CONNECTION || module.kind == ModuleKind.AUDIT) commands.runScan {
                val failure = controller.requestScan(world.worldId, module.id)
                readRoutedState()
                failure
            }
            else commands.run { scan = controller.scanState(world.worldId, module.id) }
        }
    }
    WorldFeatureLayout(module.title(), bottom, navigation, actions = {
        if (module.kind == ModuleKind.CONNECTION) {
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
                    add(ListPageMenuOption("disconnect", "断开全部连接") { action(WorldAction.DISCONNECT) })
                }
            }
            WorldToolbarMenu(ListToolbarAction.MORE.icon, "更多", options)
        }
        if (canWps && WorldAction.WPS_PBC in controls) {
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
                            action(WorldAction.DISCONNECT, value = groupConnections.single().inputId.toString())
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
                    onConnectSaved = if (canConnect && WorldAction.CONNECT_SAVED in controls) ::savedForm else null,
                    routedPin = true,
                    onManageConfig = { id ->
                        saved.firstOrNull { it.id == id }?.let { editing = it; editSaved = true }
                    },
                    onUpdateConfig = { id, patch -> commands.run {
                        controller.changeSavedNetwork(id, patch)
                        saved = controller.savedNetworks()
                    } },
                    allowWpsPin = canWps && WorldAction.WPS_PIN in controls &&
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
                            TextButton("断开", { action(WorldAction.DISCONNECT, value = input.inputId.toString()) })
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
                action(WorldAction.DISCONNECT, value = inputId.toString())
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
        val testing = input.action == WorldAction.TEST_CONNECTION
        WindowDialog(show = true, title = if (testing) "移除同名配置并测试" else "覆盖已保存的网络配置",
            summary = if (testing) input.ssid + "的原配置将被移除，测试结束后清除临时配置。" else input.ssid,
            onDismissRequest = { replacement = null }) {
            TextButton(text = if (testing) "确认移除并测试" else "确认覆盖并连接", enabled = canConnect && !commands.busy,
                onClick = { commands.run { start(input.copy(action = if (testing) input.action else WorldAction.CONNECT_REPLACE, replaceExisting = true)) } })
        }
    }
    form?.let { content ->
        val name = when (content) {
            is ConnectWifiSheetContent.Configuration -> content.ssid
            is ConnectWifiSheetContent.Network -> content.ssid
            ConnectWifiSheetContent.Task -> ""
        }
        ConnectWifiTaskSheet(content = content, trackedTask = null, isSubmitting = commands.busy, dismissRequested = false,
            onSelectSaved = if (canConnect && WorldAction.CONNECT_SAVED in controls) ::savedForm else null,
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
                    is ConnectWifiSheetSubmission.UseSavedNetwork -> submit(WorldConnectionStart(WorldAction.CONNECT_SAVED,
                        name, networkId = (content as ConnectWifiSheetContent.Configuration).networkId,
                        localMac = mac, deviceName = routedDeviceName, config = submission.config,
                        managedInputId = sourceId ?: error("请选择可用的MANAGED输入")))
                    is ConnectWifiSheetSubmission.TestConnectivity -> submit(WorldConnectionStart(WorldAction.TEST_CONNECTION,
                        name, credential = submission.password, localMac = mac, deviceName = routedDeviceName,
                        config = submission.config,
                        managedInputId = sourceId ?: error("请选择可用的MANAGED输入")))
                    is ConnectWifiSheetSubmission.SaveAndConnect -> submit(WorldConnectionStart(WorldAction.CONNECT,
                        name, credential = submission.password, localMac = mac, deviceName = routedDeviceName,
                        config = submission.config,
                        managedInputId = sourceId ?: error("请选择可用的MANAGED输入")))
                    is ConnectWifiSheetSubmission.SaveOnly -> commands.run {
                        controller.saveNetwork(name, submission.password, -1)
                        saved = controller.savedNetworks()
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
                submitWps(WorldWpsStart(WorldAction.WPS_PIN, ssid = chosen.ssid,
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
                submitWps(WorldWpsStart(WorldAction.WPS_PBC,
                    localMac = input.localMac.orEmpty(), continuousCapture = input.continuousCapture,
                    autoSaveToDevice = input.autoSaveToDevice, useIncompleteProtocol = input.useIncompleteProtocol,
                    ignoreRepeatedDevices = input.ignoreRepeatedDevices,
                    managedInputId = requireNotNull(selectedWpsInputId)))
            },
            onDismiss = { showWpsPbcInput = false })
    }
    val wpsTask = currentWpsTask?.takeIf { it.id != dismissedWpsTaskId }
    if (wpsTask?.action == WorldAction.WPS_PBC) {
        WpsPbcTaskSheet(trackedTask = wpsTask.asWpsTrackedTask(), isStarting = false,
            onContinuousCaptureChange = { wpsOption(WorldAction.WPS_CAPTURE_CONTINUOUS, it) },
            onAutoSaveToDeviceChange = { wpsOption(WorldAction.WPS_AUTO_SAVE, it) },
            onUseIncompleteProtocolChange = { wpsOption(WorldAction.WPS_INCOMPLETE_PROTOCOL, it) },
            onIgnoreRepeatedDevicesChange = { wpsOption(WorldAction.WPS_IGNORE_REPEATED, it) },
            onStop = { commands.runTaskCommand {
                controller.stopModuleTask(world.worldId, module.id, wpsTask.id)
                taskPanel.refresh()
            } },
            onDismiss = { dismissedWpsTaskId = wpsTask.id })
    }
    if (wpsTask?.action == WorldAction.WPS_PIN) {
        WpsPinTaskSheet(task = wpsTask.asWpsTrackedTask(),
            onStop = { commands.runTaskCommand {
                controller.stopModuleTask(world.worldId, module.id, wpsTask.id)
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
                    if (canConnect && WorldAction.CONNECT_SAVED in controls) {
                        add(ListPageMenuOption("connect", "连接") {
                            savedForm(entry.id)
                            manageSaved = false
                        })
                    }
                    add(ListPageMenuOption("edit", "修改密码") { editing = entry; editSaved = true })
                    add(ListPageMenuOption("enable", "启用配置", selected = entry.enabled) { commands.run {
                        controller.changeSavedNetwork(entry.id, WifiConfigPatch(enabled = !entry.enabled))
                        saved = controller.savedNetworks()
                    } })
                    entry.autoJoin?.let { auto ->
                        add(ListPageMenuOption("auto", "自动连接", selected = auto) { commands.run {
                            controller.changeSavedNetwork(entry.id, WifiConfigPatch(autoJoin = !auto))
                            saved = controller.savedNetworks()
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
                        controller.saveNetwork(name, password, editing?.id ?: -1)
                        saved = controller.savedNetworks()
                        editSaved = false
                    } })
            }
        }
    }
    forget?.let { stored ->
        WindowDialog(show = true, title = "移除已保存网络", summary = stored.name, onDismissRequest = { forget = null }) {
            TextButton(text = "确认移除", modifier = Modifier.fillMaxWidth(), onClick = {
                commands.run {
                    controller.forgetSavedNetwork(stored.id)
                    saved = controller.savedNetworks()
                    forget = null
                }
            })
        }
    }
    taskPanel.Detail(commands)
    commands.FailureDialog()
}

private fun WorldNetwork.acceptsPin(): Boolean = asScanResult().supportsWps()

private fun WorldNetwork.asScanResult() = createScanResultCompat().also { row ->
    row.SSID = ssid
    row.BSSID = bssid
    row.frequency = frequency
    row.level = level
    row.capabilities = security
    channelWidth?.let { row.channelWidth = it }
    center0?.let { row.centerFreq0 = it }
    center1?.let { row.centerFreq1 = it }
}

@Composable
private fun WorldCapturePanel(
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
    val taskPanel = rememberModuleTasks(controller, world.worldId, module.id, active)
    var capture by remember { mutableStateOf<WorldCaptureState?>(null) }
    var nonHandshakeBytes by remember(world.worldId, module.id) { mutableStateOf(0L) }
    var savedNetworks by remember(world.worldId, module.id) { mutableStateOf(emptyList<WorldSavedNetwork>()) }
    var riskCatalog by remember { mutableStateOf<WifiDeviceRiskCatalog?>(null) }
    var handshakeTest by remember(world.worldId, module.id) { mutableStateOf(MonitorHandshakeTestUiState()) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(context.applicationContext) {
        riskCatalog = withContext(Dispatchers.IO) { WifiDeviceRiskCatalog(context.assets) }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.tcpdump.pcap")) { uri ->
        if (uri != null) commands.run { controller.exportCapture(world.worldId, module.id, uri) }
    }
    var hc22000Target by rememberSaveable { mutableStateOf<Array<String>?>(null) }
    val hc22000Saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val target = hc22000Target
        hc22000Target = null
        if (uri != null && target != null) commands.run {
            controller.saveCaptureHc22000(world.worldId, module.id, target[0], uri)
        }
    }
    LaunchedEffect(world.worldId, module.id, active) {
        if (!active) return@LaunchedEffect
        while (true) {
            try {
                capture = controller.captureState(world.worldId, module.id)
                nonHandshakeBytes = runCatching {
                    controller.captureNonHandshakeBytes(world.worldId, module.id)
                }.getOrDefault(0L)
                error = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "读取录制状态失败"
            }
            delay(850)
        }
    }
    LaunchedEffect(world.worldId, module.id, active) {
        if (!active) return@LaunchedEffect
        while (true) {
            try {
                savedNetworks = controller.savedNetworks()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "读取已保存网络失败"
            }
            delay(3000)
        }
    }
    var exportTarget by rememberSaveable { mutableStateOf<Array<String>?>(null) }
    val exportSelection = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.tcpdump.pcap")) { uri ->
        val target = exportTarget
        exportTarget = null
        if (uri != null && target != null) commands.run {
            controller.exportCaptureSelection(world.worldId, module.id, target[0], target[1], target[2], target[3], target.drop(4), uri)
        }
    }
    fun exportFrames(bssid: String, device: String, handshake: String = "", event: String = "", subtypes: Set<String> = emptySet()) {
        exportTarget = (listOf(bssid, device, handshake, event) + subtypes).toTypedArray()
        exportSelection.launch("监听-${module.id}-${device.replace(":", "")}.pcap")
    }
    val current = capture
    var confirmClear by remember { mutableStateOf<WorldAction?>(null) }
    val navigator = io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator.current
    var frequencySource by remember { mutableStateOf<String?>(null) }
    var selectSource by remember { mutableStateOf(false) }
    fun channels(source: String) = commands.run {
        controller.action(world.worldId, module.id, WorldAction.MONITOR_CHANNELS, value = source)
        capture = controller.captureState(world.worldId, module.id)
        frequencySource = source
    }
    val sources = current?.sources.orEmpty()
    val refresh: () -> Unit = {
        if (sources.isNotEmpty() && current?.scanning != true) commands.run {
            controller.action(world.worldId, module.id, WorldAction.MONITOR_SCAN)
            capture = controller.captureState(world.worldId, module.id)
        }
    }
    val savedConfigurations = remember(savedNetworks) { savedNetworks.mapNotNull { it.configuration } }
    val assessments = remember(current?.networks, current?.accessPoints, riskCatalog) {
        val catalog = riskCatalog
        if (catalog == null) emptyMap() else buildMap {
            for (point in current?.accessPoints.orEmpty()) {
                put(point.bssid.lowercase(), catalog.assess(point.bssid))
            }
            for (network in current?.networks.orEmpty()) {
                put(network.bssid.lowercase(), catalog.assess(network.bssid, network.wps))
            }
        }
    }
    val groups = remember(current?.networks, current?.accessPoints, savedConfigurations) {
        MergedWifiGroup.buildFrom(current?.networks.orEmpty().map(WorldNetwork::asScanResult),
            savedConfigurations, null, current?.accessPoints.orEmpty())
    }
    var detail by remember { mutableStateOf<MergedWifiGroup?>(null) }
    var detailOpen by remember { mutableStateOf(false) }
    var disconnections by remember { mutableStateOf(false) }
    val openCommunication: (String, String) -> Unit = { bssid, device ->
        navigator.push(Route.Capture(bssid, device, world.worldId, module.id))
    }
    fun testHandshake(device: io.github.bszapp.wifitoolbox.contract.wifilist.MonitorDevice, id: String, password: String) {
        val record = device.handshakes.firstOrNull { it.id == id }
            ?: return commands.report(IllegalArgumentException("找不到指定的握手记录"))
        val requestId = UUID.randomUUID().toString()
        handshakeTest = MonitorHandshakeTestUiState(requestId = requestId)
        scope.launch {
            try {
                val outcome = controller.testCaptureHandshake(world.worldId, module.id, record, password)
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
        WorldToolbarButton(ListToolbarAction.CAPTURE, current != null) {
            navigator.push(Route.Capture(world = world.worldId, module = module.id))
        }
        WorldToolbarButton(ListToolbarAction.EXPORT, (current?.bytes ?: 0) > 0) { export.launch("监听-${module.id}.pcap") }
        WorldToolbarMenu(ListToolbarAction.CLEAR.icon, "清理抓取数据", listOf(
            ListPageMenuOption("all", "清空抓取数据（${formatMonitorByteCount(current?.bytes ?: 0L)}）",
                enabled = (current?.bytes ?: 0) > 0) { confirmClear = WorldAction.CLEAR_CAPTURE },
            ListPageMenuOption("keep", "仅清空非握手数据（${formatMonitorByteCount(nonHandshakeBytes)}）",
                enabled = (current?.bytes ?: 0) > 0) { confirmClear = WorldAction.CLEAR_NON_HANDSHAKE },
        ))
        WorldToolbarButton(ListToolbarAction.REFRESH, sources.isNotEmpty() && !commands.busy, refresh)
    }, refreshing = current?.scanning == true, refresh = refresh, floating = {
        Box(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottom + 16.dp)) {
            FloatingActionButton(onClick = {
                if (current != null) commands.run {
                    controller.action(world.worldId, module.id, if (current.recording) WorldAction.STOP_RECORDING else WorldAction.RECORD)
                    capture = controller.captureState(world.worldId, module.id)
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
            moduleTaskItems(taskPanel)
            current?.errors?.forEach { (source, reason) -> item { BasicComponent(title = source, summary = reason) } }
            error?.let { item { BasicComponent(title = "读取失败", summary = it) } }
            if (module.status != ModuleStatus.WORKING || current?.recording == true) item {
                BasicComponent(title = module.status.label, summary = world.errors[module.id] ?: if (current?.recording == true)
                    "录制中，" + formatMonitorByteCount(current.bytes) else null)
            }
            if (!current?.disconnections.isNullOrEmpty()) item {
                BasicComponent(title = "断开连接记录", onClick = { disconnections = true })
            }
            if (groups.isEmpty()) item { WorldEmptyContent(Modifier.fillParentMaxSize()) }
            items(groups, key = { it.ssid }) { group ->
                val networks = current?.accessPoints.orEmpty().filter { ap -> group.networks.any { it.BSSID.equals(ap.bssid, true) } }
                WifiGroupCard(group, assessments = group.networks.mapNotNull { assessments[it.BSSID?.lowercase()] },
                    handshakeDeviceCount = networks.sumOf { ap -> ap.devices.count { it.handshakes.isNotEmpty() } },
                    discoveredHiddenNameCount = networks.count { group.ssid.isEmpty() && !it.ssid.isNullOrBlank() },
                    monitorMode = true, onClick = { detail = group; detailOpen = true }, onConnect = {})
            }
        }
    }
    detail?.let { initial ->
        val group = groups.firstOrNull { it.ssid == initial.ssid } ?: initial
        WifiDetailSheet(show = detailOpen, group = group, deviceAssessments = assessments,
            onDismiss = { detailOpen = false }, onDismissFinished = { detail = null },
            capturedAccessPoints = current?.accessPoints.orEmpty().filter { ap -> group.networks.any { it.BSSID.equals(ap.bssid, true) } },
            onOpenCommunication = openCommunication, deviceDetailContent = { ap, device ->
                MonitorDeviceDetailSheet(ap, device, savedNetworks = savedConfigurations, handshakeTest = handshakeTest,
                    onClearHandshakeTestResult = { handshakeTest = MonitorHandshakeTestUiState() },
                    onDismiss = { detailOpen = false },
                    onExport = { exportFrames(ap.bssid, device.mac, subtypes = it) },
                    onTestHandshake = { id, password -> testHandshake(device, id, password) },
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
            items(current?.disconnections.orEmpty()) { event ->
                BasicComponent(title = if (event.type.name == "DEAUTHENTICATION") "解除认证" else "解除关联",
                    summary = event.bssid + "，" + event.deviceMac + (event.reasonCode?.let { "，原因码$it" } ?: ""),
                    onClick = { exportFrames(event.bssid, event.deviceMac, event = event.id) })
            }
        }
    }
    io.github.bszapp.wifitoolbox.ui.widget.wifilist.MonitorCaptureClearSheet(current?.clearProgress) { id ->
        commands.run { controller.action(world.worldId, module.id, WorldAction.INTERRUPT_CLEAR, id.toString()) }
    }
    confirmClear?.let { action ->
        WindowDialog(show = true, title = if (action == WorldAction.CLEAR_CAPTURE) "清空此实例的录制和解析" else "保留握手和DHCP数据",
            onDismissRequest = { confirmClear = null }) {
            TextButton(text = "确认清理", onClick = { commands.run {
                controller.action(world.worldId, module.id, action)
                confirmClear = null
                capture = controller.captureState(world.worldId, module.id)
            } })
        }
    }
    frequencySource?.let { source ->
        val scanRows = remember(current?.networks) { current?.networks.orEmpty().map(WorldNetwork::asScanResult) }
        io.github.bszapp.wifitoolbox.ui.widget.wifilist.MonitorCaptureSheet(
            show = true, channels = current?.channels?.get(source).orEmpty(), scanResults = scanRows,
            frequencyMhz = current?.frequencies?.get(source) ?: 0, configuredFrequencyMhz = current?.frequencies?.get(source) ?: 0,
            hopping = source in current?.hopping.orEmpty(), capturing = source in current?.activeSources.orEmpty(),
            enabled = !commands.busy && source in current?.sources.orEmpty(), onDismiss = { frequencySource = null },
            onChange = { mhz, hop -> commands.run {
                val action = if (hop || mhz == 0) WorldAction.MONITOR_HOP else WorldAction.MONITOR_FREQUENCY
                controller.action(world.worldId, module.id, action, if (action == WorldAction.MONITOR_HOP) hop.toString() else mhz.toString(), source)
                capture = controller.captureState(world.worldId, module.id)
            } },
        )
    }
    taskPanel.Detail(commands)
    commands.FailureDialog()
}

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

private class ModuleTaskPanel(val controller: IWorldController, val world: String, val module: Long) {
    var rows by mutableStateOf(emptyList<WorldTaskState>())
    var tracked by mutableStateOf<Map<Long, WorldTaskState>>(emptyMap())
    var error by mutableStateOf<String?>(null)
    var selected by mutableStateOf<Long?>(null)

    private var startsAfter: Long? = null
    private var startSlot: WorldTaskSlot = WorldTaskSlot.CONNECTION
    private var readSequence = 0L
    private var appliedRead = 0L

    suspend fun refresh() {
        val sequence = ++readSequence
        val updated = controller.moduleTasks(world, module).tasks
        val trackedTask = selected?.let { controller.moduleTask(world, module, it) }
        if (sequence < appliedRead) return
        appliedRead = sequence
        rows = updated
        trackedTask?.let { tracked = tracked + (it.id to it) }
        error = null
        startsAfter?.let { previous ->
            updated.find { it.slot == startSlot && it.id > previous }?.let {
                selected = it.id
                tracked = tracked + (it.id to it)
                startsAfter = null
            }
        }
    }

    suspend fun watchConnectionStart() {
        watchStart(WorldTaskSlot.CONNECTION)
    }
    suspend fun watchStart(slot: WorldTaskSlot) {
        refresh()
        startSlot = slot
        startsAfter = rows.firstOrNull { it.slot == slot }?.id ?: 0L
    }
    fun waitingForStart() = startsAfter != null
    fun endStartWatch() { startsAfter = null }

    @Composable
    fun Detail(commands: WorldCommands) {
        val task = selected?.let { tracked[it] ?: rows.find { row -> row.id == it } } ?: return
        val pager = rememberPagerState { 2 }
        val scope = rememberCoroutineScope()
        SingleOverlayBottomSheet(show = true, title = task.title, onDismissRequest = { selected = null }) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TabRow(tabs = listOf("任务状态", "运行日志"), selectedTabIndex = pager.currentPage,
                    onTabSelected = { scope.launch { pager.animateScrollToPage(it) } })
                HorizontalPager(pager, Modifier.fillMaxWidth().height(280.dp), verticalAlignment = Alignment.Top) { page ->
                    if (page == 0) Column {
                        BasicComponent(title = task.phase.label, summary = task.stage)
                        if (task.target.isNotEmpty()) BasicComponent(title = "目标", summary = task.target)
                    } else LazyColumn(reverseLayout = true) {
                        items(task.events.asReversed()) { event ->
                            val time = android.text.format.DateFormat.format("HH:mm:ss", event.time).toString()
                            BasicComponent(title = event.text, summary = time)
                        }
                    }
                }
                if (task.phase == WorldTaskPhase.RUNNING) {
                    TextButton("停止", { commands.runTaskCommand {
                        controller.stopModuleTask(world, module, task.id)
                        refresh()
                    } }, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun rememberModuleTasks(controller: IWorldController, world: String, module: Long, active: Boolean): ModuleTaskPanel {
    val panel = remember(controller, world, module) { ModuleTaskPanel(controller, world, module) }
    LaunchedEffect(active, panel) {
        if (!active) return@LaunchedEffect
        while (true) {
            try { panel.refresh() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { panel.error = error.message ?: "读取任务失败" }
            delay(500)
        }
    }
    return panel
}

private fun androidx.compose.foundation.lazy.LazyListScope.moduleTaskItems(panel: ModuleTaskPanel) {
    panel.error?.let { item { BasicComponent(title = "读取任务失败", summary = it) } }
    items(panel.rows.filter { it.phase == WorldTaskPhase.RUNNING }, key = { "task-" + it.id }) { task ->
        RunningTaskCard(task.id, task.stage, { panel.selected = task.id },
            title = task.title + "（" + task.phase.label + "）")
    }
}

private class WorldCommands(private val scope: kotlinx.coroutines.CoroutineScope) {
    val snackbarHostState = SnackbarHostState()
    var busy by mutableStateOf(false)
        private set
    private var message by mutableStateOf<String?>(null)

    fun run(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = failure.message ?: "操作未完成"
            } finally {
                busy = false
            }
        }
    }

    fun runScan(work: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                work()?.takeIf(String::isNotBlank)?.let { failure ->
                    snackbarHostState.showSnackbar(failure, duration = SnackbarDuration.Long)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                snackbarHostState.showSnackbar(
                    failure.message ?: "扫描未完成",
                    duration = SnackbarDuration.Long,
                )
            } finally {
                busy = false
            }
        }
    }

    fun runTaskCommand(work: suspend () -> Unit) {
        scope.launch {
            try {
                work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = failure.message ?: "操作未完成"
            }
        }
    }

    fun report(failure: Exception) {
        message = failure.message ?: "操作未完成"
    }

    @Composable
    fun FailureDialog() {
        WindowDialog(show = message != null, title = "操作失败", onDismissRequest = { message = null }) {
            Text(text = message.orEmpty())
            TextButton(text = "确定", modifier = Modifier.fillMaxWidth(), onClick = { message = null })
        }
    }
}

@Composable
private fun rememberWorldCommands(): WorldCommands {
    val scope = rememberCoroutineScope()
    return remember(scope) { WorldCommands(scope) }
}

private fun WorldTaskState.asWpsTrackedTask(): TrackedTaskState {
    val wps = requireNotNull(wps) { "WPS任务缺少状态" }
    val inputName = wps.inputName.takeIf(String::isNotBlank)
        ?: error("WPS任务缺少MANAGED线路来源")
    val payload = if (action == WorldAction.WPS_PIN) {
        TaskRequestPayload.WpsPin(WpsPinTaskInput(wps.ssid, wps.pin,
            wps.localMac.takeIf(String::isNotBlank), inputName))
    } else {
        TaskRequestPayload.WpsPbc(WpsPbcTaskInput(
            continuousCapture = wps.continuousCapture,
            autoSaveToDevice = wps.autoSaveToDevice,
            useIncompleteProtocol = wps.useIncompleteProtocol,
            ignoreRepeatedDevices = wps.ignoreRepeatedDevices,
            interfaceName = inputName,
            localMac = wps.localMac.takeIf(String::isNotBlank),
        ))
    }
    val progress = if (action == WorldAction.WPS_PIN) {
        TaskProgress.WpsPin(wps.targetMac.takeIf(String::isNotBlank), wps.networkCount,
            wps.handshake ?: io.github.bszapp.wifitoolbox.contract.task.WpsHandshakeProgress(
                io.github.bszapp.wifitoolbox.contract.task.WpsHandshakeStage.PREPARING))
    } else {
        TaskProgress.WpsPbc(wps.continuousCapture, wps.autoSaveToDevice,
            wps.useIncompleteProtocol, wps.ignoreRepeatedDevices, wps.networkCount, wps.handshake)
    }
    return TrackedTaskState(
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

internal fun WorldModule.title() = if (kind.external) name else "$name（$id）"

