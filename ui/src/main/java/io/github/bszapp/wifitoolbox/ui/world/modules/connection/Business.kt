package io.github.bszapp.wifitoolbox.ui.world.modules.connection

import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.wifilist.createScanResultCompat
import io.github.bszapp.wifitoolbox.contract.wifilist.supportsWps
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
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import io.github.bszapp.wifitoolbox.ui.model.WpsPinFormState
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
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiGroupCard
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiDetailSheet
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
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

// 普通字段不触发重组。每次列表提交只记录随后的首次绘制。
private class ConnectionRefreshTrace(private val module: Long) {
    private val panel = System.identityHashCode(this)
    private var requestId = 0L
    private var committed = 0L
    private var drawn = 0L

    fun nextId() = ++requestId

    fun log(event: String) {
        Log.i("ConnectionRefresh", "module=$module panel=$panel $event")
    }

    fun listCommitted(groups: List<MergedWifiGroup>) {
        committed++
        val summary = groups.fold(1) { value, group ->
            31 * (31 * value + group.ssid.hashCode()) + (group.signalDbm ?: 0)
        }
        log("list.commit version=$committed groups=${groups.size} summary=$summary " +
            "firstDbm=${groups.firstOrNull()?.signalDbm}")
    }

    val drawProbe = Modifier.drawWithContent {
        drawContent()
        if (drawn != committed) {
            drawn = committed
            log("list.draw version=$drawn")
        }
    }
}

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
    val client = remember(controller, module.id) {
        ConnectionClient(controller, module.id)
    }
    val trace = remember(module.id) { ConnectionRefreshTrace(module.id) }
    val inputs = world.connections.filter { connection ->
        connection.ports.any { port ->
            port.moduleId == module.id && port.side == WorldPortSide.LEFT
        }
    }
    val hasScan = module.recipe != null
    val canConnect = hasScan && module.recipe == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionConnectRecipe
    val scanMutex = remember(client) { Mutex() }
    val managedMutex = remember(client) { Mutex() }
    var scan by remember(client) { mutableStateOf<WorldScan?>(null) }
    var managedInputs by remember(client) { mutableStateOf(emptyList<WorldManagedInputState>()) }
    var systemWifiEnabled by remember(client) { mutableStateOf<Boolean?>(null) }
    var scanError by remember(client) { mutableStateOf<String?>(null) }
    var managedError by remember(client) { mutableStateOf<String?>(null) }
    var scanRequested by remember(client) { mutableStateOf(false) }
    val taskPanel = rememberModuleTasks(client, active)
    var form by remember { mutableStateOf<ConnectWifiSheetContent?>(null) }
    var localMac by remember(form) { mutableStateOf("") }
    var deviceName by remember(form) { mutableStateOf("") }
    val connectionInputs = managedInputs.filter { it.available }
    val wpsInputs = managedInputs.filter { it.available && it.supportsWps }
    val controls = buildSet {
        if (connectionInputs.isNotEmpty()) {
            add(io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectAction)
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
    var selectedConnectionInputId by remember(module.id) { mutableStateOf<String?>(null) }
    var selectedWpsInputId by remember(module.id) { mutableStateOf<String?>(null) }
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
    var dismissedWpsTaskId by remember { mutableStateOf<Long?>(null) }
    var qrNetwork by remember { mutableStateOf<WifiQrNetwork?>(null) }
    LaunchedEffect(active, qr, canConnect) {
        if (active && qr != null && canConnect) {
            qrNetwork = qr
            consumeQr()
        }
    }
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
    suspend fun readScan(source: String, id: Long) = scanMutex.withLock {
        val started = SystemClock.elapsedRealtime()
        trace.log("read.begin id=$id source=$source")
        try {
            val next = withContext(Dispatchers.IO) { client.scan() }
            val received = SystemClock.elapsedRealtime()
            scan = next
            scanError = null
            trace.log("scan.write id=$id ms=${received - started} scanning=${next.scanning} " +
                "rows=${next.results.size} data=${next.results.hashCode()} retained=${scan !== next}")
        } catch (error: Exception) {
            trace.log("read.failed id=$id ms=${SystemClock.elapsedRealtime() - started} error=${error.javaClass.simpleName}")
            throw error
        }
    }
    suspend fun readManaged(id: Long) = managedMutex.withLock {
        val started = SystemClock.elapsedRealtime()
        try {
            val links = withContext(Dispatchers.IO) { client.managedInputs() }
            managedInputs = links
            managedError = null
            trace.log("managed.write id=$id ms=${SystemClock.elapsedRealtime() - started} " +
                "inputs=${links.size} connected=${links.count { !it.link?.ssid.isNullOrBlank() }}")
        } catch (error: Exception) {
            trace.log("managed.failed id=$id ms=${SystemClock.elapsedRealtime() - started} error=${error.javaClass.simpleName}")
            throw error
        }
    }
    suspend fun readRoutedState() {
        val id = trace.nextId()
        readScan("action", id)
        readManaged(id)
    }

    LaunchedEffect(client, inputs, active) {
        scanError = null
        trace.log("poll.enter active=$active inputs=${inputs.size}")
        if (!active) return@LaunchedEffect
        try {
            while (true) {
                val id = trace.nextId()
                val started = SystemClock.elapsedRealtime()
                try {
                    readScan("poll", id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    scanError = failure.message ?: "读取模块状态失败"
                }
                trace.log("poll.end id=$id ms=${SystemClock.elapsedRealtime() - started}")
                delay(850)
            }
        } finally {
            trace.log("poll.stop")
        }
    }
    LaunchedEffect(client, inputs, active) {
        managedError = null
        if (!active) return@LaunchedEffect
        while (true) {
            val id = trace.nextId()
            try {
                readManaged(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                managedError = failure.message ?: "读取连接状态失败"
            }
            if (module.kind == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind) {
                try {
                    systemWifiEnabled = withContext(Dispatchers.IO) { client.isSystemWifiEnabled() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    trace.log("wifi.failed id=$id error=${failure.javaClass.simpleName}")
                }
            }
            delay(850)
        }
    }
    fun action(command: WorldAction, arg: String = "", value: String = "") = commands.run {
        controller.action(module.id, command, arg, value)
        readRoutedState()
    }
    fun changeSystemWifi(enabled: Boolean) = commands.run {
        client.setSystemWifiEnabled(enabled)
        systemWifiEnabled = client.isSystemWifiEnabled()
        readRoutedState()
    }
    fun wpsOption(command: WorldAction, enabled: Boolean) = commands.runTaskCommand {
        controller.action(module.id, command, "", enabled.toString())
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
        start(input)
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
    val currentScan = scan
    val results = currentScan?.results.orEmpty().takeIf { hasScan }.orEmpty()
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
    var detail by remember { mutableStateOf<MergedWifiGroup?>(null) }
    var detailOpen by remember { mutableStateOf(false) }
    var detailConnectionInfo by remember { mutableStateOf(false) }
    var connectionDetails by remember { mutableStateOf(false) }
    val refresh: () -> Unit = {
        val id = trace.nextId()
        trace.log("refresh.trigger id=$id active=$active hasScan=$hasScan busy=${commands.busy} scanning=${scan?.scanning}")
        if (hasScan && !commands.busy) {
            commands.runScan {
                scanRequested = true
                val started = SystemClock.elapsedRealtime()
                trace.log("refresh.begin id=$id requested=true")
                try {
                    val failure = withContext(Dispatchers.IO) { client.requestScan() }
                    trace.log("refresh.return id=$id ok=${failure == null} ms=${SystemClock.elapsedRealtime() - started}")
                    readScan("refresh", id)
                    failure
                } catch (error: Exception) {
                    trace.log("refresh.failed id=$id error=${error.javaClass.simpleName}")
                    throw error
                } finally {
                    scanRequested = false
                    trace.log("refresh.end id=$id requested=false ms=${SystemClock.elapsedRealtime() - started}")
                }
            }
        }
    }
    val requested = scanRequested
    val refreshing = requested || currentScan?.scanning == true
    SideEffect {
        trace.log("panel.commit active=$active requested=$requested scanning=${currentScan?.scanning} " +
            "refreshing=$refreshing rows=${results.size} data=${currentScan?.results?.hashCode()} groups=${groups.size}")
    }
    WorldFeatureLayout(module.title(), bottom, navigation, actions = {
        if (module.kind == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind) {
            WorldToolbarButton(ListToolbarAction.QR, canConnect, onScanQr)
            val options = buildList {
                if (canConnect) {
                    add(ListPageMenuOption("manual", "手动连接网络") { manual = true })
                    add(ListPageMenuOption("state", "连接状态") {
                        trace.log("detail.open source=state")
                        connectionDetails = true
                    })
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
    }, refreshing = refreshing, refresh = refresh,
        snackbarHostState = commands.snackbarHostState) { modifier, padding ->
        SideEffect { trace.listCommitted(groups) }
        LazyColumn(modifier.then(trace.drawProbe), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            moduleTaskItems(taskPanel)
            if (canConnect && systemWifiEnabled == false && connectionInputs.isEmpty()) {
                item { io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiDisabledContent { changeSystemWifi(true) } }
                return@LazyColumn
            }
            if (module.status != ModuleStatus.WORKING) item {
                BasicComponent(title = module.status.label, summary = world.errors[module.id])
            }
            savedError?.let { item { BasicComponent(title = "读取配置失败", summary = it) } }
            (scanError ?: managedError)?.let { reason -> item { BasicComponent(title = "读取失败", summary = reason) } }
            if (groups.isEmpty()) item { WorldEmptyContent(Modifier.fillParentMaxSize()) }
            items(groups, key = { it.ssid }) { group ->
                val groupConnections = connectedInputs.filter {
                    it.link?.ssid?.removeSurrounding("\"") == group.ssid
                }
                WifiGroupCard(
                    group = group,
                    handshakeDeviceCount = 0, discoveredHiddenNameCount = 0,
                    monitorMode = !canConnect || group.ssid.isEmpty(),
                    onDisconnect = {
                        if (groupConnections.size == 1) {
                            action(io.github.bszapp.wifitoolbox.contract.world.modules.connection.DisconnectAction, value = groupConnections.single().inputId)
                        } else {
                            trace.log("detail.open source=connections")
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
                    allowWpsPin = canWps && io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction in controls &&
                        results.any { it.ssid == group.ssid && it.acceptsPin() },
                    onWpsPin = {
                        selectedWpsInputId = wpsInputs.firstOrNull()?.inputId
                        pinTarget = results.filter { row -> row.ssid == group.ssid && row.acceptsPin() }.maxByOrNull { it.level }
                    },
                    onClick = {
                        trace.log("detail.open source=group dbm=${group.signalDbm}")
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
                    input.link?.ipv4?.takeIf(String::isNotBlank)?.let { add("IPv4地址：" + it) }
                    input.link?.ipv6?.takeIf(String::isNotBlank)?.let { add("IPv6地址：" + it) }
                }.joinToString("\n")
                Card(Modifier.fillMaxWidth()) {
                    BasicComponent(title = input.displayName(), summary = summary,
                        endActions = if (connected) ({
                            TextButton("断开", { action(io.github.bszapp.wifitoolbox.contract.world.modules.connection.DisconnectAction, value = input.inputId) })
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
            managedConnections = groupConnections,
            openConnectionInfo = detailConnectionInfo,
            onDisconnectManagedConnection = { inputId ->
                action(io.github.bszapp.wifitoolbox.contract.world.modules.connection.DisconnectAction, value = inputId)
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
                        error("连接模块不提供保存网络配置操作")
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
    taskPanel.Detail(commands)
    commands.FailureDialog()
}

private fun WorldNetwork.acceptsPin(): Boolean = asScanResult().supportsWps()

@Composable
private fun ManagedInputSelector(
    inputs: List<WorldManagedInputState>,
    selectedId: String?,
    select: (String) -> Unit,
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


