package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.state.ToggleableState
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureFrameTypes
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.TextButton
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureParserOptions
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.wifiDetailColors
import io.github.bszapp.wifitoolbox.ui.world.ListPageMenuOption
import io.github.bszapp.wifitoolbox.ui.world.ListToolbarAction
import io.github.bszapp.wifitoolbox.ui.world.WorldToolbarMenu
import java.util.Locale
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val MB = CaptureParserOptions.WARNING_BYTES

@Composable
internal fun CaptureParserMenu(
    options: CaptureParserOptions?,
    frameBytes: Map<String, Long>,
    backlogBytes: Long,
    skippedBytes: Long,
    fileAction: ListPageMenuOption,
    onChange: (CaptureParserOptions) -> Unit,
) {
    var show by remember { mutableStateOf(false) }
    val more = ListToolbarAction.MORE
    val settings = options ?: CaptureParserOptions()
    WorldToolbarMenu(more.icon, more.description, listOf(
        fileAction,
        ListPageMenuOption("probe", "显示仅探测设备", selected = settings.showProbeOnly,
            enabled = options != null) {
            onChange(settings.copy(showProbeOnly = !settings.showProbeOnly))
        },
        ListPageMenuOption("scope", "解析范围", enabled = options != null,
            summary = when (settings.frameTypes) {
                CaptureFrameTypes.minimalSsid -> "最小ssid探测"
                CaptureFrameTypes.minimalWpa -> "最小WPA握手量"
                CaptureFrameTypes.scanAssociationWpa -> "扫描+关联事件+WPA握手"
                CaptureFrameTypes.all -> "全部数据"
                else -> "已选${settings.frameTypes.size}种帧"
            }) { show = true },
    ))
    SingleOverlayBottomSheet(show = show, title = "解析范围", enableNestedScroll = true,
        renderInRootScaffold = true, onDismissRequest = { show = false }) {
        CaptureRangeContent(settings, frameBytes, backlogBytes, skippedBytes, onChange)
    }
}

private val frameNames = mapOf(
    "management" to listOf("关联请求", "关联响应", "重新关联请求", "重新关联响应", "探测请求", "探测响应",
        "定时公告", "保留子类型7", "信标", "ATIM", "解除关联", "身份验证", "解除身份验证", "动作帧", "无确认动作帧", "保留子类型15"),
    "control" to listOf("保留子类型0", "保留子类型1", "触发帧", "TACK", "波束成形报告轮询", "VHT NDP公告",
        "控制帧扩展", "控制包装帧", "块确认请求", "块确认", "省电轮询", "请求发送", "允许发送", "确认", "CF-End", "CF-End + CF-Ack"),
    "data" to listOf("数据", "Data + CF-Ack", "Data + CF-Poll", "Data + CF-Ack + CF-Poll", "空数据",
        "CF-Ack（无数据）", "CF-Poll（无数据）", "CF-Ack + CF-Poll（无数据）", "QoS数据", "QoS Data + CF-Ack",
        "QoS Data + CF-Poll", "QoS Data + CF-Ack + CF-Poll", "QoS空数据", "保留子类型13", "QoS CF-Poll（无数据）",
        "QoS CF-Ack + CF-Poll（无数据）"),
    "other" to List(16) { "扩展帧子类型$it" },
)
private val frameGroups = CaptureFrameTypes.ids.groupBy { it.substringBefore('.') }
private val groupNames = mapOf("management" to "管理帧", "control" to "控制帧", "data" to "数据帧", "other" to "其他帧")

private fun rangeSize(bytes: Long): String = when {
    bytes >= 1024L * MB -> String.format(Locale.ROOT, "%.1fGB", bytes.toDouble() / (1024L * MB))
    bytes >= MB -> String.format(Locale.ROOT, "%.1fMB", bytes.toDouble() / MB)
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1fKB", bytes / 1024.0)
    else -> "${bytes}B"
}

