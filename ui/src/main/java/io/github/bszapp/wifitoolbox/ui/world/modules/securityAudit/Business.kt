package io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*

import io.github.bszapp.wifitoolbox.contract.task.TaskExecutionState
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.ui.Alignment
import io.github.bszapp.wifitoolbox.ui.world.ListToolbarAction
import top.yukonga.miuix.kmp.basic.FloatingActionButton
import top.yukonga.miuix.kmp.basic.Icon
import androidx.compose.ui.platform.LocalContext
import io.github.bszapp.wifitoolbox.contract.world.*
import androidx.compose.foundation.layout.Arrangement
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import io.github.bszapp.wifitoolbox.ui.model.WifiDeviceRiskCatalog
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListContent
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListPageActions
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListPageState
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.contract.wifilist.UnderlyingScanData
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.contract.task.*
import io.github.bszapp.wifitoolbox.ui.world.WorldFeatureLayout
import io.github.bszapp.wifitoolbox.ui.world.WorldToolbarButton
import io.github.bszapp.wifitoolbox.ui.world.asScanResult
import io.github.bszapp.wifitoolbox.ui.world.rememberWorldCommands
import io.github.bszapp.wifitoolbox.ui.world.title

@Composable
internal fun WorldAuditPanel(
    controller: IWorldController,
    world: WorldSnapshot,
    module: WorldModule,
    navigation: @Composable () -> Unit,
    bottom: Dp,
    active: Boolean,
) {
    val commands = rememberWorldCommands()
    val client = remember(controller, module.id) {
        SecurityAuditClient(controller, module.id)
    }
    val scope = rememberCoroutineScope()
    val navigator = io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator.current
    val application = LocalContext.current.applicationContext as android.app.Application
    val taskController = remember(client, application, scope) {
        client.tasks(
            application,
            io.github.bszapp.wifitoolbox.contract.AppControllerProvider.get().settings,
            scope,
        ) { failure ->
            commands.report(failure as? Exception ?: IllegalStateException(failure.message, failure))
        }
    }
    DisposableEffect(taskController) { onDispose(taskController::close) }
    val readMutex = remember(client) { Mutex() }
    val scanResultsFlow = remember { kotlinx.coroutines.flow.MutableStateFlow<List<android.net.wifi.ScanResult>>(emptyList()) }
    val savedNetworksFlow = remember { kotlinx.coroutines.flow.MutableStateFlow<SavedWifiList?>(null) }
    val managedSources = remember {
        kotlinx.coroutines.flow.MutableStateFlow<List<String>>(emptyList())
    }
    val scanResults by scanResultsFlow.collectAsStateWithLifecycle()
    val savedNetworks by savedNetworksFlow.collectAsStateWithLifecycle()
    val model = remember(taskController, module.id) {
        PskSecurityAuditUiState(application, taskController, scanResultsFlow, savedNetworksFlow, managedSources, scope)
    }
    var scan by remember { mutableStateOf<WorldScan?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var scanRequested by remember { mutableStateOf(false) }
    var riskCatalog by remember { mutableStateOf<WifiDeviceRiskCatalog?>(null) }
    val taskState by taskController.state.collectAsStateWithLifecycle()
    val auditBatch by model.batch.collectAsStateWithLifecycle()
    val auditTasks by model.auditTasks.collectAsStateWithLifecycle()
    val history by model.history.collectAsStateWithLifecycle()
    val auditConfig by model.config.collectAsStateWithLifecycle()
    val logPanel by model.logPanelConfig.collectAsStateWithLifecycle()
    var showTask by rememberSaveable { mutableStateOf(false) }
    var displayedTaskId by rememberSaveable { mutableStateOf<Long?>(null) }

    suspend fun readState() = readMutex.withLock {
        val (nextScan, sources, saved) = withContext(Dispatchers.IO) {
            val current = client.scan()
            val managed = client.managedInputs().map { it.name }
            val configured = SavedWifiList(client.savedNetworks())
            Triple(current, managed, configured)
        }
        scan = nextScan
        scanResultsFlow.value = nextScan.results.orEmpty().map(WorldNetwork::asScanResult)
        managedSources.value = sources
        savedNetworksFlow.value = saved
        error = null
    }

    val inputs = world.connections.filter { connection ->
        connection.ports.any { port ->
            port.moduleId == module.id && port.side == WorldPortSide.LEFT
        }
    }
    LaunchedEffect(client, inputs, active) {
        if (!active) return@LaunchedEffect
        while (true) {
            try { readState() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: "读取安全测试状态失败" }
            delay(850)
        }
    }

    val scannedNetworks = scan?.results.orEmpty()
    val assets = LocalContext.current.assets
    LaunchedEffect(assets, scannedNetworks.isNotEmpty()) {
        if (scannedNetworks.isNotEmpty() && riskCatalog == null) {
            riskCatalog = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                WifiDeviceRiskCatalog(assets)
            }
        }
    }
    val assessments = remember(riskCatalog, scannedNetworks) {
        riskCatalog?.let { catalog ->
            scannedNetworks.associate { network ->
                network.bssid.lowercase() to catalog.assess(network.bssid, network.wps)
            }
        }.orEmpty()
    }

    fun refresh() = commands.runScan {
        scanRequested = true
        try {
            val failure = withContext(Dispatchers.IO) { client.requestScan() }
            readState()
            failure
        } finally {
            scanRequested = false
        }
    }

    val actions = remember(model, taskController, controller, module.id) {
        object : WifiListPageActions {
            override fun displayTask(taskId: Long) {
                displayedTaskId = taskId
                showTask = true
            }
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
        WorldToolbarButton(ListToolbarAction.HISTORY, true) {
            navigator.push(Route.PskSecurityAuditHistory(module.id))
        }
        WorldToolbarButton(ListToolbarAction.REFRESH,
            module.recipe == io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditRecipe && !commands.busy && scan?.scanning != true, ::refresh)
    }, refreshing = scanRequested || scan?.scanning == true, refresh = ::refresh, floating = {
        Column(Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = bottom + 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.End) {
            if (displayedTask != null) AuditTaskFab(running = runningTask != null) {
                displayedTaskId = runningTask?.snapshot?.taskId ?: latestTask?.snapshot?.taskId
                showTask = true
            }
            FloatingActionButton(onClick = model::configure) {
                Icon(Icons.Rounded.Tune, "编辑检测运行行为", tint = MiuixTheme.colorScheme.onPrimary)
            }
        }
    }, snackbarHostState = commands.snackbarHostState) { modifier, padding ->
        WifiListContent(
            state = WifiListPageState(
                wifiState = WifiState.Underlying(UnderlyingScanData(scanResults,
                    scanRequested || scan?.scanning == true, null)),
                deviceAssessments = assessments,
                savedWifiList = savedNetworks,
                extension = securityAuditWifiListExtension(model, auditTasks, history),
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


