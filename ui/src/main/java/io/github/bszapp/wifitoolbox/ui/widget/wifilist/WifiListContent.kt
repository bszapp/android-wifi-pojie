// 列表页内容：壳/内容拆分的"内容"侧。
// WifiListPageState 为状态快照（DefaultViewModel 各 flow 的当帧值），WifiListPageActions 为动作接口；
// WifiList（ui/widget/WifiList.kt）只是把 ViewModel flow/方法映射进来的薄壳。
// 本组合体不依赖 ViewModel，可在无头渲染与 Android Studio 预览中直接构造。
package io.github.bszapp.wifitoolbox.ui.widget.wifilist

import android.net.wifi.ScanResult
import android.net.wifi.WifiConfiguration
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionConfig as ConnectWifiTaskConfig
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectWifiTaskType
import io.github.bszapp.wifitoolbox.contract.task.TaskRequestPayload
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionTrackedTask
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorDevice
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeCaptureQuality
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeStatus
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorSsidVisibility
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.contract.wifilist.SystemScanData
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiConfigPatch
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiMode
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiModeState
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiState
import io.github.bszapp.wifitoolbox.contract.wifilist.connection
import io.github.bszapp.wifitoolbox.contract.wifilist.hasData
import io.github.bszapp.wifitoolbox.contract.wifilist.scanResults
import io.github.bszapp.wifitoolbox.contract.wifilist.supportsWps
import io.github.bszapp.wifitoolbox.contract.wifilist.supportsWpsPin
import io.github.bszapp.wifitoolbox.ui.component.TagItem
import io.github.bszapp.wifitoolbox.ui.component.TagStyle
import io.github.bszapp.wifitoolbox.ui.component.WifiIcon
import io.github.bszapp.wifitoolbox.ui.model.MergedWifiGroup
import io.github.bszapp.wifitoolbox.ui.model.MonitorHandshakeTestUiState
import io.github.bszapp.wifitoolbox.ui.model.resolveWifiListDisplayMode
import io.github.bszapp.wifitoolbox.ui.model.WifiDeviceAssessment
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.ui.model.ConnectWifiSheetCloseRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class WifiListPlaceholder { EMPTY }

/** 列表页一帧的完整状态快照（不再有渠道差异：预览/无头渲染直接构造，真实运行由薄壳映射）。 */
data class WifiListPageState(
    val wifiState: WifiState? = null,
    val deviceAssessments: Map<String, WifiDeviceAssessment> = emptyMap(),
    val savedWifiList: SavedWifiList? = null,
    val modeState: WifiModeState? = null,
    val handshakeTest: MonitorHandshakeTestUiState = MonitorHandshakeTestUiState(),
    val currentTask: TaskSnapshot? = null,
    val extension: WifiListPageExtension? = null,
    val displayedTask: ConnectionTrackedTask? = null,
    val connectWifiSheetCloseRequest: ConnectWifiSheetCloseRequest? = null,
    val scannedWifiNetwork: WifiQrNetwork? = null,
)

/** 所有列表使用方共有的任务面板操作。 */
interface WifiListPageActions {
    fun displayTask(taskId: Long)
    fun stopDisplayedTask()
    fun closeDisplayedTask()
}

/** 默认网络列表拥有的系统WiFi、连接、WPS及抓包详情能力。 */
interface WifiListDefaultActions : WifiListPageActions {
    fun setWifiEnabled(enabled: Boolean)
    fun disconnectCurrentNetwork(networkId: Int)
    fun updateWifiConfig(networkId: Int, patch: WifiConfigPatch)
    suspend fun saveWifiNetwork(ssid: String, password: String): Int
    suspend fun startSavedNetworkConnectTask(
        networkId: Int,
        type: ConnectWifiTaskType,
        config: ConnectWifiTaskConfig,
    ): Long

    suspend fun startTemporaryNetworkConnectTask(
        ssid: String,
        password: String,
        config: ConnectWifiTaskConfig,
    ): Long

    suspend fun startNetworkCardConnectTask(
        ssid: String,
        passwords: List<String>,
        mac: String?,
        name: String?,
        config: ConnectWifiTaskConfig,
    ): Long

