package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationDetailPage
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationRecord
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private fun packetStage(record: MonitorCommunicationRecord, row: JSONObject): String {
    val stage = row.optInt("stage")
    if (row.has("flags")) {
        val flags = row.getInt("flags")
        val names = listOf("FIN", "SYN", "RST", "PSH", "ACK", "URG", "ECE", "CWR")
        return names.filterIndexed { i, _ -> (flags and (1 shl i)) != 0 }.joinToString(",").ifEmpty { "TCP" }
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

@Composable
private fun PacketAction(text: String, action: () -> Unit) {
    Text(text, color = MiuixTheme.colorScheme.primary, style = MiuixTheme.textStyles.body2,
        modifier = Modifier.clickable(onClick = action).padding(vertical = 12.dp, horizontal = 4.dp))
}

@Composable
internal fun CapturePacketList(record: MonitorCommunicationRecord, model: CaptureDetailViewModel,
    revision: Long, stream: Boolean = false) {
    val colors = MiuixTheme.colorScheme
    val timestamp = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT) }
    var expanded by rememberSaveable(record.id, stream) { mutableStateOf(false) }
    var offset by rememberSaveable(record.id, stream) { mutableLongStateOf(0L) }
    var selected by rememberSaveable(record.id, stream, offset) { mutableLongStateOf(-1L) }
    val title = when {
        stream -> "所属TCP连接的包"
        record.type == MonitorCommunicationType.HTTP -> "本次HTTP的TCP包"
        record.type == MonitorCommunicationType.HTTPS -> if (record.protocol == "QUIC") "底层UDP包" else "底层TCP包"
        record.type == MonitorCommunicationType.TCP || record.type == MonitorCommunicationType.UDP -> "各端点的" + record.type.name + "包"
        else -> "通信过程和原始报文"
    }
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), insideMargin = PaddingValues(14.dp)) {
        Row(Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 8.dp)) {
            Text(title, modifier = Modifier.weight(1f), style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium)
            Text(if (expanded) "收起" else "展开", color = colors.primary, style = MiuixTheme.textStyles.body2)
        }
        if (expanded) {
            var page by remember(record.id, stream, offset) { mutableStateOf<MonitorCommunicationDetailPage?>(null) }
            var error by remember(record.id, stream, offset) { mutableStateOf<String?>(null) }
            LaunchedEffect(record.id, record.revision, revision, offset, stream) {
                try {
                    val result = model.packetPage(offset, bytes = false, stream = stream)
                    if (offset > 0 && offset >= result.totalBytes) offset = 0L else page = result
                    error = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法读取通信过程"
                }
            }
            val current = page
            val rows = remember(current) { current?.let { JSONArray(it.bytes.toString(Charsets.UTF_8)) } }
            if (stream)
                Text("按时间显示整条TCP连接，复用连接时可能包含其他请求。", style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary)
            when {
                error != null -> Text(error.orEmpty(), color = colors.error)
                rows == null || current == null -> Text("正在读取报文", style = MiuixTheme.textStyles.body2)
                rows.length() == 0 -> Text("未保留相关报文", style = MiuixTheme.textStyles.body2)
                else -> {
                    Text("第" + (offset + 1) + "至" + (offset + rows.length()) + "条，共" + current.totalBytes + "条",
                        style = MiuixTheme.textStyles.footnote1, modifier = Modifier.padding(vertical = 8.dp))
                    for (index in 0 until rows.length()) {
                        val row = rows.getJSONObject(index)
                        val id = row.getLong("id")
                        val opened = selected == id
                        val time = timestamp.format(Date(row.getLong("timestampUnixMillis")))
                        val direction = when (row.optInt("direction")) { 1 -> "上行"; 2 -> "下行"; else -> "" }
                        CaptureDivider()
                        Column(Modifier.fillMaxWidth().clickable { selected = if (opened) -1L else id }.padding(vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(time + "，" + direction + packetStage(record, row), style = MiuixTheme.textStyles.body2,
                                fontWeight = FontWeight.Medium)
                            Text(row.getString("source") + "发往" + row.getString("destination"),
                                style = MiuixTheme.textStyles.footnote1, color = colors.onSurfaceVariantSummary)
                            val header = row.getInt("headerBytes")
                            val bytes = row.getInt("bytes")
                            val size = if (header == 0) bytes.toString() + "字节" else "报头" + header + "字节，载荷" + (bytes - header) + "字节"
                            Text("#" + row.getLong("packet") + "，" + size + if (opened) "，收起原始字节" else "，查看原始字节",
                                color = colors.primary, style = MiuixTheme.textStyles.footnote1)
                        }
                        if (opened) key(id) { PacketBytes(row, model, stream) }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        if (current.previousCursor >= 0) PacketAction("上一页") { offset = current.previousCursor }
                        Spacer(Modifier.weight(1f))
                        if (current.nextCursor >= 0) PacketAction("下一页") { offset = current.nextCursor }
                    }
                }
            }
        }
    }
}

@Composable
private fun PacketBytes(row: JSONObject, model: CaptureDetailViewModel, stream: Boolean) {
    val id = row.getLong("id")
    var block by remember(id) { mutableIntStateOf(0) }
    var bytes by remember(id) { mutableStateOf<ByteArray?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(id, stream) {
        try {
            bytes = model.packetPage(id, bytes = true, stream = stream).bytes
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "无法读取原始字节"
        }
    }
    if (row.has("messageBytes")) {
        val start = row.getInt("messageStart")
        Text("本次HTTP占用报文段偏移" + start + "至" + (start + row.getInt("messageBytes") - 1) + "的字节",
            style = MiuixTheme.textStyles.footnote1)
    }
    if (row.has("seq")) {
        val ack = if (row.getInt("flags") and 16 != 0) "，确认号" + row.getLong("ack") else ""
        Text("序列号" + row.getLong("seq") + ack, style = MiuixTheme.textStyles.footnote1)
    }
    val raw = bytes
    if (raw == null) {
        Text(error ?: "正在读取原始字节", style = MiuixTheme.textStyles.footnote1)
        return
    }
    val end = minOf(raw.size, block + 256)
    val dump = remember(raw, block) { captureHex(raw.copyOfRange(block, end), block.toLong()) }
    SelectionContainer {
        Text(dump, fontFamily = FontFamily.Monospace, style = MiuixTheme.textStyles.footnote2,
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 8.dp))
    }
    if (raw.size > 256) Row(Modifier.fillMaxWidth()) {
        if (block > 0) PacketAction("上256字节") { block -= 256 }
        Spacer(Modifier.weight(1f))
        if (end < raw.size) PacketAction("下256字节") { block += 256 }
    }
}
