@file:Suppress("DEPRECATION")

package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.net.wifi.WifiConfiguration
import android.widget.Toast

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import io.github.bszapp.wifitoolbox.ui.component.PreviewSheetHost
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.wifiDetailColors
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private enum class DeviceSheetPage {
    DETAILS,
    EXPORT,
}

// ── 预览 ─────────────────────────────────────────────────────────────────────

/** 预览共用假数据：一个 WPA2 接入点 + 一台带帧统计、握手记录与实时速率的设备。 */
internal fun previewMonitorAccessPoint(): MonitorAccessPoint {
    val device = MonitorDevice(
        mac = "F0:9F:C2:11:22:33",
        name = "Redmi Note 12T Pro",
        frameGroups = listOf(
            MonitorFrameGroupStatistics(
                id = "mgmt",
                displayName = "管理帧",
                packetCount = 1_524,
                byteCount = 228_600,
                subtypes = listOf(
                    MonitorFrameSubtypeStatistics("beacon", "Beacon", 820, 123_000),
                    MonitorFrameSubtypeStatistics("probe", "Probe 请求/响应", 404, 61_200),
                    MonitorFrameSubtypeStatistics("auth", "认证帧", 300, 44_400),
                ),
            ),
            MonitorFrameGroupStatistics(
                id = "data",
                displayName = "数据帧",
                packetCount = 52_380,
                byteCount = 42_117_440,
                subtypes = listOf(
                    MonitorFrameSubtypeStatistics("qos", "QoS 数据", 48_220, 38_510_080),
                    MonitorFrameSubtypeStatistics("eapol", "EAPOL", 4_160, 3_607_360),
                ),
            ),
        ),
        handshakes = listOf(
            MonitorHandshakeRecord(
                id = "hs-1",
                startUnixMillis = System.currentTimeMillis() - 96_000,
                durationMillis = 1_250,
                status = MonitorHandshakeStatus.SUCCESS,
                canValidate = true,
                captureQuality = MonitorHandshakeCaptureQuality.COMPLETE,
                capturedSteps = MonitorHandshakeStep.entries,
                m2AttemptCount = 1,
                exportPacketCount = 118,
                hc22000 = "WPA*01*806b21b85145dbee0a6fd75f21fab66a*1c3a60445566*" +
                    "f09fc2112233*4368696e614e65742d486f6d652d3547***\n" +
                    "WPA*02*10b54d6a130e1d1d048eeadd543a50d2*1c3a60445566*" +
                    "f09fc2112233*4368696e614e65742d486f6d652d3547*" +
                    "1111111111111111111111111111111111111111111111111111111111111111*" +
                    "0103005f02010a00200102030405060708" +
                    "2222222222222222222222222222222222222222222222222222222222222222" +
                    "0000000000000000000000000000000000000000000000000000000000000000" +
                    "10b54d6a130e1d1d048eeadd543a50d20000*02",
                capturedPacketTypes = listOf(
                    MonitorHandshakePacketType.EAPOL1,
                    MonitorHandshakePacketType.EAPOL2,
                    MonitorHandshakePacketType.EAPOL3,
                    MonitorHandshakePacketType.EAPOL4,
                ),
            ),
            MonitorHandshakeRecord(
                id = "hs-2",
                startUnixMillis = System.currentTimeMillis() - 42_000,
                durationMillis = null,
                status = MonitorHandshakeStatus.FAILED,
                canValidate = false,
                failedAtStep = MonitorHandshakeStep.EAPOL_MESSAGE_2,
                failureReason = MonitorHandshakeFailureReason.M2_RETRY_LIMIT_EXCEEDED,
                m2AttemptCount = 5,
            ),
        ),
        realtime = MonitorDeviceRealtime(
            uploadBytesPerSecond = 128_400,
            downloadBytesPerSecond = 2_148_000,
            signal = MonitorSignalStatistics(
                latestDbm = -54,
                averageDbm = -56.5f,
                minimumDbm = -71,
                maximumDbm = -48,
                sampleCount = 132,
                lastSeenUnixMillis = System.currentTimeMillis() - 4_000,
            ),
        ),
        protocol = MonitorDeviceProtocol.WPA2_PSK,
        decryptionStatus = MonitorDecryptionStatus.READY,
        communicationCount = 26,
        parsedCommunicationCount = 14,
    )
    return MonitorAccessPoint(
        bssid = "1C:3A:60:44:55:66",
        ssid = "ChinaNet-Home-5G",
        ssidVisibility = MonitorSsidVisibility.VISIBLE,
        securityProtocols = listOf(MonitorSecurityProtocol.WPA2),
        signal = MonitorSignalStatistics(
            latestDbm = -52,
            averageDbm = -55.0f,
            minimumDbm = -69,
            maximumDbm = -47,
            sampleCount = 240,
            lastSeenUnixMillis = System.currentTimeMillis() - 2_000,
        ),
        devices = listOf(device),
    )
}

@Preview(name = "监听模式 · 设备详情", showBackground = true, widthDp = 411, heightDp = 891)
@Composable
internal fun MonitorDeviceDetailSheetPreview() {
    val accessPoint = previewMonitorAccessPoint()
    PreviewSheetHost {
        MonitorDeviceDetailSheet(
            accessPoint = accessPoint,
            device = accessPoint.devices.first(),
            savedNetworks = emptyList(),
            handshakeTest = MonitorHandshakeTestUiState(),
            onClearHandshakeTestResult = {},
            onDismiss = {},
            onExport = {},
            onTestHandshake = { _, _ -> },
            onExportHandshake = { "" },
            onSaveHc22000 = { _, _ -> },
        )
    }
}

