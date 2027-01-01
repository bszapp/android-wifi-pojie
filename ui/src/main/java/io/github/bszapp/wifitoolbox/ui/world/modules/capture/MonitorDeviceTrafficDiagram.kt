package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorFrameGroupStatistics
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorAccessPoint
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorDevice
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorSignalStatistics
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.wifiDetailColors
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 图中的信号和速率沿用服务数据，仅距捕获时间由 UI 时钟渲染。 */
@Composable
internal fun MonitorDeviceTrafficDiagram(accessPoint: MonitorAccessPoint, device: MonitorDevice) {
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                nowMillis = System.currentTimeMillis()
                delay(1_000L - nowMillis % 1_000L)
            }
        }
    }

    val colors = MiuixTheme.colorScheme
    val accent = colors.primary
    val muted = colors.onSurfaceVariantSummary
    Card(Modifier.fillMaxWidth(), cornerRadius = 18.dp, colors = wifiDetailColors()) {
        Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.background(accent, RoundedCornerShape(20.dp)).padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(Icons.Rounded.Smartphone, null, Modifier.size(17.dp), tint = colors.onPrimary)
                Text("本机抓取", style = MiuixTheme.textStyles.body2, color = colors.onPrimary,
                    fontWeight = FontWeight.SemiBold)
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Canvas(Modifier.matchParentSize()) {
                    for (side in listOf(-1, 1)) {
                        val start = Offset(center.x + side * (center.x - 36.dp.toPx()), size.height)
                        val end = Offset(center.x + side * 34.dp.toPx(), 0f)
                        val color = if (side < 0) accent else muted
                        drawLine(color, start, end, 1.5.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())))
                        arrowHead(start, end, color)
                    }
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 13.dp)) {
                    SignalReading(Modifier.weight(1f), accessPoint.signal, nowMillis, accent)
                    SignalReading(Modifier.weight(1f), device.realtime.signal, nowMillis, muted)
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Node(Icons.Rounded.Router, "接入点", accent)
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Rate(device.realtime.uploadBytesPerSecond, true, muted)
                    Rate(device.realtime.downloadBytesPerSecond, false, accent)
                }
                Node(Icons.Rounded.Smartphone, "目标设备", muted)
            }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Endpoint(Modifier.weight(1f), accessPoint.ssid?.takeIf { it.isNotBlank() }
                    ?: monitorNetworkPlaceholder(accessPoint), accessPoint.bssid, TextAlign.Start)
                Endpoint(Modifier.weight(1f), device.name?.takeIf { it.isNotBlank() && it != device.mac }
                    ?: "未知设备", device.mac, TextAlign.End)
            }
            HorizontalDivider(Modifier.padding(vertical = 9.dp), thickness = 0.5.dp)
            Text("虚线为本机接收的信号，实线为近5秒平均速率", style = MiuixTheme.textStyles.footnote1,
                color = muted, textAlign = TextAlign.Center)
        }
    }
}

private fun DrawScope.arrowHead(start: Offset, end: Offset, color: Color) {
    val delta = end - start
    val length = delta.getDistance()
    if (length == 0f) return
    val unit = delta / length
    val wing = Offset(-unit.y, unit.x) * 3.5.dp.toPx()
    val base = end - unit * 7.dp.toPx()
    drawLine(color, end, base + wing, 1.8.dp.toPx())
    drawLine(color, end, base - wing, 1.8.dp.toPx())
}

@Composable
private fun Node(icon: ImageVector, label: String, color: Color) {
    Column(Modifier.width(72.dp).background(color.copy(alpha = 0.10f), RoundedCornerShape(15.dp))
        .padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(27.dp), tint = color)
        Text(label, style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.SemiBold, color = color)
    }
}

@Composable
private fun SignalReading(modifier: Modifier, signal: MonitorSignalStatistics?, now: Long, color: Color) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(Modifier.background(MiuixTheme.colorScheme.surface, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (signal != null) Text("${signal.latestDbm} dBm", style = MiuixTheme.textStyles.body2,
                color = color, fontWeight = FontWeight.SemiBold)
            val seen = signal?.lastSeenUnixMillis?.takeIf { it > 0 }
            Text(if (seen == null) "暂无捕获" else "${formatCaptureAge(now, seen)}前",
                style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }
    }
}

