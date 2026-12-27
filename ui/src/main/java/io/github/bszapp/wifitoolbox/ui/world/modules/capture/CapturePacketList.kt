package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.util.Base64
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationRecord
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationTransport
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private fun packetStage(record: MonitorCommunicationRecord, row: JSONObject): String {
    val stage = row.optInt("stage")
    if (row.has("flags")) {
        val flags = row.getInt("flags")
        val names = listOf("FIN", "SYN", "RST", "PSH", "ACK", "URG", "ECE", "CWR")
        val label = names.filterIndexed { i, _ -> (flags and (1 shl i)) != 0 }.joinToString("，").ifEmpty { "TCP" }
        return if (row.optBoolean("tlsGap")) label + "，缺段后TLS边界未确定" else label
    }
    return when (record.type) {
        MonitorCommunicationType.DHCP -> listOf("配置消息", "发现", "提供", "请求", "拒用", "确认", "拒绝", "释放", "查询").getOrNull(stage) ?: "DHCP类型" + stage
        MonitorCommunicationType.DNS -> if (stage == 1) "回复" else "查询"
        MonitorCommunicationType.ARP -> when (stage) { 1 -> "查询地址"; 2 -> "地址应答"; else -> "ARP操作" + stage }
        MonitorCommunicationType.ICMP -> icmpTitle(JSONObject().put("icmpType", stage)
            .put("sourceAddress", row.getString("source")).put("ipVersion", if (':' in row.getString("source")) 6 else 4))
        else -> "UDP"
    }
}

internal class CapturePacketState(val stream: Boolean = false) {
    var total by mutableIntStateOf(-1)
    var expanded by mutableStateOf(false)
    var selected by mutableStateOf<JSONObject?>(null)
    var sheet by mutableStateOf(false)
}

private const val packetBatch = 16

/** 直接挂到详情的懒列表。离开可见区的批次随组合释放，回滚时按序号重新读取。 */
internal fun LazyListScope.capturePacketList(record: MonitorCommunicationRecord, model: CaptureDetailViewModel,
    revision: Long, state: CapturePacketState, timeline: Boolean = false) {
    val identity = "packet:" + record.id + ":" + state.stream + ":"
    item(key = identity + "heading") {
        Row(Modifier.fillMaxWidth().then(if (timeline) Modifier else Modifier.clickable { state.expanded = !state.expanded })
            .padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            val title = when {
                state.stream -> "所属TCP连接"
                record.type == MonitorCommunicationType.HTTP -> "本次HTTP报文和连接控制包"
                timeline -> if (record.transport == MonitorCommunicationTransport.UDP) "UDP通信" else "TCP通信"
                else -> "通信过程和原始报文"
            }
            Text(title + if (state.total >= 0) "，共" + state.total + "个包" else "", modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
            if (!timeline) Text(if (state.expanded) "收起" else "展开", color = MiuixTheme.colorScheme.primary,
                style = MiuixTheme.textStyles.body2)
        }
        if (timeline) {
            val peer = record.peerAddress.ifBlank { record.destination }
            val label = when {
                record.domain.isBlank() || record.domain == peer -> "对端" + peer
                record.type == MonitorCommunicationType.DNS -> "查询" + record.domain + "，对端" + peer
                else -> record.domain + "（" + peer + "）"
            }
            Text(label, modifier = Modifier.padding(horizontal = 16.dp), color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                style = MiuixTheme.textStyles.footnote1)
        }
        if (state.stream && (timeline || state.expanded)) Text("复用连接时可能包含其他请求。",
            modifier = Modifier.padding(horizontal = 16.dp), color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            style = MiuixTheme.textStyles.footnote1)
    }
    if (!timeline && !state.expanded) return
    val batches = ((state.total.coerceAtLeast(1).toLong() + packetBatch - 1) / packetBatch).toInt()
    items(batches, key = { identity + it }, contentType = { "packetBatch" }) { batch ->
        val offset = batch.toLong() * packetBatch
        var rows by remember(state, batch) { mutableStateOf<List<JSONObject>?>(null) }
        var error by remember(state, batch) { mutableStateOf<String?>(null) }
        val version by rememberUpdatedState(record.revision to revision)
        LaunchedEffect(state, batch, model) {
            // 连续录制时保留已显示内容，合并读取期间的多次更新，避免频繁取消导致空白。
            snapshotFlow { version }.conflate().collect {
                try {
                    val page = model.packetPage(offset, bytes = false, stream = state.stream)
                    val values = withContext(Dispatchers.Default) {
                        val array = JSONArray(page.bytes.toString(Charsets.UTF_8))
                        List(array.length()) { array.getJSONObject(it) }
                    }
                    state.total = page.totalBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    rows = values
                    error = null
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = failure.message ?: "无法读取通信过程" }
            }
        }
        val timestamp = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT) }
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            if (error != null) Text(error.orEmpty(), color = MiuixTheme.colorScheme.error)
            else if (rows == null || state.total == 0) Text(if (rows == null) "正在读取报文" else "未保留相关报文",
                modifier = Modifier.heightIn(min = if (rows == null) 144.dp else 0.dp).padding(vertical = 12.dp),
                style = MiuixTheme.textStyles.body2)
            rows?.forEach { row ->
                key(row.getLong("id")) {
                    PacketRow(record, row, timestamp.format(Date(row.getLong("timestampUnixMillis"))), timeline || state.stream) {
                        state.selected = row
                        state.sheet = true
                    }
                }
            }
        }
    }
}