@Composable
private fun CaptureRangeContent(
    options: CaptureParserOptions, frameBytes: Map<String, Long>, backlog: Long, skippedBytes: Long,
    onChange: (CaptureParserOptions) -> Unit,
) {
    fun sizeOf(ids: Collection<String>) = rangeSize(ids.sumOf { frameBytes[it] ?: 0L })
    val selected = options.frameTypes
    val colors = MiuixTheme.colorScheme
    var expanded by remember { mutableStateOf<String?>(null) }
    fun change(types: Set<String>) {
        if (types != selected) onChange(options.copy(frameTypes = types))
    }
    Column(Modifier.fillMaxWidth().heightIn(max = LocalWindowInfo.current.containerDpSize.height * 0.72f),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(text = "最小ssid探测（${sizeOf(CaptureFrameTypes.minimalSsid)}）", modifier = Modifier.fillMaxWidth(),
            onClick = { change(CaptureFrameTypes.minimalSsid) })
        TextButton(text = "最小WPA握手量（${sizeOf(CaptureFrameTypes.minimalWpa)}）", modifier = Modifier.fillMaxWidth(),
            onClick = { change(CaptureFrameTypes.minimalWpa) })
        TextButton(text = "扫描+关联事件+WPA握手（${sizeOf(CaptureFrameTypes.scanAssociationWpa)}）", modifier = Modifier.fillMaxWidth(),
            onClick = { change(CaptureFrameTypes.scanAssociationWpa) })
        TextButton(text = "全部数据（${sizeOf(CaptureFrameTypes.all)}）", modifier = Modifier.fillMaxWidth(),
            onClick = { change(CaptureFrameTypes.all) })
        if (backlog >= MB) ParserBacklog(options, backlog, skippedBytes, onChange)
        LazyColumn(Modifier.weight(1f, fill = false)) {
            frameGroups.forEach { (group, ids) ->
                val count = ids.count(selected::contains)
                val all = count == ids.size
                item(key = group) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(state = when {
                            all -> ToggleableState.On
                            count == 0 -> ToggleableState.Off
                            else -> ToggleableState.Indeterminate
                        }, onClick = { change(if (all) selected - ids.toSet() else selected + ids) })
                        Row(Modifier.weight(1f).clickable { expanded = if (expanded == group) null else group }
                            .padding(start = 12.dp, top = 16.dp, bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(groupNames.getValue(group), Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                            Text(sizeOf(ids), Modifier.padding(end = 12.dp), color = colors.onSurface, style = MiuixTheme.textStyles.body2)
                            Text("$count/${ids.size}", color = colors.onSurfaceVariantSummary, style = MiuixTheme.textStyles.body2)
                            Text(if (expanded == group) "收起" else "展开", Modifier.padding(start = 12.dp),
                                style = MiuixTheme.textStyles.body2, color = colors.primary)
                        }
                    }
                }
                if (expanded == group) items(ids, key = { it }) { id ->
                    val checked = id in selected
                    val label = when (id) {
                        "data.eapol" -> "EAPOL"
                        "other.unclassified" -> "未分类"
                        else -> frameNames.getValue(group)[id.substringAfter('.').toInt()]
                    }
                    Row(Modifier.fillMaxWidth().clickable { change(if (checked) selected - id else selected + id) }
                        .padding(start = 40.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(label, Modifier.weight(1f), style = MiuixTheme.textStyles.body2)
                        Text(rangeSize(frameBytes[id] ?: 0L), Modifier.padding(horizontal = 8.dp),
                            style = MiuixTheme.textStyles.body2, color = colors.onSurfaceVariantSummary)
                        Checkbox(state = if (checked) ToggleableState.On else ToggleableState.Off, onClick = null)
                    }
                }
            }
        }
    }
}

internal fun LazyListScope.parserBacklogWarning(
    options: CaptureParserOptions,
    backlogBytes: Long,
    skippedBytes: Long,
    onChange: (CaptureParserOptions) -> Unit,
) {
    if (backlogBytes < MB) return
    item { ParserBacklog(options, backlogBytes, skippedBytes, onChange) }
}

@Composable
internal fun ParserBacklog(options: CaptureParserOptions, backlogBytes: Long, skippedBytes: Long, onChange: (CaptureParserOptions) -> Unit) {
    if (backlogBytes < MB) return
    val colors = MiuixTheme.colorScheme
    Card(Modifier.fillMaxWidth(), cornerRadius = 16.dp, colors = wifiDetailColors()) {
        val size = rangeSize(backlogBytes)
        val link = TextLinkStyles(SpanStyle(color = colors.primary, fontWeight = FontWeight.SemiBold,
            textDecoration = TextDecoration.Underline))
        Text(buildAnnotatedString {
            append("当前解析器落后$size")
            if (options.frameTypes.any { it !in CaptureFrameTypes.scanAssociationWpa }) {
                append("，可")
                withLink(LinkAnnotation.Clickable("skipCommunication", link) {
                    onChange(options.copy(frameTypes = CaptureFrameTypes.scanAssociationWpa))
                }) { append("跳过通信数据解析") }
                append("以节约性能")
            } else {
                append("，已跳过${rangeSize(skippedBytes)}")
            }
        }, Modifier.fillMaxWidth().background(colors.error.copy(alpha = 0.09f)).padding(12.dp),
            style = MiuixTheme.textStyles.body2, color = colors.onSurface)
    }
}
