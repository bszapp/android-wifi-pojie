@file:Suppress("DEPRECATION")

package io.github.bszapp.wifitoolbox.ui.widget.wifilist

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
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorAccessPoint
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorDevice
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorDeviceProtocol
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorDeviceRealtime
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorDecryptionStatus
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorFrameGroupStatistics
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorFrameSubtypeStatistics
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeRecord
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeFailureReason
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeCaptureQuality
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeStep
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakePacketType
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeStatus
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorHandshakeTestOutcome
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorSecurityProtocol
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorSignalStatistics
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorSsidVisibility
import io.github.bszapp.wifitoolbox.ui.model.MonitorHandshakeTestUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import io.github.bszapp.wifitoolbox.ui.component.PreviewSheetHost
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.navigation.Route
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
                hc22000 = "WPA*02*3ad0b9f1c8e4a27d0b6f5c3a1d9e8f70*" +
                    "6d65736831*686f6d652d3567**00*000000000000*000000000000**",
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

private enum class Hc22000Action {
    SAVE,
    COPY,
    RUN,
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
    onExport: (Set<String>) -> Unit,
    onTestHandshake: ((handshakeId: String, password: String) -> Unit)?,
    onExportHandshake: (handshakeId: String) -> Unit,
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
    val savedConfiguration = remember(savedNetworks, accessPoint.ssid, accessPoint.securityProtocols, device.handshakes.any { it.canValidate }) {
        findSavedWpaPskConfiguration(accessPoint, savedNetworks, device.handshakes.any { it.canValidate })
    }
    var handshakeTestTarget by remember(accessPoint.bssid, device.mac) {
        mutableStateOf<MonitorHandshakeRecord?>(null)
    }
    var handshakeTestPassword by remember(accessPoint.bssid, device.mac) {
        mutableStateOf("")
    }
    var handshakeExportTarget by remember(accessPoint.bssid, device.mac) {
        mutableStateOf<MonitorHandshakeRecord?>(null)
    }
    var hc22000Action by remember(accessPoint.bssid, device.mac) {
        mutableStateOf<Hc22000Action?>(null)
    }