    fun confirmSavedConfigurationConnectivityTest(
        sheetInstanceId: String,
        ssid: String,
        password: String,
        config: ConnectWifiTaskConfig,
    )

    fun consumeWifiQrNetwork()
    fun consumeConnectWifiSheetCloseRequest(requestId: Long)
    fun openWpsPin(ssid: String)
    fun clearMonitorHandshakeTestResult()
    fun exportMonitorDevicePcap(bssid: String, deviceMac: String, subtypeIds: Set<String>): String
    fun testMonitorHandshake(bssid: String, deviceMac: String, handshakeId: String, password: String)
    fun exportMonitorHandshakePcap(bssid: String, deviceMac: String, handshakeId: String): String
}

private const val CONFIRMATION_DIALOG_TEST_DELAY_MILLIS = 1_000L

@Composable
fun WifiListContent(
    state: WifiListPageState,
    actions: WifiListPageActions,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    onSaveHc22000: (content: String, fileName: String) -> Unit = { _, _ -> },
    onInlineConnectTaskChanged: (Long?) -> Unit = {},
) {
    val defaultActions = actions as? WifiListDefaultActions
    val wifiState = state.wifiState
    val deviceAssessments = state.deviceAssessments
    val savedWifiList = state.savedWifiList
    val modeState = state.modeState
    val handshakeTest = state.handshakeTest
    val currentTask = state.currentTask
    val displayMode = resolveWifiListDisplayMode(modeState?.mode, currentTask)
    val pageExtension = state.extension
    val displayedTask = state.displayedTask
    val connectWifiSheetCloseRequest = state.connectWifiSheetCloseRequest
    val capturedAccessPoints = modeState?.monitorStatistics?.accessPoints.orEmpty()
    val selectedMode = displayMode.mode
    val extensionMode = pageExtension != null
    val scannedWifiNetwork = state.scannedWifiNetwork
    var selectedSsid by rememberSaveable { mutableStateOf<String?>(null) }
    var showWifiDetailSheet by rememberSaveable { mutableStateOf(false) }
    var connectSheetContent by remember { mutableStateOf<ConnectWifiSheetContent?>(null) }
    var inlineConnectTaskId by remember { mutableStateOf<Long?>(null) }
    var dismissConnectSheet by remember { mutableStateOf(false) }
    var isSubmittingTask by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(scannedWifiNetwork) {
        scannedWifiNetwork?.let { network ->
            val supported = defaultActions ?: return@let
            dismissConnectSheet = false
            connectSheetContent = ConnectWifiSheetContent.Network(
                ssid = network.ssid,
                hasSavedConfiguration = savedWifiList?.networks.orEmpty().any { it.SSID?.removeSurrounding("\"") == network.ssid },
                allowNetworkCardTest = selectedMode == WifiMode.NORMAL,
                initialPassword = network.password,
            )
            supported.consumeWifiQrNetwork()
        }
    }
    val connectSheetInstanceId = remember(connectSheetContent != null) {
        java.util.UUID.randomUUID().toString()
    }

    LaunchedEffect(connectWifiSheetCloseRequest?.id) {
        connectWifiSheetCloseRequest?.let { request ->
            val supported = defaultActions ?: return@let
            if (request.sheetInstanceId == connectSheetInstanceId) {
                dismissConnectSheet = true
                isSubmittingTask = false
            }
            supported.consumeConnectWifiSheetCloseRequest(request.id)
        }
    }

    // WifiState 与 SavedWifiList 是两种同级数据：
    // 扫描结果只来自 Enabled，已保存配置只来自独立的 SavedWifiList。
    val scanResults: List<ScanResult> = wifiState.scanResults
    val savedNetworks: List<WifiConfiguration> =
        savedWifiList?.networks ?: emptyList()
    val connection = wifiState.connection

    // 设备计数和网速更新不改变列表分组，只以接入点元数据参与列表合并。
    val capturedMetadata = remember(capturedAccessPoints) {
        capturedAccessPoints.map { it.copy(devices = emptyList()) }
    }
    val prioritizedNetworkIds = pageExtension?.prioritizedNetworkIds.orEmpty()
    val groups = remember(scanResults, savedNetworks, connection, capturedMetadata, selectedMode,
        extensionMode, prioritizedNetworkIds) {
        val scanned = MergedWifiGroup.buildFrom(
            results = scanResults,
            savedWifiList = savedNetworks,
            connection = connection,
            capturedAccessPoints = if (selectedMode == WifiMode.MONITOR) capturedMetadata else emptyList(),
        )
        if (!extensionMode) scanned else {
            val missing = prioritizedNetworkIds.filter { id -> scanned.none { it.ssid == id } }
                .distinct().map { id ->
                MergedWifiGroup(id, emptyList(), savedNetworks.filter { it.SSID?.removeSurrounding("\"") == id }, null, null)
            }
            val all = scanned + missing
            prioritizedNetworkIds.distinct().mapNotNull { id -> all.firstOrNull { it.ssid == id } } +
                scanned.filter { group -> group.ssid !in prioritizedNetworkIds }
        }
    }.distinctBy { it.ssid }
    LaunchedEffect(extensionMode, prioritizedNetworkIds.size) {
        if (extensionMode && prioritizedNetworkIds.isNotEmpty()) listState.animateScrollToItem(0)
    }
    val handshakeDevicesBySsid = remember(capturedAccessPoints, selectedMode) {
        if (selectedMode != WifiMode.MONITOR) {
            emptyMap()
        } else {
            capturedAccessPoints.asSequence()
                .groupBy { it.ssid.orEmpty() }
                .mapValues { (_, accessPoints) ->
                    accessPoints.asSequence().flatMap { it.devices.asSequence() }
                        .filter { it.handshakes.isNotEmpty() }
                        .distinctBy { it.mac.lowercase() }.count()
                }
        }
    }
    val discoveredHiddenNameCount = remember(capturedAccessPoints, scanResults, selectedMode) {
        if (selectedMode != WifiMode.MONITOR) {
            0
        } else {
            val hiddenScanBssids = scanResults.asSequence()
                .filter { it.SSID.isNullOrEmpty() }
                .mapNotNull { it.BSSID?.lowercase() }
                .toSet()
            capturedAccessPoints.asSequence()
                .filter {
                    !it.ssid.isNullOrBlank() &&
                        (it.ssidVisibility == MonitorSsidVisibility.HIDDEN ||
                            (it.ssidVisibility != MonitorSsidVisibility.VISIBLE &&
                                it.bssid.lowercase() in hiddenScanBssids))
                }
                .distinctBy { it.bssid.lowercase() }
                .count()
        }
    }
    val selectedGroup = selectedSsid?.let { ssid ->
        groups.firstOrNull { it.ssid == ssid }
    }

    LaunchedEffect(selectedSsid, selectedGroup) {
        if (showWifiDetailSheet && selectedSsid != null && selectedGroup == null) {
            showWifiDetailSheet = false
            selectedSsid = null
        }
    }

    val placeholders = buildList {
        if (groups.isEmpty()) add(WifiListPlaceholder.EMPTY)
    }

    Column(modifier = modifier.fillMaxSize()) {
        when {
            !extensionMode && (wifiState as? WifiState.System)?.data is SystemScanData.Disabled -> WifiDisabledContent(
                onEnableWifi = { defaultActions?.setWifiEnabled(true) },
            )

            wifiState.hasData || extensionMode -> LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = contentPadding,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(placeholders, key = { "wifi-empty" }) { placeholder ->
                    when (placeholder) {
                        WifiListPlaceholder.EMPTY -> WifiEmptyContent(modifier = Modifier.fillParentMaxSize())
                    }
                }
                groups.forEach { group ->
                    item(key = group.ssid) {
                        val itemExtension = pageExtension?.item(group)
                        Column(Modifier.animateItem()) {
                        WifiGroupCard(
                                group = group,
                                assessments = group.networks.mapNotNull { deviceAssessments[it.BSSID?.lowercase()] },
                                handshakeDeviceCount = handshakeDevicesBySsid[group.ssid] ?: 0,
                                discoveredHiddenNameCount =
                                    discoveredHiddenNameCount.takeIf { group.ssid.isBlank() } ?: 0,
                                extension = itemExtension,
                                allowWpsPin = selectedMode == WifiMode.NORMAL && !extensionMode,
                                monitorMode = selectedMode == WifiMode.MONITOR,
                                onClick = {
                                    selectedSsid = group.ssid
                                    showWifiDetailSheet = true
                                },
                                onConnect = {
                                    if (defaultActions != null) {
                                        dismissConnectSheet = false
                                        connectSheetContent = ConnectWifiSheetContent.Network(
                                            ssid = group.ssid,
                                            hasSavedConfiguration = group.savedWifiList.isNotEmpty(),
                                            allowNetworkCardTest = selectedMode == WifiMode.NORMAL,
                                        )
                                    }
                                },
                                onWpsPin = { defaultActions?.openWpsPin(group.ssid) },
                                onDisconnect = {
                                    group.connection?.networkId?.let { defaultActions?.disconnectCurrentNetwork(it) }
                                },
                                onUpdateConfig = { networkId, patch ->
                                    defaultActions?.updateWifiConfig(networkId, patch)
                                },
                                footer = itemExtension?.footer,
                        )
                        }
                    }
                }
                pageExtension?.bottomAction?.let { action -> item(key = "extension-bottom-action") {
                    TextButton(action.text, action.onClick, Modifier.fillMaxWidth())
                }
                }
            }
            else -> Box(modifier = Modifier.fillMaxSize())
        }
    }

    selectedGroup?.takeIf { selectedSsid != null }?.let { group ->
        WifiDetailSheet(
            show = showWifiDetailSheet,
            group = group,
            deviceAssessments = deviceAssessments,
            onDismiss = { showWifiDetailSheet = false },
            onDismissFinished = {
                showWifiDetailSheet = false
                selectedSsid = null
            },
            capturedAccessPoints = capturedAccessPoints.filter { ap ->
                group.networks.any { it.BSSID.equals(ap.bssid, ignoreCase = true) } ||
                    group.virtualAccessPoint?.bssid.equals(ap.bssid, ignoreCase = true) ||
                    // 扫描列表里已消失、但抓包仍在记录的同名接入点，一并合并展示
                    (group.ssid.isNotBlank() && ap.ssid == group.ssid)
            },
            deviceDetailContent = { accessPoint, device ->
                val bssid = accessPoint.bssid
                val mac = device.mac
                MonitorDeviceDetailSheet(
                    accessPoint = accessPoint,
                    device = device,
                    savedNetworks = savedNetworks,
                    handshakeTest = handshakeTest,
                    onClearHandshakeTestResult = { defaultActions?.clearMonitorHandshakeTestResult() },
                    onDismiss = { showWifiDetailSheet = false },
                    onExport = { defaultActions?.exportMonitorDevicePcap(bssid, mac, it).orEmpty() },
                    onTestHandshake = { id, password -> defaultActions?.testMonitorHandshake(bssid, mac, id, password) },
                    onExportHandshake = { id -> defaultActions?.exportMonitorHandshakePcap(bssid, mac, id).orEmpty() },
                    onSaveHc22000 = onSaveHc22000,
                    renderSheet = false,
                )
            },
        )
    }

    connectSheetContent?.let { content ->
        val supported = defaultActions ?: return@let
        ConnectWifiTaskSheet(
            content = content,
            trackedTask = displayedTask?.takeIf { it.snapshot.taskId == inlineConnectTaskId },
            isSubmitting = isSubmittingTask,
            dismissRequested = dismissConnectSheet,
            onSubmit = { submission ->
                val savedConfigurationTest =
                    submission as? ConnectWifiSheetSubmission.TestConnectivity
                val network = content as? ConnectWifiSheetContent.Network
                if (
                    savedConfigurationTest != null &&
                    network?.hasSavedConfiguration == true
                ) {
                    scope.launch {
                        delay(
                            CONFIRMATION_DIALOG_TEST_DELAY_MILLIS,
                        )
                        supported.confirmSavedConfigurationConnectivityTest(
                            sheetInstanceId = connectSheetInstanceId,
                            ssid = network.ssid,
                            password = savedConfigurationTest.password,
                            config = savedConfigurationTest.config,
                        )
                    }
                } else if (!isSubmittingTask) {
                    isSubmittingTask = true
                    scope.launch {
                        when (submission) {
                            is ConnectWifiSheetSubmission.UseSavedNetwork -> {
                                val configuration = content as? ConnectWifiSheetContent.Configuration
                                if (configuration != null) {
                                    runCatching {
                                        supported.startSavedNetworkConnectTask(
                                            networkId = configuration.networkId,
                                            type = ConnectWifiTaskType.USE_SAVED_NETWORK,
                                            config = submission.config,
                                        )
                                    }.onSuccess { taskId ->
                                        inlineConnectTaskId = taskId
                                        onInlineConnectTaskChanged(taskId)
                                        connectSheetContent = ConnectWifiSheetContent.Task
                                    }
                                }
                            }
                            is ConnectWifiSheetSubmission.TestConnectivity -> {
                                val network = content as? ConnectWifiSheetContent.Network
                                if (network != null) {
                                    runCatching {
                                        supported.startTemporaryNetworkConnectTask(
                                            ssid = network.ssid,
                                            password = submission.password,
                                            config = submission.config,
                                        )
                                    }.onSuccess { taskId ->
                                        inlineConnectTaskId = taskId
                                        onInlineConnectTaskChanged(taskId)
                                        connectSheetContent = ConnectWifiSheetContent.Task
                                    }
                                }
                            }
                            is ConnectWifiSheetSubmission.NetworkCardTest -> {
                                val network = content as? ConnectWifiSheetContent.Network
                                if (network != null) {
                                    runCatching {
                                        supported.startNetworkCardConnectTask(
                                            ssid = network.ssid,
                                            passwords = submission.passwords,
                                            mac = submission.mac,
                                            name = submission.name,
                                            config = submission.config,
                                        )
                                    }.onSuccess { taskId ->
                                        inlineConnectTaskId = taskId
                                        onInlineConnectTaskChanged(taskId)
                                        connectSheetContent = ConnectWifiSheetContent.Task
                                    }
                                }
                            }
                            is ConnectWifiSheetSubmission.SaveOnly -> {
                                val network = content as? ConnectWifiSheetContent.Network
                                if (network != null) {
                                    runCatching {
                                        supported.saveWifiNetwork(network.ssid, submission.password)
                                    }.onSuccess {
                                        dismissConnectSheet = true
                                    }
                                }
                            }
                            is ConnectWifiSheetSubmission.SaveAndConnect -> {
                                val network = content as? ConnectWifiSheetContent.Network
                                if (network != null) {
                                    runCatching {
                                        val networkId = supported.saveWifiNetwork(
                                            network.ssid,
                                            submission.password,
                                        )
                                        supported.startSavedNetworkConnectTask(
                                            networkId = networkId,
                                            type = ConnectWifiTaskType.CONNECT_TO_NETWORK,
                                            config = submission.config,
                                        )
                                    }.onSuccess { taskId ->
                                        inlineConnectTaskId = taskId
                                        onInlineConnectTaskChanged(taskId)
                                        connectSheetContent = ConnectWifiSheetContent.Task
                                    }
                                }
                            }
                        }
                        isSubmittingTask = false
                    }
                }
            },
            onStop = actions::stopDisplayedTask,
            onDismiss = {
                if (inlineConnectTaskId != null) actions.closeDisplayedTask()
                inlineConnectTaskId = null
                onInlineConnectTaskChanged(null)
                connectSheetContent = null
                dismissConnectSheet = false
                isSubmittingTask = false
            },
        )
    }

}