private fun readablePayload(data: ByteArray, truncated: Boolean = false): String? {
    var end = data.size
    if (truncated && end > 0) {
        var last = end - 1
        while (last > 0 && (data[last].toInt() and 0xc0) == 0x80) last--
        val head = data[last].toInt() and 255
        val size = when (head) { in 194..223 -> 2; in 224..239 -> 3; in 240..244 -> 4; else -> 1 }
        if (last + size > end) end = last
    }
    val value = String(data, 0, end, Charsets.UTF_8)
    return value.takeIf { it.isNotBlank() && it.none { c -> c == '\ufffd' || (c.isISOControl() && c !in "\r\n\t") } }
}

private fun packetPreview(row: JSONObject): String {
    val bytes = Base64.decode(row.optString("previewBase64"), Base64.NO_WRAP)
    if (bytes.isEmpty()) return "无载荷"
    val total = row.getInt("payloadBytes")
    val text = readablePayload(bytes, total > bytes.size)
    val shown = if (text == null) minOf(bytes.size, 32) else bytes.size
    val prefix = text ?: bytes.take(shown).joinToString(" ") { "%02x".format(it.toInt() and 255) }
    return prefix + if (shown < total) "..." else ""
}

@Composable
private fun PacketRow(record: MonitorCommunicationRecord, row: JSONObject, time: String, timeline: Boolean, open: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val secondary = colors.onSurfaceVariantSummary
    val incoming = row.optInt("direction") == 2
    val source = row.getString("source")
    val destination = row.getString("destination")
    val tint = if (incoming) colors.onSurface else colors.primary
    val stage = packetStage(record, row)
    val preview = remember(row) { packetPreview(row) }
    val track = if (!timeline) Modifier else Modifier.drawBehind {
        val left = 6.dp.toPx()
        for (x in listOf(left, size.width - left)) drawLine(secondary.copy(alpha = .35f),
            Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
    }
    Column(Modifier.fillMaxWidth().then(track).clickable(onClick = open).padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (timeline) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (incoming) destination else source, modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.footnote1, color = if (incoming) secondary else tint)
                Text(if (incoming) source else destination, modifier = Modifier.weight(1f), textAlign = TextAlign.End,
                    style = MiuixTheme.textStyles.footnote1, color = if (incoming) tint else secondary)
            }
            Canvas(Modifier.fillMaxWidth().padding(horizontal = 6.dp).height(12.dp)) {
                val y = size.height / 2
                val x = if (incoming) 0f else size.width
                val tail = size.width - x
                val wing = if (incoming) 7.dp.toPx() else -7.dp.toPx()
                drawCircle(tint, 3.dp.toPx(), Offset(tail, y))
                drawLine(tint, Offset(tail, y), Offset(x, y), 1.5.dp.toPx())
                for (dy in listOf(-y, y)) drawLine(tint, Offset(x, y), Offset(x + wing, y + dy), 1.5.dp.toPx())
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = if (timeline) 16.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            val direction = when (row.optInt("direction")) { 1 -> "发出"; 2 -> "收到"; else -> "" }
            Text(time + "，" + direction + stage + "，" + row.getInt("payloadBytes") + "字节",
                style = MiuixTheme.textStyles.footnote1, color = secondary)
            if (timeline) Text(preview, style = MiuixTheme.textStyles.body2,
                color = if (row.getInt("payloadBytes") == 0) secondary else colors.onSurface)
            else Text(source + "发往" + destination, style = MiuixTheme.textStyles.body2)
        }
    }
    if (!timeline) CaptureDivider()
}

