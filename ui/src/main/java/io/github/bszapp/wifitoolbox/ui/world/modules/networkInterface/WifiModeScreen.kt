package io.github.bszapp.wifitoolbox.ui.world.modules.networkInterface

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SettingsInputAntenna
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModeState
import io.github.bszapp.wifitoolbox.ui.model.DefaultViewModel
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableBlur
import io.github.bszapp.wifitoolbox.ui.util.BlurredBar
import io.github.bszapp.wifitoolbox.ui.util.rememberBlurBackdrop
import io.github.bszapp.wifitoolbox.ui.world.rememberWorldCommands
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.TopAppBar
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
    val world by viewModel.world.snapshot.collectAsStateWithLifecycle()
    val target = world?.modules?.filter { it.kind == NetworkInterfaceKind }
        ?.let { modules -> modules.firstOrNull { it.name == "wlan0" } ?: modules.firstOrNull() }
    val client = remember(viewModel.world, target?.id) {
        if (world == null || target == null) null
        else NetworkInterfaceClient(viewModel.world, target.id)
    }
    var modeState by remember { mutableStateOf(NetworkInterfaceModeState()) }
    val commands = rememberWorldCommands()
    LaunchedEffect(client) {
        while (client != null) {
            modeState = client.state()
            delay(250)
        }
    }
    var showMonitorMode by rememberSaveable { mutableStateOf(false) }
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop(LocalEnableBlur.current)
    val barColor = if (backdrop != null) Color.Transparent else colorScheme.surface

    Scaffold(
        topBar = {
            BlurredBar(backdrop) {
                TopAppBar(
                    color = barColor,
                    title = "网卡模式",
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
                item {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp, vertical = 12.dp)
                            .fillMaxWidth(),
                    ) {
                        ArrowPreference(
                            title = "切换到monitor模式",
                            summary = "打开原有的monitor模式命令界面",
                            startAction = {
                                Icon(
                                    imageVector = Icons.Rounded.SettingsInputAntenna,
                                    modifier = Modifier.padding(end = 6.dp),
                                    contentDescription = "切换到monitor模式",
                                    tint = colorScheme.onBackground,
                                )
                            },
                            onClick = { showMonitorMode = true },
                        )
                        ArrowPreference(
                            title = "恢复普通模式",
                            summary = "执行原有的普通模式恢复流程",
                            startAction = {
                                Icon(
                                    imageVector = Icons.Rounded.RestartAlt,
                                    modifier = Modifier.padding(end = 6.dp),
                                    contentDescription = "恢复普通模式",
                                    tint = colorScheme.onBackground,
                                )
                            },
                            onClick = { client?.let { commands.run { modeState = it.restoreManaged() } } },
                        )
                    }
                }
            }
        }
    }

    MonitorModeSheet(
        show = showMonitorMode,
        onDismiss = { showMonitorMode = false },
        onExecute = { command ->
            showMonitorMode = false
            client?.let { commands.run { modeState = it.enterMonitor(command) } }
        },
    )
    WifiModeSwitchSheet(
        progress = modeState.operation,
        onInterrupt = { operation -> client?.let { commands.run { modeState = it.interrupt(operation) } } },
    )
    commands.FailureDialog()
}
