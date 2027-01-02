package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthMode
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthRequest
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthState
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureMonitorInputState
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorAccessPointSummary
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorDevice
import io.github.bszapp.wifitoolbox.ui.component.LegacyTabRow
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val REFRESH_MILLIS = 850L
private const val CLIENT_TARGET_ALL = ""
private const val CLIENT_TARGET_CUSTOM = "custom"
private const val MAX_VISIBLE_TARGETS = 60

private data class InjectionTargetAp(
    val bssid: String,
    val ssid: String,
    val frequencyMhz: Int?,
    val levelDbm: Int?,
    val deviceCount: Int,
    val handshakeDeviceCount: Int,
)

/** 监听模式模块的aireplay-ng无线注入面板。 */
@Composable
internal fun MonitorInjectionSheet(
    show: Boolean,
    onDismiss: () -> Unit,
    client: CaptureClient,
    scanResults: List<WorldNetwork>,
    accessPoints: List<MonitorAccessPointSummary>,
    communicationSession: Long,
) {
    val scope = rememberCoroutineScope()
    var monitors by remember { mutableStateOf<List<CaptureMonitorInputState>>(emptyList()) }
    var state by remember { mutableStateOf(CaptureDeauthState()) }
    var capturedDevices by remember { mutableStateOf<List<MonitorDevice>>(emptyList()) }
    var selectedInputId by rememberSaveable { mutableStateOf<String?>(null) }
    var mode by rememberSaveable { mutableStateOf(CaptureDeauthMode.DEAUTH) }
    var selectedBssid by rememberSaveable { mutableStateOf<String?>(null) }
    var clientSelection by rememberSaveable { mutableStateOf(CLIENT_TARGET_ALL) }
    var customClientMac by rememberSaveable { mutableStateOf("") }
    var countText by rememberSaveable { mutableStateOf("3") }
    var reasonText by rememberSaveable { mutableStateOf("7") }
    var frequencyText by rememberSaveable { mutableStateOf("2412") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val maxHeight = LocalConfiguration.current.screenHeightDp.dp * 0.85f
    val safeBottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()

    val targets = remember(scanResults, accessPoints) { mergeInjectionTargets(scanResults, accessPoints) }
    val selectedTarget = targets.firstOrNull { it.bssid == selectedBssid }
    val selectedMonitor = monitors.firstOrNull { it.inputId == selectedInputId }
    val deviceOptions = remember(capturedDevices) { sortDeviceOptions(capturedDevices) }
    val running = state.running

    LaunchedEffect(show, selectedBssid, communicationSession) {
        if (!show) return@LaunchedEffect
        val targetBssid = selectedBssid
        if (targetBssid == null || communicationSession == 0L) {
            capturedDevices = emptyList()
            return@LaunchedEffect
        }
        pollCapturedDevices(client, communicationSession, targetBssid) { capturedDevices = it }
    }

    LaunchedEffect(show) {
        if (!show) return@LaunchedEffect
        pollInjectionState(
            client = client,
            onUpdate = { nextMonitors, nextState ->
                monitors = nextMonitors
                state = nextState
                if (selectedInputId == null) {
                    val defaultMonitor = nextMonitors.firstOrNull { it.available }
                    selectedInputId = defaultMonitor?.inputId
                    defaultMonitor?.let { frequencyText = defaultFrequencyText(it) }
                }
            },
            onError = { message = it },
        )
    }

    fun submit() {
        if (busy || running) return
        val monitor = selectedMonitor
        if (monitor == null || !monitor.available) {
            message = "请先选择可用的监听网卡"
            return
        }
        val request = runCatching {
            buildInjectionRequest(
                mode = mode,
                monitor = monitor,
                selectedTarget = selectedTarget,
                frequencyText = frequencyText,
                countText = countText,
                reasonText = reasonText,
                clientSelection = clientSelection,
                customClientMac = customClientMac,
            )
        }.getOrElse { error ->
            message = error.message ?: "参数不正确"
            return
        }
        message = null
        busy = true
        scope.launch {
            try {
                val accepted = withContext(Dispatchers.IO) { client.startDeauth(request) }
                if (!accepted) message = "无线注入操作未被接受"
                state = withContext(Dispatchers.IO) { client.deauthState() }
            } catch (error: Throwable) {
                message = error.message ?: "启动无线注入失败"
            } finally {
                busy = false
            }
        }
    }

    fun stop() {
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { client.stopDeauth() }
            } catch (error: Throwable) {
                message = error.message ?: "停止无线注入失败"
            } finally {
                busy = false
            }
        }
    }

    SingleOverlayBottomSheet(show = show, title = "无线注入", onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = maxHeight),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MonitorInputSection(
                    monitors = monitors,
                    selectedInputId = selectedInputId,
                    onSelect = { monitor ->
                        selectedInputId = monitor.inputId
                        frequencyText = defaultFrequencyText(monitor)
                        message = null
                    },
                )
                Text("操作类型", style = MiuixTheme.textStyles.subtitle)
                LegacyTabRow(
                    tabs = listOf("解除认证", "注入测试"),
                    selectedTabIndex = mode.ordinal,
                    onTabSelected = { index -> mode = CaptureDeauthMode.entries[index]; message = null },
                )
                if (mode == CaptureDeauthMode.DEAUTH) {
                    DeauthConfigSection(
                        targets = targets,
                        selectedTarget = selectedTarget,
                        selectedBssid = selectedBssid,
                        frequencyText = frequencyText,
                        deviceOptions = deviceOptions,
                        clientSelection = clientSelection,
                        customClientMac = customClientMac,
                        countText = countText,
                        reasonText = reasonText,
                        onSelectTarget = { target ->
                            if (selectedBssid != target.bssid) {
                                selectedBssid = target.bssid
                                clientSelection = CLIENT_TARGET_ALL
                                capturedDevices = emptyList()
                            }
                            target.frequencyMhz?.let { frequencyText = it.toString() }
                            message = null
                        },
                        onFrequencyChange = { value -> frequencyText = value; message = null },
                        onClientSelectionChange = { value -> clientSelection = value; message = null },
                        onCustomClientMacChange = { value -> customClientMac = value; message = null },
                        onCountChange = { countText = it },
                        onReasonChange = { reasonText = it },
                    )
                } else {
                    InjectionTestSection(
                        frequencyText = frequencyText,
                        selectedMonitor = selectedMonitor,
                        onFrequencyChange = { value -> frequencyText = value; message = null },
                    )
                }
                message?.let { Text(it, style = MiuixTheme.textStyles.body2) }
                InjectionStatusSection(state)
            }
            InjectionActionRow(
                running = running,
                busy = busy,
                canStart = selectedMonitor?.available == true,
                onDismiss = onDismiss,
                onStop = ::stop,
                onStart = ::submit,
            )
            Spacer(Modifier.height(safeBottom))
        }
    }
}