@Composable
private fun Rate(bytes: Long, upload: Boolean, color: Color) {
    val label = if (upload) "上传" else "下载"
    val reading = "${formatMonitorByteCount(bytes)}/s"
    if (upload) Text(label + reading, style = MiuixTheme.textStyles.footnote1, color = color)
    Canvas(Modifier.fillMaxWidth().height(12.dp).padding(horizontal = 5.dp)) {
        val start = Offset(if (upload) size.width else 0f, center.y)
        val end = Offset(size.width - start.x, center.y)
        drawLine(color, start, end, 1.5.dp.toPx())
        arrowHead(start, end, color)
    }
    if (!upload) Text(label + reading, style = MiuixTheme.textStyles.footnote1, color = color)
}

@Composable
private fun Endpoint(modifier: Modifier, name: String, mac: String, align: TextAlign) {
    Column(modifier) {
        Text(name, Modifier.fillMaxWidth(), style = MiuixTheme.textStyles.body2, textAlign = align,
            fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(mac, Modifier.fillMaxWidth(), fontSize = 11.sp,
            textAlign = align, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
}

@Composable
private fun frameColor(id: String): Color = with(MiuixTheme.colorScheme) {
    when (id) {
        "data" -> primary
        "control" -> onSurfaceVariantSummary
        "other" -> onSurface
        else -> lerp(primary, error, 0.72f)
    }
}

private fun subtypeColor(base: Color, surface: Color, index: Int): Color =
    lerp(base, surface, 0.12f + (index % 3) * 0.19f)

@Composable
internal fun FrameSubtypeMark(groupId: String, index: Int) {
    val tint = subtypeColor(frameColor(groupId), MiuixTheme.colorScheme.surface, index)
    Spacer(Modifier.size(9.dp).background(tint, RoundedCornerShape(3.dp)))
    Spacer(Modifier.width(7.dp))
}

@Composable
internal fun FrameDistribution(groups: List<MonitorFrameGroupStatistics>, expanded: MutableMap<String, Boolean>) {
    val total = groups.sumOf { it.packetCount }
    if (total <= 0) return
    val colors = MiuixTheme.colorScheme
    val palette = groups.map { frameColor(it.id) }
    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.weight(1f).aspectRatio(1f), contentAlignment = Alignment.Center) {
            Canvas(Modifier.matchParentSize()) {
                val radius = size.minDimension / 2
                fun arc(start: Float, sweep: Float, inner: Boolean, color: Color) {
                    if (sweep <= 0) return
                    val r = radius * if (inner) 0.67f else 0.91f
                    val gap = if (sweep >= 360f) 0f else minOf(2f, sweep * 0.12f)
                    drawArc(color, start + gap / 2, sweep - gap, false,
                        topLeft = center - Offset(r, r), size = Size(r * 2, r * 2),
                        style = Stroke(radius * if (inner) 0.24f else 0.18f))
                }
                var angle = -90f
                groups.forEachIndexed { i, group ->
                    val color = palette[i]
                    val sweep = 360f * group.packetCount / total
                    arc(angle, sweep, true, color)
                    var subAngle = angle
                    group.subtypes.forEachIndexed { j, subtype ->
                        val part = 360f * subtype.packetCount / total
                        arc(subAngle, part, false, subtypeColor(color, colors.surface, j))
                        subAngle += part
                    }
                    angle += sweep
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(total.toString(), fontSize = if (total < 1000000) 14.sp else 11.sp, fontWeight = FontWeight.Bold)
                Text("总包数", fontSize = 11.sp, color = colors.onSurfaceVariantSummary)
            }
        }
        Column(Modifier.weight(1.12f)) {
            Text("内环类型，外环子类型", style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
            groups.forEachIndexed { i, group ->
                Row(Modifier.fillMaxWidth().clickable(enabled = group.subtypes.isNotEmpty()) {
                    expanded[group.id] = expanded[group.id] != true
                }.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.size(9.dp).background(palette[i], RoundedCornerShape(3.dp)))
                    Text(group.displayName, Modifier.weight(1f).padding(start = 5.dp), style = MiuixTheme.textStyles.body2)
                    Text(formatMonitorByteCount(group.byteCount),
                        style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
    HorizontalDivider(Modifier.padding(horizontal = 14.dp), thickness = 0.5.dp)
}

private fun formatCaptureAge(nowMillis: Long, capturedMillis: Long): String {
    val seconds = (nowMillis - capturedMillis).coerceAtLeast(0L) / 1_000L
    return when {
        seconds < 60L -> "${seconds}秒"
        seconds < 3_600L -> "${seconds / 60L}分"
        seconds < 86_400L -> "${seconds / 3_600L}时"
        else -> "${seconds / 86_400L}天"
    }
}
