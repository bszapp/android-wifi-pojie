package io.github.bszapp.wifitoolbox.ui.world.modules.networkInterface

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.*
import io.github.bszapp.wifitoolbox.ui.model.DefaultViewModel
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableBlur
import io.github.bszapp.wifitoolbox.ui.util.BlurredBar
import io.github.bszapp.wifitoolbox.ui.util.rememberBlurBackdrop
import io.github.bszapp.wifitoolbox.ui.world.rememberWorldCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

@Composable
fun WifiModeScreen(viewModel: DefaultViewModel) {
    val navigator = LocalNavigator.current
    val client = remember(viewModel.world) { NetworkInterfaceClient(viewModel.world) }
    val commands = rememberWorldCommands()
    var state by remember { mutableStateOf(NetworkInterfaceModeState()) }
    var loaded by remember { mutableStateOf(false) }
    var readError by remember { mutableStateOf<String?>(null) }
    var newRadio by rememberSaveable { mutableStateOf<String?>(null) }
    var changeMode by rememberSaveable { mutableStateOf<PhysicalInterface?>(null) }
    var deleting by rememberSaveable { mutableStateOf<PhysicalInterface?>(null) }
    var showDeviceModes by rememberSaveable { mutableStateOf(false) }
    var showMonitorMode by rememberSaveable { mutableStateOf(false) }
    val ready = loaded && readError == null && !commands.busy && state.operation?.running != true

    fun submit(request: suspend NetworkInterfaceClient.() -> NetworkInterfaceModeState) {
        commands.run {
            state = client.request()
            readError = null
            loaded = true
        }
    }
    LaunchedEffect(client, commands.busy) {
        if (commands.busy) return@LaunchedEffect
        while (true) {
            try {
                val fresh = client.state()
                if (!commands.busy) {
                    state = fresh
                    readError = null
                    loaded = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                readError = e.message ?: "读取网卡状态失败"
            }
            delay(if (state.operation?.running == true) 350L else 2000L)
        }
    }
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop(LocalEnableBlur.current)
    val barColor = if (backdrop != null) Color.Transparent else colorScheme.surface

    Scaffold(
        topBar = {
            BlurredBar(backdrop) {
                TopAppBar(
                    color = barColor,
                    title = "物理网卡接口编辑器",
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            val layoutDirection = LocalLayoutDirection.current
                            Icon(
                                modifier = Modifier.graphicsLayer {
                                    if (layoutDirection == LayoutDirection.Rtl) scaleX = -1f
                                },
                                imageVector = MiuixIcons.Back,
                                contentDescription = "返回",
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            }
        },
        popupHost = { },
        contentWindowInsets = WindowInsets.systemBars.add(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Horizontal),
    ) { innerPadding ->
        Box(modifier = if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxHeight()
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = innerPadding,
                overscrollEffect = null,
            ) {
                val failure = readError
                if (failure != null || !loaded) item {
                    SmallTitle(text = failure ?: "正在读取物理网卡")
                }
                if (loaded && state.radios.isEmpty() && state.interfaces.isEmpty()) item {
                    SmallTitle(text = "未发现无线网卡")
                }
                val groups = state.interfaces.groupBy { it.phy }
                val radios = state.radios + if (groups.containsKey(null)) listOf("") else emptyList()
                for (phy in radios) {
                    val interfaces = groups[phy.takeIf { it.isNotEmpty() }].orEmpty()
                    item(key = "phy:$phy") {
                        SmallTitle(text = if (phy.isEmpty()) "未知物理网卡" else "物理网卡$phy")
                    }
                    items(interfaces, key = { "link:${it.index}:${it.name}" }) { link ->
                        Card(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth()) {
                            val enabled = ready && link.index > 0
                            val power = when (link.up) {
                                true -> "已开启"
                                false -> "已关闭"
                                null -> "开关状态未知"
                            }
                            SwitchPreference(
                                title = link.name,
                                summary = "${link.mode}，$power",
                                checked = link.up == true,
                                enabled = enabled && link.up != null,
                                onCheckedChange = { up ->
                                    submit { edit(InterfaceEdit(InterfacePowerAction, link.name, link.index,
                                        value = if (up) "up" else "down")) }
                                },
                            )
                            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(text = "切换模式", modifier = Modifier.weight(1f),
                                    enabled = enabled && link.up != null, onClick = { changeMode = link })
                                TextButton(text = "删除接口", modifier = Modifier.weight(1f),
                                    enabled = enabled, onClick = { deleting = link })
                            }
                        }
                    }
                    if (phy.isNotEmpty()) item(key = "add:$phy") {
                        Card(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth()) {
                            ArrowPreference(title = "新增接口", summary = "在${phy}上创建无线接口",
                                enabled = ready, onClick = { newRadio = phy })
                        }
                    }
                }
                item {
                    SmallTitle(text = "设备级操作")
                    Card(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth()) {
                        ArrowPreference(
                            title = "切换网卡模式",
                            summary = "使用设备预设进入monitor或恢复managed，可能影响其他接口",
                            enabled = ready,
                            onClick = { showDeviceModes = true },
                        )
                    }
                    val result = state.operation
                    if (result?.running == false && result.exitCode != null && result.exitCode != 0) {
                        SmallTitle(text = "上次模式命令退出码为${result.exitCode}，请核对接口状态")
                    }
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }

    newRadio?.let { phy ->
        InterfaceModeDialog(phy, null, ready && phy in state.radios, state.interfaces,
            onDismiss = { newRadio = null }, onApply = { change ->
                newRadio = null
                submit { edit(change) }
            })
    }
    changeMode?.let { link ->
        InterfaceModeDialog(link.name, link, ready && link in state.interfaces, state.interfaces,
            onDismiss = { changeMode = null }, onApply = { change ->
                changeMode = null
                submit { edit(change) }
            })
    }
    deleting?.let { link ->
        WindowDialog(show = true, title = "删除接口${link.name}？",
            summary = "将断开此接口的连接，协议核心会停止供给对应的网卡接口流。",
            onDismissRequest = { deleting = null }) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(text = "取消", modifier = Modifier.weight(1f), onClick = { deleting = null })
                TextButton(text = "删除", modifier = Modifier.weight(1f),
                    enabled = ready && link in state.interfaces, onClick = {
                        deleting = null
                        submit { edit(InterfaceEdit(DeleteInterfaceAction, link.name, link.index)) }
                    })
            }
        }
    }
    WindowDialog(show = showDeviceModes, title = "切换网卡模式",
        onDismissRequest = { showDeviceModes = false }) {
        Column {
            ArrowPreference(title = "切换到monitor模式", summary = "选择预设并确认设备命令",
                enabled = ready, onClick = { showDeviceModes = false; showMonitorMode = true })
            ArrowPreference(title = "恢复managed模式", summary = "恢复wlan0并重新启用系统WiFi",
                enabled = ready, onClick = {
                    showDeviceModes = false
                    submit { restoreManaged() }
                })
        }
    }
    MonitorModeSheet(
        show = showMonitorMode,
        onDismiss = { showMonitorMode = false },
        onExecute = { command ->
            showMonitorMode = false
            submit { enterMonitor(command) }
        },
    )
    WifiModeSwitchSheet(
        progress = state.operation,
        onInterrupt = { operation -> submit { interrupt(operation) } },
    )
    commands.FailureDialog()
}

@Composable
private fun InterfaceModeDialog(
    target: String,
    link: PhysicalInterface?,
    ready: Boolean,
    interfaces: List<PhysicalInterface>,
    onDismiss: () -> Unit,
    onApply: (InterfaceEdit) -> Unit,
) {
    var name by rememberSaveable(target) { mutableStateOf("") }
    val valid = name.matches(Regex("[A-Za-z0-9_.-]{1,15}")) && name != "." && name != ".."
    val duplicate = interfaces.any { it.name == name }
    WindowDialog(show = true, title = if (link == null) "在${target}上新增接口" else "切换${target}的模式",
        onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (link == null) {
                TextField(value = name, onValueChange = { name = it }, label = "接口名称",
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Text(if (duplicate) "接口名称已存在" else "名称限1至15个字母、数字、下划线、点或连字符",
                    color = colorScheme.onSurfaceVariantSummary)
            } else {
                Text("当前为${link.mode}，切换会中断此接口的连接。", color = colorScheme.onSurfaceVariantSummary)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (mode in listOf("managed", "monitor")) {
                    TextButton(text = mode, modifier = Modifier.weight(1f),
                        enabled = ready && if (link == null) valid && !duplicate else link.mode != mode,
                        onClick = {
                            onApply(if (link == null) InterfaceEdit(CreateInterfaceAction, target, argument = name, value = mode)
                                else InterfaceEdit(InterfaceModeAction, target, link.index, value = mode))
                        })
                }
            }
        }
    }
}