@Composable
internal fun RunningTaskCard(
    taskId: Long,
    stage: String,
    onClick: () -> Unit,
    title: String = "任务运行中 · #$taskId",
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = onClick,
        colors = CardDefaults.defaultColors(
            color = MiuixTheme.colorScheme.primaryContainer,
            contentColor = MiuixTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.headline2,
                )
                Text(
                    text = stage,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.72f),
                )
            }
        }
    }
}

private fun String.toTaskStageText(): String = when (this) {
    "ROUTER_COMMUNICATION" -> "与路由器建立通信"
    "WPA_HANDSHAKE_1_OF_4" -> "WPA 握手 1/4"
    "WPA_HANDSHAKE_2_OF_4" -> "WPA 握手 2/4"
    "WPA_HANDSHAKE_3_OF_4" -> "WPA 握手 3/4"
    "WPA_HANDSHAKE_4_OF_4" -> "WPA 握手 4/4"
    "IP_NEGOTIATION" -> "获取 IP 地址"
    else -> "加载中"
}

@Composable
private fun WifiEmptyContent(
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Rounded.Inbox,
                contentDescription = null,
                modifier = Modifier.size(96.dp),
                tint = MiuixTheme.colorScheme.dividerLine,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "空空如也",
                style = MiuixTheme.textStyles.body1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
internal fun WifiDisabledContent(
    onEnableWifi: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "WiFi 未开启",
                color = MiuixTheme.colorScheme.onSurface,
                style = MiuixTheme.textStyles.title1,
                textAlign = TextAlign.Center,
            )

            Spacer(
                modifier = Modifier.height(8.dp),
            )

            Text(
                text = "开启 WiFi 后即可扫描附近的无线网络",
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                style = MiuixTheme.textStyles.body2,
                textAlign = TextAlign.Center,
            )

            Spacer(
                modifier = Modifier.height(24.dp),
            )

            TextButton(
                text = "开启 WiFi",
                onClick = onEnableWifi,
                colors = top.yukonga.miuix.kmp.basic.ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

private fun MonitorDevice.hasCompleteSuccessfulHandshake(): Boolean = handshakes.any { record ->
    record.status == MonitorHandshakeStatus.SUCCESS &&
        record.captureQuality == MonitorHandshakeCaptureQuality.COMPLETE
}

private enum class WifiGroupTagKind { EXTENSION, CONNECTED, WPS, PIN, WPS_RISK, ACCESS_POINTS, SAVED, HANDSHAKES, HIDDEN_NAMES }

private data class WifiGroupTag(
    val kind: WifiGroupTagKind,
    val text: String,
    val style: TagStyle = TagStyle.Secondary,
    val icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
)

// ── 单个 Wi-Fi 卡片 ───────────────────────────────────────────────────────────

@Composable
internal fun WifiGroupCard(
    group: MergedWifiGroup,
    assessments: List<WifiDeviceAssessment>,
    handshakeDeviceCount: Int,
    discoveredHiddenNameCount: Int,
    extension: WifiListItemExtension? = null,
    allowWpsPin: Boolean = false,
    monitorMode: Boolean = false,
    modifier: Modifier = Modifier,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    onClick: () -> Unit,
    onConnect: () -> Unit,
    onAppendConnection: (() -> Unit)? = null,
    onWpsPin: () -> Unit = {},
    onDisconnect: () -> Unit = {},
    onManageConfig: ((Int) -> Unit)? = null,
    onConnectSaved: ((Int) -> Unit)? = null,
    routedPin: Boolean = false,
    onUpdateConfig: (networkId: Int, patch: WifiConfigPatch) -> Unit = { _, _ -> },
) {
    val isConnected = group.isConnected
    val levelIndex = group.signalDbm?.let {
        android.net.wifi.WifiManager.calculateSignalLevel(it, 5)
    } ?: 0
    val backgroundColor by animateColorAsState(
        targetValue = if (isConnected) {
            MiuixTheme.colorScheme.primaryContainer
        } else {
            Color.Transparent
        },
        label = "WifiCardBackground",
    )
    val contentColor by animateColorAsState(
        targetValue = if (isConnected) {
            MiuixTheme.colorScheme.onPrimaryContainer
        } else {
            MiuixTheme.colorScheme.onSurface
        },
        label = "WifiCardContent",
    )

    val tags = buildList {
        extension?.labels.orEmpty().forEach { label ->
            add(WifiGroupTag(WifiGroupTagKind.EXTENSION, label.text, label.style, label.icon))
        }
        if (isConnected) add(WifiGroupTag(WifiGroupTagKind.CONNECTED, "已连接"))
        if (group.networks.any { it.supportsWps() }) add(WifiGroupTag(WifiGroupTagKind.WPS, "WPS"))
        if (group.networks.any { it.supportsWpsPin() }) add(WifiGroupTag(WifiGroupTagKind.PIN, "PIN", TagStyle.Secondary))
        if (assessments.any { it.potentiallyVulnerable }) {
            add(WifiGroupTag(WifiGroupTagKind.WPS_RISK, "WPS潜在风险", TagStyle.Tertiary, Icons.Rounded.WarningAmber))
        }
        if (group.accessPointCount > 1) {
            add(WifiGroupTag(WifiGroupTagKind.ACCESS_POINTS, group.accessPointCount.toString(), TagStyle.Tertiary, Icons.Default.Layers))
        }
        if (group.savedWifiList.isNotEmpty()) add(WifiGroupTag(WifiGroupTagKind.SAVED, "已保存", TagStyle.Primary))
        if (handshakeDeviceCount > 0) {
            add(WifiGroupTag(WifiGroupTagKind.HANDSHAKES, "成功握手${handshakeDeviceCount}台", TagStyle.Primary))
        }
        if (discoveredHiddenNameCount > 0) {
            add(WifiGroupTag(WifiGroupTagKind.HIDDEN_NAMES, "探测有名称${discoveredHiddenNameCount}个", TagStyle.Primary))
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(backgroundColor)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
        ) {
            WifiIcon(
                modifier = Modifier.size(28.dp),
                level = levelIndex,
                color = contentColor,
            )

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = group.displaySsid,
                        style = MiuixTheme.textStyles.body1,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        overflow = TextOverflow.Visible,
                        softWrap = true,
                    )
                    tags.forEach { tag ->
                        key(tag.kind, tag.text) {
                            when (tag.kind) {
                                WifiGroupTagKind.CONNECTED -> Row(verticalAlignment = Alignment.CenterVertically) {
                                    Spacer(Modifier.width(4.dp))
                                    Surface(
                                        shape = RoundedCornerShape(6.dp),
                                        color = contentColor.copy(alpha = 0.1f),
                                    ) {
                                        Text(
                                            text = tag.text,
                                            style = MiuixTheme.textStyles.footnote2,
                                            fontWeight = FontWeight.Medium,
                                            color = contentColor,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        )
                                    }
                                }
                                else -> TagItem(text = tag.text, style = tag.style, icon = tag.icon)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(2.dp))

                Text(
                    text = group.signalDisplay,
                    style = MiuixTheme.textStyles.footnote1,
                    lineHeight = 16.sp,
                    color = contentColor.copy(alpha = 0.7f),
                )
                extension?.status?.let { status ->
                    Text(
                        text = status.text,
                        style = MiuixTheme.textStyles.footnote1,
                        lineHeight = 16.sp,
                        color = if (status.positive)
                            MiuixTheme.colorScheme.primary else Color.Black,
                    )
                }
            }

            Spacer(Modifier.width(12.dp))
            WifiGroupCardActions(
                group = group,
                isConnected = isConnected,
                primaryAction = extension?.primaryAction,
                menuActions = extension?.menuActions.orEmpty(),
                buttonContainerColor = MiuixTheme.colorScheme.primary.takeIf { isConnected },
                buttonContentColor = MiuixTheme.colorScheme.onPrimary.takeIf { isConnected },
                onConnect = onConnect,
                onAppendConnection = onAppendConnection,
                onDisconnect = onDisconnect,
                onOpenDetail = { onClick() },
                monitorMode = monitorMode,
                allowWpsPin = allowWpsPin,
                onWpsPin = onWpsPin,
                onManageConfig = onManageConfig,
                onConnectSaved = onConnectSaved,
                routedPin = routedPin,
                onUpdateConfig = onUpdateConfig,
            )
        }

        footer?.invoke(this)
        }
    }
}