@Preview(name = "监听模式 · 校验握手包", showBackground = true, widthDp = 411, heightDp = 891)
@Composable
internal fun MonitorDeviceDetailSheetHandshakeTestPreview() {
    val accessPoint = previewMonitorAccessPoint()
    val device = accessPoint.devices.first()
    PreviewSheetHost {
        MonitorDeviceDetailSheet(
            accessPoint = accessPoint,
            device = device,
            savedNetworks = emptyList(),
            handshakeTest = MonitorHandshakeTestUiState(),
            onClearHandshakeTestResult = {},
            onDismiss = {},
            onExport = {},
            onTestHandshake = { _, _ -> },
            onExportHandshake = { "" },
            onSaveHc22000 = { _, _ -> },
            initialHandshakeId = device.handshakes.first().id,
            initialHandshakeAction = MonitorHandshakeAction.TEST,
        )
    }
}

internal data class Hc22000Entry(
    val format: String,
    val kind: String,
    val value: String,
)

internal fun hc22000Entries(raw: String?): List<Hc22000Entry> =
    raw?.lineSequence()
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.mapNotNull { line ->
            val fields = line.split('*')
            if (fields.size != 9 || fields[0] != "WPA") return@mapNotNull null
            when (fields[1]) {
                "01" -> Hc22000Entry("WPA*01", "PMKID", line)
                "02" -> Hc22000Entry("WPA*02", "EAPOL", line)
                else -> null
            }
        }
        ?.sortedBy { it.format }
        ?.toList()
        .orEmpty()

internal fun validateHc22000Password(line: String, password: String): Boolean? =
    if (password.length >= 8) {
        runCatching { Hc22000Validator.validate(line, password) }.getOrDefault(false)
    } else {
        null
    }

internal enum class MonitorHandshakeAction {
    TEST,
    EXPORT,
}