@Composable
private fun MonitorInputSection(
    monitors: List<CaptureMonitorInputState>,
    selectedInputId: String?,
    onSelect: (CaptureMonitorInputState) -> Unit,
) {
    Text("监听网卡", style = MiuixTheme.textStyles.subtitle)
    if (monitors.isEmpty()) {
        Text(
            "当前没有接入监视输入。请先在网卡管理器中把外置网卡切换到监听模式，再把监视输出接入监听模式模块。",
            style = MiuixTheme.textStyles.body2,
        )
        return
    }
    Card(Modifier.fillMaxWidth()) {
        monitors.forEach { monitor ->
            RadioButtonPreference(
                title = monitor.interfaceName.ifEmpty { "监听输入${monitor.index + 1}" },
                summary = if (monitor.available) "可用频率${monitor.channels.size}个" else "当前不可用",
                selected = monitor.inputId == selectedInputId,
                onClick = { onSelect(monitor) },
            )
        }
    }
}

@Composable
private fun DeauthConfigSection(
    targets: List<InjectionTargetAp>,
    selectedTarget: InjectionTargetAp?,
    selectedBssid: String?,
    frequencyText: String,
    deviceOptions: List<MonitorDevice>,
    clientSelection: String,
    customClientMac: String,
    countText: String,
    reasonText: String,
    onSelectTarget: (InjectionTargetAp) -> Unit,
    onFrequencyChange: (String) -> Unit,
    onClientSelectionChange: (String) -> Unit,
    onCustomClientMacChange: (String) -> Unit,
    onCountChange: (String) -> Unit,
    onReasonChange: (String) -> Unit,
) {
    TargetApSection(targets = targets, selectedBssid = selectedBssid, onSelect = onSelectTarget)
    if (selectedTarget != null && selectedTarget.frequencyMhz == null) {
        TextField(
            value = frequencyText,
            onValueChange = { value -> if (value.isNumericInput(5)) onFrequencyChange(value) },
            label = "发送频率，单位MHz，例如2412",
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "该接入点仅来自抓包记录，请确认发送频率或返回刷新扫描获取频率。",
            style = MiuixTheme.textStyles.footnote1,
        )
    }
    if (selectedTarget != null) {
        TargetClientSection(
            deviceOptions = deviceOptions,
            clientSelection = clientSelection,
            customClientMac = customClientMac,
            onSelect = onClientSelectionChange,
            onCustomMacChange = onCustomClientMacChange,
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextField(
            value = countText,
            onValueChange = { value -> if (value.isNumericInput(3)) onCountChange(value) },
            label = "次数，0为持续",
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
        TextField(
            value = reasonText,
            onValueChange = { value -> if (value.isNumericInput(3)) onReasonChange(value) },
            label = "原因代码",
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.weight(1f),
        )
    }
    Text(
        "解除认证次数按轮计算。持续发送会反复尝试，可能中断指定客户端与无线网络的连接。WPA3或启用受保护管理帧的网络通常不受影响。",
        style = MiuixTheme.textStyles.footnote1,
    )
}

@Composable
private fun TargetApSection(
    targets: List<InjectionTargetAp>,
    selectedBssid: String?,
    onSelect: (InjectionTargetAp) -> Unit,
) {
    Text("目标接入点", style = MiuixTheme.textStyles.subtitle)
    if (targets.isEmpty()) {
        Text("当前尚未扫描或抓取到接入点，请返回下拉刷新或开始持续抓取。", style = MiuixTheme.textStyles.body2)
        return
    }
    Card(Modifier.fillMaxWidth()) {
        targets.take(MAX_VISIBLE_TARGETS).forEach { target ->
            RadioButtonPreference(
                title = target.ssid.ifEmpty { "隐藏网络" },
                summary = formatTargetSummary(target),
                selected = target.bssid == selectedBssid,
                onClick = { onSelect(target) },
            )
        }
    }
    if (targets.size > MAX_VISIBLE_TARGETS) {
        Text("仅显示前60个目标接入点。", style = MiuixTheme.textStyles.footnote1)
    }
}

@Composable
private fun TargetClientSection(
    deviceOptions: List<MonitorDevice>,
    clientSelection: String,
    customClientMac: String,
    onSelect: (String) -> Unit,
    onCustomMacChange: (String) -> Unit,
) {
    Text("目标客户端", style = MiuixTheme.textStyles.subtitle)
    Card(Modifier.fillMaxWidth()) {
        RadioButtonPreference(
            title = "全部",
            summary = "向该接入点下所有可见客户端发送",
            selected = clientSelection == CLIENT_TARGET_ALL,
            onClick = { onSelect(CLIENT_TARGET_ALL) },
        )
        deviceOptions.forEach { device ->
            val mac = device.mac.lowercase()
            RadioButtonPreference(
                title = device.name?.takeIf(String::isNotBlank) ?: mac,
                summary = formatDeviceSummary(device, mac),
                selected = clientSelection == mac,
                onClick = { onSelect(mac) },
            )
        }
        RadioButtonPreference(
            title = "自定义MAC地址",
            summary = "手动输入单个目标客户端MAC地址",
            selected = clientSelection == CLIENT_TARGET_CUSTOM,
            onClick = { onSelect(CLIENT_TARGET_CUSTOM) },
        )
    }
    if (deviceOptions.isEmpty()) {
        Text(
            "当前接入点暂未捕获到客户端MAC，可选择全部或先持续抓取数据。",
            style = MiuixTheme.textStyles.footnote1,
        )
    }
    if (clientSelection == CLIENT_TARGET_CUSTOM) {
        TextField(
            value = customClientMac,
            onValueChange = onCustomMacChange,
            label = "客户端MAC地址",
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun InjectionTestSection(
    frequencyText: String,
    selectedMonitor: CaptureMonitorInputState?,
    onFrequencyChange: (String) -> Unit,
) {
    TextField(
        value = frequencyText,
        onValueChange = { value -> if (value.isNumericInput(5)) onFrequencyChange(value) },
        label = "测试频率，单位MHz，例如2412",
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
    selectedMonitor?.channels?.takeIf { it.isNotEmpty() }?.let { channels ->
        val preview = channels.take(12).joinToString(" ") { it.frequencyMhz.toString() }
        val suffix = if (channels.size > 12) "等" else ""
        Text("网卡可用频率：$preview$suffix", style = MiuixTheme.textStyles.footnote1)
    }
    Text(
        "注入测试只验证网卡的注入与接收质量，不指定接入点，不会向客户端发送解除认证帧。",
        style = MiuixTheme.textStyles.body2,
    )
}

@Composable
private fun InjectionStatusSection(state: CaptureDeauthState) {
    if (!state.running && state.updatedAt == 0L && state.output.isEmpty()) return
    Text("运行状态", style = MiuixTheme.textStyles.subtitle)
    Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp)) {
        val statusText = state.message.ifEmpty { if (state.running) "运行中" else "未运行" }
        Text(statusText, style = MiuixTheme.textStyles.body1)
        if (state.interfaceName.isNotEmpty()) {
            Text("网卡${state.interfaceName}，频率${state.frequencyMhz}MHz", style = MiuixTheme.textStyles.footnote1)
        }
        if (state.bssid != null) {
            Text("目标${state.targetSsid.ifEmpty { "隐藏网络" }}，接入点${state.bssid}", style = MiuixTheme.textStyles.footnote1)
        }
        state.clientMac?.let { Text("目标客户端$it", style = MiuixTheme.textStyles.footnote1) }
        state.exitCode?.let { Text("退出码$it", style = MiuixTheme.textStyles.footnote1) }
        if (state.injectionConfirmed) Text("已确认注入有效", style = MiuixTheme.textStyles.footnote1)
    }
    if (state.output.isNotEmpty()) {
        Text("输出", style = MiuixTheme.textStyles.subtitle)
        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp)) {
            state.output.takeLast(40).forEach { line ->
                Text(line, style = MiuixTheme.textStyles.footnote1)
            }
        }
    }
}

@Composable
private fun InjectionActionRow(
    running: Boolean,
    busy: Boolean,
    canStart: Boolean,
    onDismiss: () -> Unit,
    onStop: () -> Unit,
    onStart: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton("关闭", onClick = onDismiss, modifier = Modifier.weight(1f))
        if (running) {
            TextButton("停止", onClick = onStop, enabled = !busy, modifier = Modifier.weight(1f))
        } else {
            TextButton(
                text = "开始",
                onClick = onStart,
                enabled = !busy && canStart,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

private suspend fun pollCapturedDevices(
    client: CaptureClient,
    session: Long,
    targetBssid: String,
    onUpdate: (List<MonitorDevice>) -> Unit,
) {
    while (true) {
        try {
            onUpdate(withContext(Dispatchers.IO) { client.devices(session, targetBssid) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // 保持上一次已读取的设备列表，避免短暂会话切换清空界面。
        }
        delay(REFRESH_MILLIS)
    }
}

private suspend fun pollInjectionState(
    client: CaptureClient,
    onUpdate: (List<CaptureMonitorInputState>, CaptureDeauthState) -> Unit,
    onError: (String) -> Unit,
) {
    while (true) {
        try {
            val nextMonitors = withContext(Dispatchers.IO) { client.monitorInputs() }
            val nextState = withContext(Dispatchers.IO) { client.deauthState() }
            onUpdate(nextMonitors, nextState)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            onError(failure.message ?: "读取无线注入状态失败")
        }
        delay(REFRESH_MILLIS)
    }
}

private fun mergeInjectionTargets(
    scanResults: List<WorldNetwork>,
    accessPoints: List<MonitorAccessPointSummary>,
): List<InjectionTargetAp> {
    val merged = linkedMapOf<String, InjectionTargetAp>()
    for (network in scanResults) {
        val key = network.bssid.lowercase()
        if (!isUnicastMac(key)) continue
        val existing = merged[key]
        if (existing == null || network.level > (existing.levelDbm ?: Int.MIN_VALUE)) {
            merged[key] = InjectionTargetAp(
                bssid = key,
                ssid = network.ssid.ifBlank { existing?.ssid.orEmpty() },
                frequencyMhz = network.frequency.takeIf { it > 0 } ?: existing?.frequencyMhz,
                levelDbm = network.level,
                deviceCount = existing?.deviceCount ?: 0,
                handshakeDeviceCount = existing?.handshakeDeviceCount ?: 0,
            )
        }
    }
    for (ap in accessPoints) {
        val key = ap.bssid.lowercase()
        if (!isUnicastMac(key)) continue
        val existing = merged[key]
        merged[key] = InjectionTargetAp(
            bssid = key,
            ssid = existing?.ssid?.takeIf(String::isNotBlank) ?: ap.ssid.orEmpty(),
            frequencyMhz = existing?.frequencyMhz,
            levelDbm = existing?.levelDbm ?: ap.signal?.latestDbm,
            deviceCount = maxOf(existing?.deviceCount ?: 0, ap.deviceCount),
            handshakeDeviceCount = maxOf(existing?.handshakeDeviceCount ?: 0, ap.handshakeDeviceCount),
        )
    }
    return merged.values.sortedWith(
        compareByDescending<InjectionTargetAp> { it.deviceCount > 0 }
            .thenByDescending { it.levelDbm ?: Int.MIN_VALUE }
            .thenBy { it.ssid }
            .thenBy { it.bssid },
    )
}

private fun sortDeviceOptions(devices: List<MonitorDevice>): List<MonitorDevice> =
    devices
        .filter { isUnicastMac(it.mac.lowercase()) }
        .distinctBy { it.mac.lowercase() }
        .sortedWith(
            compareBy<MonitorDevice> { it.probeOnly }
                .thenByDescending { it.realtime.signal?.latestDbm ?: Int.MIN_VALUE }
                .thenBy { it.mac.lowercase() },
        )

private fun buildInjectionRequest(
    mode: CaptureDeauthMode,
    monitor: CaptureMonitorInputState,
    selectedTarget: InjectionTargetAp?,
    frequencyText: String,
    countText: String,
    reasonText: String,
    clientSelection: String,
    customClientMac: String,
): CaptureDeauthRequest {
    if (mode == CaptureDeauthMode.INJECTION_TEST) {
        val frequency = frequencyText.toIntOrNull() ?: error("频率请填写整数")
        return CaptureDeauthRequest(
            mode = CaptureDeauthMode.INJECTION_TEST,
            monitorInputId = monitor.inputId,
            frequencyMhz = frequency,
            count = 0,
            reasonCode = 0,
        )
    }
    val target = selectedTarget ?: error("请选择目标接入点")
    val frequency = target.frequencyMhz
        ?: frequencyText.toIntOrNull()
        ?: error("该接入点暂未获取频率，请填写发送频率")
    val count = countText.toIntOrNull() ?: error("次数请填写0或1至100的整数")
    val reason = reasonText.toIntOrNull() ?: error("原因代码请填写0至254的整数")
    return CaptureDeauthRequest(
        mode = CaptureDeauthMode.DEAUTH,
        monitorInputId = monitor.inputId,
        frequencyMhz = frequency,
        ssid = target.ssid,
        bssid = target.bssid,
        clientMac = resolveClientMac(clientSelection, customClientMac),
        count = count,
        reasonCode = reason,
    )
}

private fun resolveClientMac(clientSelection: String, customClientMac: String): String? =
    when (clientSelection) {
        CLIENT_TARGET_ALL -> null
        CLIENT_TARGET_CUSTOM -> {
            val trimmed = customClientMac.trim().lowercase()
            require(trimmed.isNotEmpty()) { "请输入自定义客户端MAC地址，或改为选择全部" }
            require(isUnicastMac(trimmed)) { "客户端MAC地址格式不正确" }
            trimmed
        }
        else -> {
            val mac = clientSelection.lowercase()
            require(isUnicastMac(mac)) { "所选客户端MAC地址不正确" }
            mac
        }
    }

private fun formatTargetSummary(target: InjectionTargetAp): String = buildList {
    add(target.bssid)
    add(target.frequencyMhz?.let { "频率${it}MHz" } ?: "频率未知")
    target.levelDbm?.let { add("信号${it}dBm") }
    if (target.deviceCount > 0) add("设备${target.deviceCount}个")
    if (target.handshakeDeviceCount > 0) add("握手${target.handshakeDeviceCount}个")
}.joinToString("，")

private fun formatDeviceSummary(device: MonitorDevice, mac: String): String? = buildList {
    if (!device.name.isNullOrBlank()) add(mac)
    device.realtime.signal?.latestDbm?.let { add("信号${it}dBm") }
    if (device.successfulHandshakeCount > 0) add("已捕获握手")
    else if (device.handshakeCount > 0) add("有握手记录")
    if (device.probeOnly) add("仅探测")
}.joinToString("，").ifEmpty { null }

private fun defaultFrequencyText(monitor: CaptureMonitorInputState): String =
    monitor.frequencyMhz?.toString()
        ?: monitor.channels.firstOrNull()?.frequencyMhz?.toString()
        ?: "2412"

private fun String.isNumericInput(maxLength: Int): Boolean =
    length <= maxLength && all { it in '0'..'9' }

private val MAC = Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")

private fun isUnicastMac(value: String): Boolean =
    MAC.matches(value) && value != "ff:ff:ff:ff:ff:ff" && value.substringBefore(':').toInt(16) and 1 == 0
