package io.github.bszapp.wifitoolbox.ui.screen.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpConfiguration
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpMode
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpStatus
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.security.SecureRandom

@Composable
fun TerminalMcpSheet(
    show: Boolean,
    status: TerminalMcpStatus?,
    onConfigure: (TerminalMcpConfiguration) -> Unit,
    onDismiss: () -> Unit,
) {
    val configuration = status?.configuration ?: TerminalMcpConfiguration()
    var token by remember { mutableStateOf("") }
    LaunchedEffect(show, configuration.token) {
        if (show) token = configuration.token
    }
    val modes = TerminalMcpMode.entries

    SingleOverlayBottomSheet(
        show = show,
        title = "终端MCP服务",
        onDismissRequest = onDismiss,
        renderInRootScaffold = true,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SmallTitle(text = "服务控制", insideMargin = PaddingValues(horizontal = 16.dp, vertical = 8.dp))
            Card(colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.secondaryContainer)) {
                OverlayDropdownPreference(
                    title = "启用状态",
                    summary = when (configuration.mode) {
                        TerminalMcpMode.OFF -> "关闭"
                        TerminalMcpMode.SESSION -> "本次开启"
                        TerminalMcpMode.ALWAYS -> "始终开启"
                    },
                    items = listOf("关闭", "本次开启", "始终开启"),
                    selectedIndex = modes.indexOf(configuration.mode).coerceAtLeast(0),
                    enabled = status != null,
                    onSelectedIndexChange = { index ->
                        onConfigure(configuration.copy(mode = modes[index], token = token))
                    },
                )
                SwitchPreference(
                    title = "启用鉴权",
                    summary = if (configuration.authenticationEnabled) "客户端需要提供Bearer令牌" else "局域网客户端可以直接访问",
                    checked = configuration.authenticationEnabled,
                    enabled = status != null,
                    onCheckedChange = { enabled ->
                        onConfigure(configuration.copy(authenticationEnabled = enabled, token = token))
                    },
                )
                if (configuration.authenticationEnabled) {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        TextField(
                            value = token,
                            onValueChange = { token = it.replace("\r", "").replace("\n", "") },
                            label = "鉴权令牌",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                text = "随机生成",
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    val generated = randomToken()
                                    token = generated
                                    onConfigure(configuration.copy(token = generated))
                                },
                            )
                            TextButton(
                                text = "应用令牌",
                                modifier = Modifier.weight(1f),
                                enabled = token.isNotEmpty() && token != configuration.token,
                                colors = ButtonDefaults.textButtonColorsPrimary(),
                                onClick = { onConfigure(configuration.copy(token = token)) },
                            )
                        }
                    }
                }
            }

            SmallTitle(text = "服务状态", insideMargin = PaddingValues(horizontal = 16.dp, vertical = 8.dp))
            Card(colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.secondaryContainer)) {
                BasicComponent(
                    title = "运行状态",
                    summary = when {
                        status == null -> "服务未连接"
                        status.running -> "正在运行"
                        status.error != null -> "启动失败"
                        else -> "已经关闭"
                    },
                )
                BasicComponent(title = "绑定地址", summary = status?.bindAddress ?: "0.0.0.0")
                BasicComponent(
                    title = "实际端口",
                    summary = status?.port?.takeIf { it > 0 }?.toString() ?: "尚未监听",
                )
                status?.error?.let { message ->
                    BasicComponent(title = "错误信息", summary = message)
                }
            }

            if (status?.running == true) {
                SmallTitle(text = "访问地址", insideMargin = PaddingValues(horizontal = 16.dp, vertical = 8.dp))
                Card(colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.secondaryContainer)) {
                    status.addresses.forEach { address ->
                        BasicComponent(
                            title = address,
                            summary = "http://$address:${status.port}/mcp",
                        )
                    }
                }
            }
            Text(
                text = "端口3579被占用时会自动使用后续可用端口。关闭鉴权时，同一局域网内的客户端可以直接操作服务终端。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            Spacer(
                modifier = Modifier.height(
                    WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding() + 12.dp,
                ),
            )
        }
    }
}

private fun randomToken(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return bytes.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