@Composable
internal fun MonitorDeviceDetailSheet(
    accessPoint: MonitorAccessPoint,
    device: MonitorDevice,
    savedNetworks: List<WifiConfiguration>,
    handshakeTest: MonitorHandshakeTestUiState,
    onClearHandshakeTestResult: () -> Unit,
    onDismiss: () -> Unit,
    onExport: ((Set<String>) -> Unit)?,
    onTestHandshake: ((handshakeId: String, password: String) -> Unit)?,
    onExportHandshake: ((handshakeId: String) -> Unit)?,
    onSaveHc22000: (content: String, fileName: String) -> Unit,
    showDeviceDetails: Boolean = true,
    renderSheet: Boolean = true,
    initialHandshakeId: String? = null,
    initialHandshakeAction: MonitorHandshakeAction? = null,
    onOpenCommunication: ((String, String) -> Unit)? = null,
    onInitialActionFinished: () -> Unit = {},
) {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val clipboardManager = LocalClipboardManager.current
    val safeBottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    val bottomPadding = 12.dp + safeBottom
    val expandedGroups = remember(accessPoint.bssid, device.mac) {
        mutableStateMapOf<String, Boolean>()
    }
    var page by remember(accessPoint.bssid, device.mac) { mutableStateOf(DeviceSheetPage.DETAILS) }
    var selectedSubtypeIds by remember(accessPoint.bssid, device.mac) {
        mutableStateOf(emptySet<String>())
    }
    val totalPacketCount = device.frameGroups.sumOf(MonitorFrameGroupStatistics::packetCount)
    val totalByteCount = device.frameGroups.sumOf(MonitorFrameGroupStatistics::byteCount)
    val hasPskHandshake = device.handshakes.any { it.canValidate || !it.hc22000.isNullOrBlank() }
    val savedConfiguration = remember(savedNetworks, accessPoint.ssid, accessPoint.securityProtocols, hasPskHandshake) {
        findSavedWpaPskConfiguration(accessPoint, savedNetworks, hasPskHandshake)
    }
    val savedHandshakePassword = savedConfiguration
        ?.preSharedKey
        ?.removeSurrounding("\"")
        ?.takeUnless { it == "*" }
        .orEmpty()
    var handshakeTestTarget by remember(accessPoint.bssid, device.mac) {
        mutableStateOf<MonitorHandshakeRecord?>(null)
    }
    var handshakeTestPassword by remember(accessPoint.bssid, device.mac) {
        mutableStateOf("")
    }
    var handshakeTestPasswordEdited by remember(accessPoint.bssid, device.mac) {
        mutableStateOf(false)
    }
    var handshakeExportTarget by remember(accessPoint.bssid, device.mac) {
        mutableStateOf<MonitorHandshakeRecord?>(null)
    }

    LaunchedEffect(initialHandshakeId, initialHandshakeAction) {
        val handshakeId = initialHandshakeId ?: return@LaunchedEffect
        val action = initialHandshakeAction ?: return@LaunchedEffect
        val record = device.handshakes.firstOrNull { it.id == handshakeId }
            ?: return@LaunchedEffect
        when (action) {
            MonitorHandshakeAction.TEST -> {
                handshakeTestPassword = savedHandshakePassword
                handshakeTestPasswordEdited = false
                handshakeTestTarget = record
            }
            MonitorHandshakeAction.EXPORT -> {
                handshakeExportTarget = record
            }
        }
    }

    LaunchedEffect(handshakeTest.outcome) {
        if (handshakeTest.outcome == MonitorHandshakeTestOutcome.FAILED) {
            onClearHandshakeTestResult()
            onInitialActionFinished()
        }
    }

    val frameTypes = device.frameGroups.flatMap { it.subtypes }.map { it.id }.toSet()
    val selectedTypes = selectedSubtypeIds.intersect(frameTypes)
    val deviceDetailsContent: @Composable () -> Unit = {
        val listState = key(page) { androidx.compose.foundation.lazy.rememberLazyListState() }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .scrollEndHaptic()
                .overScrollVertical(),
            contentPadding = PaddingValues(bottom = bottomPadding),
            verticalArrangement = Arrangement.spacedBy(if (page == DeviceSheetPage.DETAILS) 7.dp else 12.dp),
        ) {
            when (page) {
                DeviceSheetPage.DETAILS -> {
                    item {
                        MonitorDeviceTrafficDiagram(accessPoint, device)
                    }
                    item {
                        DeviceSummary(device, totalByteCount, totalPacketCount,
                            onExport = if (onExport == null || frameTypes.isEmpty()) null else ({
                                selectedSubtypeIds = frameTypes
                                page = DeviceSheetPage.EXPORT
                            }),
                            onOpen = onOpenCommunication?.let { open ->
                                {
                                    onDismiss()
                                    open(accessPoint.bssid, device.mac)
                                }
                            })
                    }
                    item {
                        DeviceFrameBreakdown(device.frameGroups, expandedGroups)
                    }
                    item {
                        SmallTitle(text = "握手包")
                        HandshakeRecordsCard(
                            records = device.handshakes,
                            testing = handshakeTest.requestId != null,
                            allowTest = onTestHandshake != null,
                            allowExport = onExportHandshake != null,
                            details = { record -> HandshakeDetailsCard(accessPoint, device, record) },
                            onTest = { record ->
                                handshakeTestPassword = savedHandshakePassword
                                handshakeTestPasswordEdited = false
                                handshakeTestTarget = record
                            },
                            onExport = { record ->
                                handshakeExportTarget = record
                            },
                        )
                    }
                }

                DeviceSheetPage.EXPORT -> {
                    item {
                        Text(
                            text = "按类型导出PCAP，已选${selectedTypes.size}种帧",
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            style = MiuixTheme.textStyles.body2,
                        )
                    }
                    item {
                        Card {
                            BasicComponent(
                                title = "全部数据",
                                onClick = { selectedSubtypeIds = if (selectedTypes == frameTypes) emptySet() else frameTypes },
                                startAction = {
                                    Checkbox(state = when {
                                        selectedTypes.isEmpty() -> ToggleableState.Off
                                        selectedTypes == frameTypes -> ToggleableState.On
                                        else -> ToggleableState.Indeterminate
                                    }, onClick = null, modifier = Modifier.padding(end = 12.dp))
                                },
                                endActions = {
                                    FrameStatisticsValues(totalByteCount, totalPacketCount)
                                },
                            )
                        }
                    }
                    item {
                        FrameGroupList(
                            groups = device.frameGroups,
                            expandedGroups = expandedGroups,
                            selectedSubtypeIds = selectedTypes,
                            onSelectedSubtypeIdsChange = { selectedSubtypeIds = it },
                        )
                    }
                    item {
                        Row(modifier = Modifier.fillMaxWidth()) {
                            TextButton(
                                text = "返回",
                                onClick = { page = DeviceSheetPage.DETAILS },
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(20.dp))
                            TextButton(
                                text = "导出",
                                onClick = { onExport?.invoke(selectedTypes) },
                                enabled = selectedTypes.isNotEmpty(),
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.textButtonColorsPrimary(),
                            )
                        }
                    }
                }
            }
        }
    }
    if (renderSheet) {
        SingleOverlayBottomSheet(
            show = showDeviceDetails,
            title = when (page) {
                DeviceSheetPage.DETAILS -> "设备详情"
                DeviceSheetPage.EXPORT -> "导出PCAP"
            },
            allowDismiss = true,
            enableNestedScroll = true,
            renderInRootScaffold = true,
            onDismissRequest = onDismiss,
            content = deviceDetailsContent,
        )
    } else if (showDeviceDetails) {
        deviceDetailsContent()
    }

    val activeHandshakeTestTarget = handshakeTestTarget?.let { selected ->
        device.handshakes.firstOrNull { it.id == selected.id } ?: selected
    }
    LaunchedEffect(activeHandshakeTestTarget?.id, savedHandshakePassword) {
        if (
            activeHandshakeTestTarget != null &&
            !handshakeTestPasswordEdited &&
            handshakeTestPassword.isEmpty() &&
            savedHandshakePassword.isNotEmpty()
        ) {
            handshakeTestPassword = savedHandshakePassword
        }
    }
    val handshakeTestMaxHeight = minOf(
        520.dp,
        LocalWindowInfo.current.containerDpSize.height * 0.72f,
    )
    OverlayDialog(
        show = activeHandshakeTestTarget != null,
        title = "校验&保存",
        summary = "输入密码可显示是否正确，也可以保存/运行hc22000格式的握手数据",
        onDismissRequest = {
            handshakeTestTarget = null
            handshakeTestPassword = ""
            handshakeTestPasswordEdited = false
            if (initialHandshakeAction != null) onInitialActionFinished()
        },
        content = {
            io.github.bszapp.wifitoolbox.ui.component.ImmediateContent(
                targetState = activeHandshakeTestTarget,
                contentKey = { it?.id },
                label = "monitor-handshake-test-target",
            ) { target ->
                if (target != null) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = handshakeTestMaxHeight)
                            .verticalScroll(rememberScrollState())
                            .scrollEndHaptic()
                            .overScrollVertical(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val entries = hc22000Entries(target.hc22000)
                        if (entries.isEmpty()) {
                            Text(
                                text = "暂无可校验的数据",
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                style = MiuixTheme.textStyles.body2,
                            )
                        }
                        entries.forEach { entry ->
                            Hc22000EntryCard(
                                entry = entry,
                                password = handshakeTestPassword,
                                onRun = {
                                    handshakeTestTarget = null
                                    handshakeTestPassword = ""
                                    handshakeTestPasswordEdited = false
                                    if (initialHandshakeAction != null) onInitialActionFinished()
                                    onDismiss()
                                    navigator.push(Route.HashcatRun(entry.value))
                                },
                                onSave = {
                                    onSaveHc22000(
                                        entry.value,
                                        "${target.startUnixMillis}-${entry.format}.hc22000",
                                    )
                                },
                                onCopy = {
                                    clipboardManager.setText(AnnotatedString(entry.value))
                                    Toast.makeText(context, "已复制到剪贴板", Toast.LENGTH_SHORT).show()
                                },
                            )
                        }
                        TextField(
                            value = handshakeTestPassword,
                            onValueChange = {
                                handshakeTestPasswordEdited = true
                                handshakeTestPassword = it
                            },
                            modifier = Modifier.fillMaxWidth(),
                            label = "密码",
                            maxLines = 1,
                        )
                        TextButton(
                            text = "关闭",
                            onClick = {
                                handshakeTestTarget = null
                                handshakeTestPassword = ""
                                handshakeTestPasswordEdited = false
                                if (initialHandshakeAction != null) onInitialActionFinished()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
    )

    OverlayDialog(
        show = handshakeTest.outcome != null,
        title = when (handshakeTest.outcome) {
            MonitorHandshakeTestOutcome.MATCHED -> "校验通过"
            MonitorHandshakeTestOutcome.NOT_MATCHED -> "校验失败"
            else -> "握手包校验"
        },
        onDismissRequest = {
            onClearHandshakeTestResult()
            if (initialHandshakeAction != null) onInitialActionFinished()
        },
        content = {
            TextButton(
                text = "确定",
                onClick = {
                    onClearHandshakeTestResult()
                    if (initialHandshakeAction != null) onInitialActionFinished()
                },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        },
    )

    val exportTarget = handshakeExportTarget?.let { selected ->
        device.handshakes.firstOrNull { it.id == selected.id } ?: selected
    }
    val handshakeExportDetailsMaxHeight = minOf(
        360.dp,
        LocalWindowInfo.current.containerDpSize.height * 0.42f,
    )
    OverlayDialog(
        show = exportTarget != null,
        title = "确认导出握手包",
        summary = "将导出这一次连接过程中用于诊断和校验的必要 802.11 数据包。",
        onDismissRequest = {
            handshakeExportTarget = null
            if (initialHandshakeAction != null) onInitialActionFinished()
        },
        content = {
            io.github.bszapp.wifitoolbox.ui.component.ImmediateContent(
                targetState = exportTarget,
                contentKey = { it?.id },
                label = "monitor-handshake-export-target",
            ) { visibleExportTarget ->
            if (visibleExportTarget != null) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = handshakeExportDetailsMaxHeight)
                            .verticalScroll(rememberScrollState())
                            .scrollEndHaptic()
                            .overScrollVertical(),
                    ) {
                        HandshakeDetailsCard(accessPoint, device, visibleExportTarget)
                    }
                    Row(modifier = Modifier.fillMaxWidth()) {
                        TextButton(
                            text = "取消",
                            onClick = {
                                handshakeExportTarget = null
                                if (initialHandshakeAction != null) onInitialActionFinished()
                            },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(20.dp))
                        TextButton(
                            text = "导出",
                            onClick = {
                                onExportHandshake?.invoke(visibleExportTarget.id)
                                handshakeExportTarget = null
                                if (initialHandshakeAction != null) onInitialActionFinished()
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                }
            }
            }
        },
    )
}

@Composable
private fun Hc22000EntryCard(
    entry: Hc22000Entry,
    password: String,
    onRun: () -> Unit,
    onSave: () -> Unit,
    onCopy: () -> Unit,
) {
    val validation by produceState<Boolean?>(initialValue = null, entry.value, password) {
        value = withContext(Dispatchers.Default) {
            validateHc22000Password(entry.value, password)
        }
    }
    val passedColor = if (MiuixTheme.colorScheme.surface.luminance() > .5f) Color(0xFF238636) else Color(0xFF75D38A)
    Card {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(text = entry.format, style = MiuixTheme.textStyles.subtitle)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = entry.kind,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    style = MiuixTheme.textStyles.footnote1,
                )
            }
            Text(
                text = entry.value,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                style = MiuixTheme.textStyles.footnote2,
            )
            if (validation != null) {
                Text(
                    text = if (validation == true) "校验通过" else "校验失败",
                    color = if (validation == true) passedColor else MiuixTheme.colorScheme.error,
                    style = MiuixTheme.textStyles.body2,
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    text = "运行",
                    onClick = onRun,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
                Spacer(Modifier.width(8.dp))
                TextButton(
                    text = "保存",
                    onClick = onSave,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                TextButton(
                    text = "复制",
                    onClick = onCopy,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
internal fun HandshakeDetailsCard(accessPoint: MonitorAccessPoint, device: MonitorDevice, record: MonitorHandshakeRecord) {
    Card {
        BasicComponent(title = "网络名称", summary = accessPoint.ssid ?: monitorNetworkPlaceholder(accessPoint))
        BasicComponent(title = "接入点 MAC", summary = accessPoint.bssid)
        device.name?.let { BasicComponent(title = "设备名称", summary = it) }
        BasicComponent(title = "目标设备 MAC", summary = device.mac)
        BasicComponent(title = "开始时间", summary = formatHandshakeStartTime(record.startUnixMillis))
        if (record.status == MonitorHandshakeStatus.IN_PROGRESS) {
            BasicComponent(title = "用时", summary = "结束后计算")
        }
        record.durationMillis?.let { duration ->
            BasicComponent(title = "用时", summary = formatHandshakeDuration(duration))
            BasicComponent(title = "最后一个包", summary = formatHandshakeStartTime(record.startUnixMillis + duration))
        }
        BasicComponent(title = "握手结果", summary = handshakeStatusText(record))
        BasicComponent(title = "已捕获阶段", summary = record.capturedSteps.joinToString("、", transform = ::handshakeStepText).ifEmpty { "暂无" })
        val packetTypes = record.capturedPacketTypes.toSet()
        val normalPackets = listOf(
            "SSID 上下文（Beacon / Probe Response / Association）" to setOf(MonitorHandshakePacketType.SSID_CONTEXT),
            "Authentication 请求" to setOf(MonitorHandshakePacketType.AUTHENTICATION_REQUEST),
            "Authentication 响应" to setOf(MonitorHandshakePacketType.AUTHENTICATION_RESPONSE),
            "Association / Reassociation 请求" to setOf(MonitorHandshakePacketType.ASSOCIATION_REQUEST, MonitorHandshakePacketType.REASSOCIATION_REQUEST),
            "Association / Reassociation 响应" to setOf(MonitorHandshakePacketType.ASSOCIATION_RESPONSE, MonitorHandshakePacketType.REASSOCIATION_RESPONSE),
            "EAPOL M1" to setOf(MonitorHandshakePacketType.EAPOL1),
            "EAPOL M2" to setOf(MonitorHandshakePacketType.EAPOL2),
            "EAPOL M3" to setOf(MonitorHandshakePacketType.EAPOL3),
            "EAPOL M4" to setOf(MonitorHandshakePacketType.EAPOL4),
        )
        val capturedColor = if (MiuixTheme.colorScheme.surface.luminance() > .5f) Color(0xFF238636) else Color(0xFF75D38A)
        Text("正常握手过程的包类型", modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MiuixTheme.textStyles.body1)
        normalPackets.forEach { (label, types) ->
            val captured = types.any(packetTypes::contains)
            val color = if (captured) capturedColor else MiuixTheme.colorScheme.error
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (captured) Icons.Rounded.CheckCircle else Icons.Rounded.Cancel, null, Modifier.size(20.dp), tint = color)
                Spacer(Modifier.width(10.dp))
                Text(label, modifier = Modifier.weight(1f), style = MiuixTheme.textStyles.body2, color = color)
                Text(if (captured) "已捕获" else "未捕获", style = MiuixTheme.textStyles.footnote2, color = color)
            }
        }
        record.failedAtStep?.let { BasicComponent(title = "失败阶段", summary = handshakeStepText(it)) }
        BasicComponent(title = "M2 捕获次数", summary = record.m2AttemptCount.toString())
        BasicComponent(title = "导出包数量", summary = record.exportPacketCount.toString())
        record.hc22000?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.forEach { line ->
            val fields = line.split('*')
            if (fields.size != 9) return@forEach
            when (fields[1]) {
                "01" -> {
                    BasicComponent(title = "校验格式", summary = "HashcatHC22000WPA*01")
                    BasicComponent(title = "PMKID", summary = fields[2])
                }
                "02" -> {
                    BasicComponent(title = "校验格式", summary = "HashcatHC22000WPA*02")
                    BasicComponent(title = "消息配对", summary = fields[8])
                    BasicComponent(title = "MIC", summary = fields[2])
                    BasicComponent(title = "ANonce", summary = fields[6])
                    val frame = fields[7]
                    if (frame.length >= 198) {
                        BasicComponent(title = "SNonce", summary = frame.substring(34, 98))
                        BasicComponent(title = "Replay Counter", summary = frame.substring(18, 34).toULongOrNull(16)?.toString().orEmpty())
                        BasicComponent(title = "Key Descriptor Version", summary = ((frame.substring(10, 14).toIntOrNull(16) ?: 0) and 7).toString())
                        BasicComponent(title = "EAPOL长度", summary = "${frame.length / 2}B")
                    }
                }
            }
        }
        if (record.captureQuality == MonitorHandshakeCaptureQuality.PARTIALLY_MISSING) {
            BasicComponent(title = "捕获情况", summary = "部分缺失")
        }
    }
}

private enum class HandshakeRecordAction { VALIDATE, EXPORT }

@Composable
private fun HandshakeRecordsCard(
    records: List<MonitorHandshakeRecord>,
    testing: Boolean,
    allowTest: Boolean,
    allowExport: Boolean,
    details: @Composable (MonitorHandshakeRecord) -> Unit,
    onTest: (MonitorHandshakeRecord) -> Unit,
    onExport: (MonitorHandshakeRecord) -> Unit,
) {
    Card {
        io.github.bszapp.wifitoolbox.ui.component.ImmediateContent(
            targetState = records,
            contentKey = { it.isEmpty() },
            label = "monitor-handshake-records",
        ) { visibleRecords ->
            Column {
                if (visibleRecords.isEmpty()) {
                    BasicComponent(title = "暂无握手包")
                } else {
                    visibleRecords.forEachIndexed { index, record ->
                        var expanded by remember(record.id) { mutableStateOf(false) }
                        val actions = buildList {
                            if (allowTest && record.canValidate) add(HandshakeRecordAction.VALIDATE)
                            if (allowExport) add(HandshakeRecordAction.EXPORT)
                        }
                        BasicComponent(
                            title = "握手包 ${index + 1}",
                            summary = buildString {
                                append("开始时间：")
                                append(formatHandshakeStartTime(record.startUnixMillis))
                                if (record.status == MonitorHandshakeStatus.IN_PROGRESS || record.durationMillis != null) {
                                    append("\n持续时间：")
                                    append(if (record.status == MonitorHandshakeStatus.IN_PROGRESS) "结束后计算" else formatHandshakeDuration(record.durationMillis))
                                    append(" · ")
                                } else {
                                    append('\n')
                                }
                                append(handshakeStatusText(record))
                                record.failedAtStep?.let { failedAtStep ->
                                    append("\n失败阶段：")
                                    append(handshakeStepText(failedAtStep))
                                }
                            },
                            endActions = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (actions.isEmpty()) TextButton(
                                        text = if (expanded) "收起" else "详情",
                                        onClick = { expanded = !expanded },
                                        colors = ButtonDefaults.textButtonColorsPrimary(),
                                    )
                                    actions.forEach { action ->
                                        key(action) {
                                            TextButton(
                                                text = when (action) {
                                                    HandshakeRecordAction.VALIDATE -> if (testing) "校验中" else "校验"
                                                    HandshakeRecordAction.EXPORT -> "立即导出"
                                                },
                                                enabled = action != HandshakeRecordAction.VALIDATE || !testing,
                                                onClick = {
                                                    when (action) {
                                                        HandshakeRecordAction.VALIDATE -> onTest(record)
                                                        HandshakeRecordAction.EXPORT -> onExport(record)
                                                    }
                                                },
                                                colors = ButtonDefaults.textButtonColorsPrimary(),
                                            )
                                        }
                                    }
                                }
                            },
                            bottomAction = when (record.captureQuality) {
                                MonitorHandshakeCaptureQuality.DATA_INCOMPLETE -> ({
                                    Text(
                                        text = "数据不完整",
                                        color = MiuixTheme.colorScheme.error,
                                        style = MiuixTheme.textStyles.body2,
                                    )
                                })
                                MonitorHandshakeCaptureQuality.PARTIALLY_MISSING -> ({
                                    Text(
                                        text = "部分缺失",
                                        color = MiuixTheme.colorScheme.error,
                                        style = MiuixTheme.textStyles.body2,
                                    )
                                })
                                MonitorHandshakeCaptureQuality.COMPLETE -> null
                            },
                        )
                        if (expanded) details(record)
                    }
                }
            }
        }
    }
}

internal fun decodeWifiConfigSsidBytes(raw: String?): ByteArray {
    val value = raw.orEmpty()
    return if (value.startsWith('"') && value.endsWith('"') && value.length >= 2) {
        value.removeSurrounding("\"").toByteArray(Charsets.UTF_8)
    } else if (value.isNotEmpty() && value.length % 2 == 0) {
        runCatching {
            ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }.getOrElse { value.toByteArray(Charsets.UTF_8) }
    } else {
        value.toByteArray(Charsets.UTF_8)
    }
}

private fun findSavedWpaPskConfiguration(
    accessPoint: MonitorAccessPoint,
    savedNetworks: List<WifiConfiguration>,
    hasPskHandshake: Boolean = false,
): WifiConfiguration? {
    val ssid = accessPoint.ssid?.takeIf(String::isNotBlank) ?: return null
    if (
        !hasPskHandshake && MonitorSecurityProtocol.WPA !in accessPoint.securityProtocols &&
        MonitorSecurityProtocol.WPA2 !in accessPoint.securityProtocols
    ) {
        return null
    }
    val ssidBytes = ssid.toByteArray(Charsets.UTF_8)
    return savedNetworks.firstOrNull { configuration ->
        val password = configuration.preSharedKey?.removeSurrounding("\"")
        val isWpaPsk =
            configuration.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) ||
                configuration.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA2_PSK)
        isWpaPsk && !password.isNullOrBlank() && password != "*" &&
            decodeWifiConfigSsidBytes(configuration.SSID).contentEquals(ssidBytes)
    }
}

internal fun formatHandshakeStartTime(value: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date(value))

internal fun formatHandshakeDuration(value: Long?): String =
    if (value == null) "未知" else if (value < 1000L) "$value ms" else "%.3f 秒".format(value / 1000.0)

internal fun handshakeStatusText(record: MonitorHandshakeRecord): String = when (record.status) {
    MonitorHandshakeStatus.IN_PROGRESS -> "握手过程中"
    MonitorHandshakeStatus.SUCCESS -> "握手成功"
    MonitorHandshakeStatus.UNKNOWN -> "未知状态（捕获超过 10 秒）"
    MonitorHandshakeStatus.FAILED -> when (record.failureReason) {
        MonitorHandshakeFailureReason.ROUTER_REJECTED_CONNECTION ->
            "握手失败（路由器拒绝接入）"
        MonitorHandshakeFailureReason.M2_RETRY_LIMIT_EXCEEDED ->
            "握手失败（M2 重试次数过多，${record.m2AttemptCount} 次）"
        MonitorHandshakeFailureReason.DISCONNECTED_AFTER_M2 ->
            "握手失败（在 M2 后断开）"
        MonitorHandshakeFailureReason.DISCONNECTED_DURING_HANDSHAKE ->
            "握手失败（握手过程中断开）"
        MonitorHandshakeFailureReason.REPLACED_BY_NEW_ATTEMPT ->
            "握手失败（被新的连接尝试替代）"
        null -> "握手失败"
    }
}

internal fun handshakeStepText(step: MonitorHandshakeStep): String = when (step) {
    MonitorHandshakeStep.AUTHENTICATION -> "Authentication"
    MonitorHandshakeStep.ASSOCIATION -> "Association/Reassociation"
    MonitorHandshakeStep.EAPOL_MESSAGE_1 -> "EAPOL M1"
    MonitorHandshakeStep.EAPOL_MESSAGE_2 -> "EAPOL M2"
    MonitorHandshakeStep.EAPOL_MESSAGE_3 -> "EAPOL M3"
    MonitorHandshakeStep.EAPOL_MESSAGE_4 -> "EAPOL M4"
    MonitorHandshakeStep.DISCONNECTION -> "Deauthentication/Disassociation"
}

@Composable
private fun DeviceFrameBreakdown(groups: List<MonitorFrameGroupStatistics>, expanded: MutableMap<String, Boolean>) {
    if (groups.isEmpty()) return
    val colors = MiuixTheme.colorScheme
    Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp, colors = wifiDetailColors()) {
        FrameDistribution(groups, expanded)
        groups.forEachIndexed { index, group ->
            val open = expanded[group.id] == true
            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 14.dp), thickness = 0.5.dp)
            Row(Modifier.fillMaxWidth().clickable(enabled = group.subtypes.isNotEmpty()) {
                expanded[group.id] = !open
            }.padding(horizontal = 14.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(group.displayName, Modifier.weight(1f), style = MiuixTheme.textStyles.body2,
                    fontWeight = FontWeight.Medium)
                Text(group.packetCount.toString(), style = MiuixTheme.textStyles.body2)
                if (group.subtypes.isNotEmpty()) {
                    Icon(Icons.Rounded.ExpandMore, if (open) "折叠" else "展开",
                        Modifier.size(18.dp).rotate(if (open) 180f else 0f), tint = colors.onSurfaceVariantSummary)
                }
            }
            if (open) group.subtypes.forEachIndexed { subIndex, subtype ->
                FrameSubtypeRow(subtype = subtype, selected = null, onSelectedChange = {},
                    marker = { FrameSubtypeMark(group.id, subIndex) })
            }
        }
    }
}