@Composable
internal fun CapturePacketSheet(record: MonitorCommunicationRecord, model: CaptureDetailViewModel, state: CapturePacketState) {
    val row = state.selected ?: return
    val id = row.getLong("id")
    val colors = MiuixTheme.colorScheme
    var bytes by remember(id) { mutableStateOf<ByteArray?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(id, state, model) {
        try { bytes = model.packetPage(id, bytes = true, stream = state.stream).bytes }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "无法读取原始字节" }
    }
    SingleOverlayBottomSheet(show = state.sheet, title = "报文详情", onDismissRequest = { state.sheet = false },
        onDismissFinished = { state.selected = null }) {
        val raw = bytes
        val spans = row.optJSONArray("spans")
        val payload = remember(raw, row) {
            raw?.let {
                if (spans == null) it.copyOfRange(row.getInt("headerBytes"), it.size)
                else {
                    val result = ByteArray(row.getInt("payloadBytes"))
                    var at = 0
                    for (i in 0 until spans.length()) {
                        val span = spans.getJSONArray(i)
                        val start = span.getInt(0)
                        val size = span.getInt(1)
                        it.copyInto(result, at, start, start + size)
                        at += size
                    }
                    result
                }
            }
        }
        val text = remember(payload) { payload?.let { readablePayload(it) } }
        val horizontal = rememberScrollState()
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 580.dp), contentPadding = PaddingValues(start = 16.dp,
            end = 16.dp, bottom = 16.dp + WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding())) {
            item {
                CaptureKeyValue("抓包编号", row.getLong("packet").toString())
                CaptureKeyValue("时间", SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(Date(row.getLong("timestampUnixMillis"))))
                CaptureKeyValue("发送方", row.getString("source"))
                CaptureKeyValue("接收方", row.getString("destination"))
                CaptureKeyValue("报文类型", packetStage(record, row))
                if (row.has("seq")) {
                    CaptureKeyValue("序列号", row.getLong("seq").toString())
                    if ((row.getInt("flags") and 16) != 0) CaptureKeyValue("确认号", row.getLong("ack").toString())
                }
                if (row.getInt("headerBytes") > 0) CaptureKeyValue("报头长度", row.getInt("headerBytes").toString() + "字节")
                CaptureKeyValue("本次数据", row.getInt("payloadBytes").toString() + "字节")
                if (spans != null) CaptureKeyValue("本次字节偏移", (0 until spans.length()).joinToString("，") { index ->
                    val span = spans.getJSONArray(index)
                    span.getInt(0).toString() + "至" + (span.getInt(0) + span.getInt(1) - 1)
                })
                if (raw == null) Text(error ?: "正在读取原始字节", color = if (error != null) colors.error else colors.onSurface)
                if (text != null) SelectionContainer {
                    Text(text, modifier = Modifier.padding(vertical = 12.dp), style = MiuixTheme.textStyles.body2)
                }
            }
            if (raw != null) {
                if (spans != null && payload != null && text == null) packetHex("本次载荷", payload, horizontal)
                packetHex("完整原始报文", raw, horizontal)
            }
        }
    }
}

private fun LazyListScope.packetHex(title: String, data: ByteArray, horizontal: androidx.compose.foundation.ScrollState) {
    item { Text(title + "，" + data.size + "字节", style = MiuixTheme.textStyles.body2,
        fontWeight = FontWeight.Medium, modifier = Modifier.padding(vertical = 12.dp)) }
    items((data.size + 255) / 256) { block ->
        val offset = block * 256
        val dump = remember(data, block) { captureHex(data.copyOfRange(offset, minOf(data.size, offset + 256)), offset.toLong()) }
        SelectionContainer {
            Text(dump, fontFamily = FontFamily.Monospace, style = MiuixTheme.textStyles.footnote2,
                modifier = Modifier.horizontalScroll(horizontal))
        }
    }
}