    LaunchedEffect(initialHandshakeId, initialHandshakeAction) {
        val handshakeId = initialHandshakeId ?: return@LaunchedEffect
        val action = initialHandshakeAction ?: return@LaunchedEffect
        val record = device.handshakes.firstOrNull { it.id == handshakeId }
            ?: return@LaunchedEffect
        when (action) {
            MonitorHandshakeAction.TEST -> {
                handshakeTestPassword = savedConfiguration
                    ?.preSharedKey
                    ?.removeSurrounding("\"")
                    ?.takeUnless { it == "*" }
                    .orEmpty()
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

    val deviceDetailsContent: @Composable () -> Unit = {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .scrollEndHaptic()
                .overScrollVertical(),
            contentPadding = PaddingValues(bottom = bottomPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (page) {
                DeviceSheetPage.DETAILS -> {
                    item {
                        SmallTitle(text = "设备")
                        Card {
                            device.name?.let { name ->
                                BasicComponent(title = "设备名称或型号", summary = name)
                            }
                            BasicComponent(title = "设备 MAC", summary = device.mac)
                        }
                    }
                    item {
                        SmallTitle(text = "接入点")
                        Card {
                            BasicComponent(
                                title = "网络名称",
                                summary = accessPoint.ssid ?: monitorNetworkPlaceholder(accessPoint),
                            )
                            BasicComponent(title = "接入点 MAC", summary = accessPoint.bssid)
                        }
                    }
                    item {
                        SmallTitle(text = "信号与传输")
                        MonitorDeviceTrafficDiagram(accessPoint = accessPoint, device = device)
                    }
                    item {
                        SmallTitle(text = "802.11 帧统计")
                        Card {
                            BasicComponent(
                                title = "全部数据",
                                endActions = {
                                    FrameStatisticsValues(totalByteCount, totalPacketCount)
                                },
                            )
                        }
                    }
                    item {
                        SmallTitle(text = "通信数据")
                        Card {
                            BasicComponent(
                                title = when {
                                    device.parsedCommunicationCount > 0L -> "已解析 ${device.parsedCommunicationCount} 条通信数据"
                                    device.decryptionStatus == MonitorDecryptionStatus.READY ||
                                        device.decryptionStatus == MonitorDecryptionStatus.PLAINTEXT -> "暂未捕获到可解析的通信数据"
                                    else -> decryptionStatusText(device.decryptionStatus)
                                },
                                summary = buildString {
                                    append(deviceProtocolText(device.protocol))
                                    if (device.parsedCommunicationCount > 0L || device.decryptionStatus == MonitorDecryptionStatus.PLAINTEXT) {
                                        append('\n')
                                        append(decryptionStatusText(device.decryptionStatus))
                                    }
                                    if (device.decryptionStatus == MonitorDecryptionStatus.SECURE) {
                                        append("\n此提示表示当前功能无法凭已保存密码被动解密该协议，不代表应用层与网络具有绝对安全性。")
                                    }
                                },
                            )
                            if (device.parsedCommunicationCount > 0L) {
                                BasicComponent(title = "通信数据", summary = "按此接入点和设备筛选 · 按需读取详情",
                                    onClick = {
                                        onDismiss()
                                        if (onOpenCommunication != null) onOpenCommunication(accessPoint.bssid, device.mac)
                                        else navigator.push(Route.Capture(accessPoint.bssid, device.mac))
                                    })
                            }
                        }
                    }
                    item {
                        FrameGroupList(
                            groups = device.frameGroups,
                            expandedGroups = expandedGroups,
                            selectedSubtypeIds = null,
                            onSelectedSubtypeIdsChange = {},
                        )
                    }
                    item {
                        SmallTitle(text = "握手包")
                        HandshakeRecordsCard(
                            records = device.handshakes,
                            testing = handshakeTest.requestId != null,
                            allowTest = onTestHandshake != null,
                            onTest = { record ->
                                handshakeTestPassword = savedConfiguration
                                    ?.preSharedKey
                                    ?.removeSurrounding("\"")
                                    ?.takeUnless { it == "*" }
                                    .orEmpty()
                                handshakeTestTarget = record
                            },
                            onExport = { record ->
                                handshakeExportTarget = record
                            },
                        )
                    }
                    item {
                        Card {
                            BasicComponent(
                                title = "导出此设备 PCAP",
                                summary = "按 802.11 帧类型选择导出内容",
                                startAction = {
                                    Icon(
                                        imageVector = Icons.Rounded.Download,
                                        contentDescription = null,
                                        modifier = Modifier.padding(end = 8.dp).size(24.dp),
                                        tint = MiuixTheme.colorScheme.onBackground,
                                    )
                                },
                                onClick = {
                                    selectedSubtypeIds = device.frameGroups
                                        .flatMap(MonitorFrameGroupStatistics::subtypes)
                                        .map(MonitorFrameSubtypeStatistics::id)
                                        .toSet()
                                    page = DeviceSheetPage.EXPORT
                                },
                            )
                        }
                    }
                }

                DeviceSheetPage.EXPORT -> {
                    item {
                        Text(
                            text = "选择需要写入导出文件的帧子类型。",
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            style = MiuixTheme.textStyles.body2,
                        )
                    }
                    item {
                        Card {
                            BasicComponent(
                                title = "全部数据",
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
                            selectedSubtypeIds = selectedSubtypeIds,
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
                                onClick = { onExport(selectedSubtypeIds) },
                                enabled = selectedSubtypeIds.isNotEmpty(),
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
                DeviceSheetPage.EXPORT -> "导出 PCAP"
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
    OverlayDialog(
        show = activeHandshakeTestTarget != null,
        title = "校验握手包",
        summary = "输入用于校验这次 WPA/WPA2 握手的密码。",
        onDismissRequest = {
            handshakeTestTarget = null
            handshakeTestPassword = ""
            hc22000Action = null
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
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Card {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = target.hc22000.orEmpty(),
                                modifier = Modifier.weight(1f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                color = MiuixTheme.colorScheme.onSurface,
                                style = MiuixTheme.textStyles.body2,
                            )
                            IconButton(
                                onClick = {
                                    hc22000Action = Hc22000Action.SAVE
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Save,
                                    contentDescription = "保存 HC22000",
                                    modifier = Modifier.size(22.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                )
                            }
                            IconButton(
                                onClick = {
                                    hc22000Action = Hc22000Action.COPY
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "复制 HC22000",
                                    modifier = Modifier.size(22.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                )
                            }
                            IconButton(onClick = {
                                hc22000Action = Hc22000Action.RUN
                            }) {
                                Icon(imageVector = Icons.Rounded.PlayArrow, contentDescription = "运行 WPA Hashcat",
                                    modifier = Modifier.size(22.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
                            }
                        }
                    }
                    TextField(
                        value = handshakeTestPassword,
                        onValueChange = { handshakeTestPassword = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = "密码",
                        maxLines = 1,
                    )
                    Row(modifier = Modifier.fillMaxWidth()) {
                        TextButton(
                            text = "取消",
                            onClick = {
                                handshakeTestTarget = null
                                handshakeTestPassword = ""
                                hc22000Action = null
                                if (initialHandshakeAction != null) onInitialActionFinished()
                            },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(20.dp))
                        TextButton(
                            text = "执行校验",
                            onClick = {
                                onTestHandshake?.invoke(
                                    target.id,
                                    handshakeTestPassword,
                                )
                                handshakeTestTarget = null
                                handshakeTestPassword = ""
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

    val hc22000ActionTarget = activeHandshakeTestTarget?.takeIf {
        hc22000Action != null && !it.hc22000.isNullOrBlank()
    }
    OverlayDialog(
        show = hc22000ActionTarget != null,
        title = when (hc22000Action) { Hc22000Action.SAVE -> "确认保存"; Hc22000Action.RUN -> "确认运行"; else -> "确认复制" },
        summary = "将要${when (hc22000Action) { Hc22000Action.SAVE -> "保存"; Hc22000Action.RUN -> "使用 WPA Hashcat 运行"; else -> "复制" }}" +
            "此握手包的校验hc22000格式文本，此文本可用于校验密码hash是否正确。",
        onDismissRequest = {
            hc22000Action = null
        },
        content = {
            io.github.bszapp.wifitoolbox.ui.component.ImmediateContent(
                targetState = hc22000ActionTarget,
                contentKey = { it?.id },
                label = "monitor-hc22000-action-target",
            ) { actionTarget ->
            if (actionTarget != null) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        TextButton(
                            text = "取消",
                            onClick = {
                                hc22000Action = null
                            },
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(20.dp))
                        TextButton(
                            text = when (hc22000Action) { Hc22000Action.SAVE -> "保存"; Hc22000Action.RUN -> "继续"; else -> "复制" },
                            onClick = {
                                val hc22000 = actionTarget.hc22000.orEmpty()
                                if (hc22000Action == Hc22000Action.SAVE) {
                                    onSaveHc22000(
                                        hc22000,
                                        "${actionTarget.startUnixMillis}.hc22000",
                                    )
                                } else if (hc22000Action == Hc22000Action.RUN) {
                                    handshakeTestTarget = null
                                    handshakeTestPassword = ""
                                    if (initialHandshakeAction != null) onInitialActionFinished()
                                    onDismiss()
                                    navigator.push(Route.HashcatRun(hc22000))
                                } else {
                                    clipboardManager.setText(AnnotatedString(hc22000))
                                    Toast.makeText(
                                        context,
                                        "已复制到剪贴板",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                                hc22000Action = null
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
                                onExportHandshake(visibleExportTarget.id)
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
        record.hc22000?.split('*')?.takeIf { it.size == 9 }?.let { fields ->
            val frame = fields[7]
            BasicComponent(title = "校验格式", summary = "Hashcat HC22000 · WPA*02")
            BasicComponent(title = "消息配对", summary = fields[8])
            BasicComponent(title = "MIC", summary = fields[2])
            BasicComponent(title = "ANonce", summary = fields[6])
            if (frame.length >= 198) {
                BasicComponent(title = "SNonce", summary = frame.substring(34, 98))
                BasicComponent(title = "Replay Counter", summary = frame.substring(18, 34).toULongOrNull(16)?.toString().orEmpty())
                BasicComponent(title = "Key Descriptor Version", summary = ((frame.substring(10, 14).toIntOrNull(16) ?: 0) and 7).toString())
                BasicComponent(title = "EAPOL 长度", summary = "${frame.length / 2} B")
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
                        val actions = buildList {
                            if (allowTest && record.canValidate) add(HandshakeRecordAction.VALIDATE)
                            add(HandshakeRecordAction.EXPORT)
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
                    }
                }
            }
        }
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
    return savedNetworks.firstOrNull { configuration ->
        val savedSsid = configuration.SSID?.removeSurrounding("\"")
        val password = configuration.preSharedKey?.removeSurrounding("\"")
        val isWpaPsk =
            configuration.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) ||
                configuration.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA2_PSK)
        savedSsid == ssid && isWpaPsk && !password.isNullOrBlank() && password != "*"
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
        Text(
            text = subtype.displayName,
            modifier = Modifier.weight(1f),
            color = MiuixTheme.colorScheme.onSurface,
            style = MiuixTheme.textStyles.body2,
        )
        FrameStatisticsValues(subtype.byteCount, subtype.packetCount)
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

private fun monitorNetworkPlaceholder(accessPoint: MonitorAccessPoint): String =
    if (accessPoint.ssidVisibility == MonitorSsidVisibility.HIDDEN) {
        "<隐藏的网络>"
    } else {
        "<未知网络>"
    }