@Composable
internal fun FrameGroupList(
    groups: List<MonitorFrameGroupStatistics>,
    expandedGroups: MutableMap<String, Boolean>,
    selectedSubtypeIds: Set<String>?,
    onSelectedSubtypeIdsChange: (Set<String>) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        groups.forEach { group ->
            FrameGroupCard(
                group = group,
                expanded = expandedGroups[group.id] == true,
                onExpandedChange = { expandedGroups[group.id] = it },
                selectedSubtypeIds = selectedSubtypeIds,
                onSelectedSubtypeIdsChange = onSelectedSubtypeIdsChange,
            )
        }
    }
}

private enum class FrameGroupLeadingElement { SELECTION }

@Composable
private fun FrameGroupCard(
    group: MonitorFrameGroupStatistics,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    selectedSubtypeIds: Set<String>?,
    onSelectedSubtypeIdsChange: (Set<String>) -> Unit,
) {
    val selectableIds = group.subtypes.map(MonitorFrameSubtypeStatistics::id).toSet()
    val groupToggleState = when {
        selectedSubtypeIds == null || selectableIds.isEmpty() -> ToggleableState.Off
        selectableIds.all(selectedSubtypeIds::contains) -> ToggleableState.On
        selectableIds.any(selectedSubtypeIds::contains) -> ToggleableState.Indeterminate
        else -> ToggleableState.Off
    }
    val toggleGroup = {
        if (selectedSubtypeIds != null && selectableIds.isNotEmpty()) {
            onSelectedSubtypeIdsChange(
                if (groupToggleState == ToggleableState.On) {
                    selectedSubtypeIds - selectableIds
                } else {
                    selectedSubtypeIds + selectableIds
                },
            )
        }
    }
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "MonitorFrameGroupArrow",
    )

    val leadingElements = buildList {
        if (selectedSubtypeIds != null) add(FrameGroupLeadingElement.SELECTION)
    }

    Card {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (selectedSubtypeIds == null) {
                        onExpandedChange(!expanded)
                    } else {
                        toggleGroup()
                    }
                }
                .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            leadingElements.forEach { element ->
                key(element) {
                    when (element) {
                        FrameGroupLeadingElement.SELECTION -> {
                            Checkbox(
                                state = groupToggleState,
                                onClick = toggleGroup,
                                enabled = selectableIds.isNotEmpty(),
                            )
                            Spacer(Modifier.width(12.dp))
                        }
                    }
                }
            }
            Text(
                text = group.displayName,
                modifier = Modifier.weight(1f),
                color = MiuixTheme.colorScheme.onSurface,
            )
            IconButton(
                onClick = { onExpandedChange(!expanded) },
                enabled = group.subtypes.isNotEmpty(),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "折叠" else "展开",
                    modifier = Modifier.size(20.dp).rotate(arrowRotation),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                )
            }
            FrameStatisticsValues(group.byteCount, group.packetCount)
        }

        AnimatedVisibility(visible = expanded) {
            Column {
                group.subtypes.forEach { subtype ->
                    FrameSubtypeRow(
                        subtype = subtype,
                        selected = selectedSubtypeIds?.contains(subtype.id),
                        onSelectedChange = { selected ->
                            if (selectedSubtypeIds != null) {
                                onSelectedSubtypeIdsChange(
                                    if (selected) {
                                        selectedSubtypeIds + subtype.id
                                    } else {
                                        selectedSubtypeIds - subtype.id
                                    },
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun FrameSubtypeRow(
    subtype: MonitorFrameSubtypeStatistics,
    selected: Boolean?,
    onSelectedChange: (Boolean) -> Unit,
    marker: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .let { modifier ->
                if (selected == null) modifier else modifier.clickable {
                    onSelectedChange(!selected)
                }
            }
            .padding(start = if (selected == null) 24.dp else 16.dp, end = 16.dp)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        io.github.bszapp.wifitoolbox.ui.component.ImmediateContent(
            targetState = selected,
            contentKey = { it == null },
            label = "monitor-frame-subtype-selection",
        ) { isSelected ->
            if (isSelected != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        state = if (isSelected) ToggleableState.On else ToggleableState.Off,
                        onClick = { onSelectedChange(!isSelected) },
                    )
                    Spacer(Modifier.width(12.dp))
                }
            }
        }
        marker?.invoke()
        Text(
            text = subtype.displayName,
            modifier = Modifier.weight(1f),
            color = MiuixTheme.colorScheme.onSurface,
            style = MiuixTheme.textStyles.body2,
        )
        if (selected == null) {
            Text(subtype.packetCount.toString(), style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        } else {
            FrameStatisticsValues(subtype.byteCount, subtype.packetCount)
        }
    }
}

@Composable
private fun FrameStatisticsValues(byteCount: Long, packetCount: Long) {
    Column(horizontalAlignment = Alignment.End) {
        Text(
            text = formatMonitorByteCount(byteCount),
            color = MiuixTheme.colorScheme.onSurfaceVariantActions,
            style = MiuixTheme.textStyles.body2,
        )
        Text(
            text = "$packetCount 个包",
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            style = MiuixTheme.textStyles.footnote1,
        )
    }
}

@Composable
private fun DeviceSummary(
    device: MonitorDevice,
    totalBytes: Long,
    packetCount: Long,
    onOpen: (() -> Unit)?,
    onExport: (() -> Unit)? = null,
) {
    val colors = MiuixTheme.colorScheme
    val parsed = device.parsedCommunicationCount
    Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp, colors = wifiDetailColors()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("802.11帧统计", Modifier.weight(1f), style = MiuixTheme.textStyles.subtitle)
                Text(formatMonitorByteCount(totalBytes), style = MiuixTheme.textStyles.body2,
                    color = colors.primary, fontWeight = FontWeight.SemiBold)
                Text("${packetCount}个包", style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
            }
            Text(deviceProtocolText(device.protocol), style = MiuixTheme.textStyles.body2)
            val status = when {
                parsed > 0L -> decryptionStatusText(device.decryptionStatus)
                device.decryptionStatus == MonitorDecryptionStatus.READY -> "暂未捕获到可解析的通信数据"
                device.decryptionStatus == MonitorDecryptionStatus.PLAINTEXT -> "明文通信，暂未捕获到可解析的通信数据"
                device.decryptionStatus == MonitorDecryptionStatus.SECURE ->
                    "当前无法凭已保存密码被动解密该协议，不能据此判断应用层和网络是否安全。"
                else -> decryptionStatusText(device.decryptionStatus)
            }
            Text(status, style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
        }
        if (onExport != null) {
            HorizontalDivider(Modifier.padding(horizontal = 14.dp), thickness = 0.5.dp)
            Row(Modifier.fillMaxWidth().clickable(onClick = onExport).padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Download, null, Modifier.size(18.dp), tint = colors.primary)
                Text("按类型导出PCAP", Modifier.weight(1f).padding(start = 8.dp),
                    style = MiuixTheme.textStyles.body2, color = colors.primary)
                Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = colors.primary)
            }
        }
        if (parsed > 0L) {
            HorizontalDivider(Modifier.padding(horizontal = 14.dp), thickness = 0.5.dp)
            val action = if (onOpen == null) Modifier else Modifier.clickable(onClick = onOpen)
            Row(Modifier.fillMaxWidth().then(action).padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("通信数据", Modifier.weight(1f), style = MiuixTheme.textStyles.body2, color = colors.primary)
                Text("已解析${parsed}条", style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
                if (onOpen != null) Icon(Icons.Rounded.ChevronRight, null,
                    Modifier.padding(start = 6.dp).size(18.dp), tint = colors.primary)
            }
        }
    }
}

internal fun monitorNetworkPlaceholder(accessPoint: MonitorAccessPoint): String =
    if (accessPoint.ssidVisibility == MonitorSsidVisibility.HIDDEN) {
        "<隐藏的网络>"
    } else {
        "<未知网络>"
    }
