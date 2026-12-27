package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationRecord
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationType
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun captureRecordSummary(record: MonitorCommunicationRecord): String =
    if (record.messageCount > 0) record.summary else when (record.type) {
    MonitorCommunicationType.DHCP -> if (record.summary.startsWith("DHCP")) "设备协商网络地址" else record.summary
    MonitorCommunicationType.DNS -> {
        val question = record.summary.startsWith("Query ")
        val names = record.summary.removePrefix("Query ").removePrefix("Response ").ifBlank { record.domain }
        (if (question) "查询域名" else "返回解析结果") + names
    }
    MonitorCommunicationType.ARP -> when {
        record.summary.startsWith("ARP who-has ") -> "查询" + record.destination + "的MAC地址"
        record.summary.startsWith("ARP is-at ") -> record.source + "对应" + record.summary.removePrefix("ARP is-at ")
        else -> "局域网地址解析"
    }
    MonitorCommunicationType.ICMP -> record.summary
    MonitorCommunicationType.TCP -> if (record.complete) "TCP连接已结束" else "TCP数据流，未确认完整结束"
    MonitorCommunicationType.UDP -> "UDP数据报，按通信端点汇总"
    MonitorCommunicationType.HTTP -> if (record.method.isBlank()) "仅捕获到HTTP响应" else record.method + " " + record.url
    MonitorCommunicationType.HTTPS -> record.protocol + "加密通信，" + record.domain.ifBlank { "未捕获域名" }
    MonitorCommunicationType.WPA_HANDSHAKE -> listOfNotNull(record.ssid.takeIf { it.isNotBlank() },
        record.handshake?.let(::handshakeStatusText)).joinToString("，")
    MonitorCommunicationType.OTHER -> if (record.summary == "Raw") "其他IP数据" else record.summary
}

private fun JSONObject.field(name: String): String = if (isNull(name)) "" else optString(name)

private fun duration(seconds: Long): String {
    if (seconds == 4294967295L) return "长期有效"
    val units = listOf(86400L to "天", 3600L to "小时", 60L to "分钟", 1L to "秒")
    var remaining = seconds
    return buildString {
        for ((size, unit) in units) {
            if (remaining >= size) append(remaining / size).append(unit)
            remaining %= size
        }
    }.ifEmpty { "0秒" }
}

@Composable
private fun Note(value: String) {
    Text(value, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
}

@Composable
private fun DhcpOverview(data: JSONObject) {
    val colors = MiuixTheme.colorScheme
    val type = data.optInt("messageType")
    val stages = remember(data) {
        val exchange = data.optJSONArray("exchange")
        buildMap {
            put(type, 1)
            for (index in 0 until (exchange?.length() ?: 0)) {
                val stage = exchange?.optJSONObject(index) ?: continue
                put(stage.optInt("type"), stage.optInt("count", 1))
            }
        }
    }
    val title = when (type) {
        1 -> "设备正在寻找可分配地址的服务器"
        2 -> "服务器提供了一个候选地址"
        3 -> "设备正在申请或续用地址"
        4 -> "设备发现地址冲突，拒绝使用该地址"
        5 -> "服务器已确认网络配置"
        6 -> "服务器未批准本次申请"
        7 -> "设备主动归还地址"
        8 -> "设备已有地址，正在查询网络配置"
        else -> "DHCP地址配置消息"
    }
    Text(title, style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium)
    val common = listOf(1 to "发现", 2 to "提供", 3 to "请求", 5 to "确认")
    val total = stages.values.sum()
    Note("同一设备的这次协商共捕获" + total + "条消息。申请地址通常需要多次收发，续租时可能只有请求和确认。")
    val visibleSteps = common + listOf(4 to "拒用", 6 to "拒绝", 7 to "释放", 8 to "查询").filter { it.first in stages }
    for (row in visibleSteps.chunked(4)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((number, name) in row) {
                val selected = number == type
                val captured = number in stages
                val background = when {
                    selected -> if (number == 6 || number == 4) colors.error else colors.primary
                    captured -> colors.tertiaryContainer
                    else -> colors.secondaryVariant
                }
                val foreground = when {
                    selected -> if (number == 6 || number == 4) colors.onError else colors.onPrimary
                    captured -> colors.onTertiaryContainer
                    else -> colors.onSurfaceVariantSummary
                }
                Column(Modifier.weight(1f).background(background, RoundedCornerShape(12.dp)).padding(vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(name, style = MiuixTheme.textStyles.subtitle, color = foreground)
                    Text(if (captured) stages.getValue(number).toString() + "条" else "未捕获",
                        style = MiuixTheme.textStyles.footnote1, color = foreground)
                    if (selected) Text("主要阶段", style = MiuixTheme.textStyles.footnote2, color = foreground)
                }
            }
            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
    if (type == 2) Note("候选地址还需设备请求和服务器确认。")
    if (type == 3 && 5 !in stages && 6 !in stages) Note("暂未捕获服务器的确认或拒绝消息，无法确定申请结果。")
    if (type == 3 && 5 in stages && 6 !in stages) Note("这次协商还捕获到了服务器的确认消息。")
    val fields = listOf("hostname" to "设备主机名", "requestedAddress" to "申请地址", "clientAddress" to "当前地址",
        "assignedAddress" to if (type == 2) "候选地址" else "分配地址", "serverAddress" to "DHCP服务器",
        "subnetMask" to "子网掩码", "domainName" to "本地域名", "relayAddress" to "中继地址")
    for ((key, label) in fields) {
        val value = data.field(key)
        if (value.isNotBlank() && !(key.endsWith("Address") && value == "0.0.0.0")) CaptureKeyValue(label, value)
    }
    for ((key, label) in listOf("routers" to "默认网关", "dnsServers" to "DNS服务器")) {
        val addresses = data.optJSONArray(key) ?: continue
        if (addresses.length() > 0) CaptureKeyValue(label, (0 until addresses.length()).joinToString("\n") { addresses.optString(it) })
    }
    if (data.has("leaseSeconds")) CaptureKeyValue("租期", duration(data.optLong("leaseSeconds")))
    if (data.has("transactionId")) CaptureKeyValue("事务编号", "0x" + data.optLong("transactionId").toString(16).padStart(8, '0'))
}

private fun dnsType(type: Int) = when (type) {
    1 -> "IPv4地址"
    2 -> "域名服务器"
    5 -> "别名"
    6 -> "权威信息"
    12 -> "反向查询"
    15 -> "邮件服务器"
    16 -> "文本"
    28 -> "IPv6地址"
    33 -> "服务位置"
    65 -> "HTTPS服务"
    else -> "类型" + type
}

@Composable
private fun DnsOverview(data: JSONObject) {
    val answers = data.optJSONArray("answers")
    val queries = data.optJSONArray("queries")
    val count = answers?.length() ?: 0
    val response = data.optBoolean("response")
    val title = if (!response) "设备发起域名查询" else when (data.optInt("responseCode")) {
        0 -> if (count == 0) "服务器未返回答案记录" else "返回" + count + "条解析结果"
        2 -> "域名服务器处理失败"
        3 -> "域名不存在"
        5 -> "服务器拒绝查询"
        else -> "服务器返回错误码" + data.optInt("responseCode")
    }
    Text(title, style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium)
    val exchange = data.optJSONArray("exchange")
    if (exchange != null) {
        var questions = 0L
        var replies = 0L
        for (index in 0 until exchange.length()) {
            val stage = exchange.getJSONObject(index)
            if (stage.optInt("type") == 0) questions += stage.optLong("count") else replies += stage.optLong("count")
        }
        Note(listOf(if (questions == 0L) "未捕获查询" else "查询" + questions + "次",
            if (replies == 0L) "未捕获回复" else "回复" + replies + "次").joinToString("，"))
    }
    for (index in 0 until minOf(queries?.length() ?: 0, 8)) {
        val question = queries?.optJSONObject(index) ?: continue
        CaptureKeyValue(dnsType(question.optInt("type")), question.field("name").ifBlank { "根域名" })
    }
    var expanded by remember(data) { mutableStateOf(false) }
    for (index in 0 until minOf(count, if (expanded) 48 else 4)) {
        val answer = answers?.optJSONObject(index) ?: continue
        CaptureKeyValue(dnsType(answer.optInt("type")), answer.field("data").take(512).ifBlank { "无数据" })
        if (answer.has("ttl")) Note(answer.field("name") + "，缓存时间" + duration(answer.optLong("ttl")))
    }
    if (count > 4) Text(if (expanded) "收起" else "展开更多结果", color = MiuixTheme.colorScheme.primary,
        modifier = Modifier.clickable { expanded = !expanded }.padding(vertical = 10.dp))
    if ((expanded && count > 48) || (queries?.length() ?: 0) > 8) Note("其余记录可在原始页查看。")
    if (data.optBoolean("truncated")) Note("服务器标记此响应已截断。")
}

internal fun icmpTitle(data: JSONObject): String {
    val kind = data.optInt("icmpType")
    return if (data.optInt("ipVersion") == 6) when (kind) {
        1 -> "目标不可达"
        2 -> "数据包过大"
        3 -> "转发超时"
        128 -> "请求回显，检查连通性"
        129 -> "收到回显应答"
        130 -> "查询组播成员"
        131, 143 -> "报告IPv6组播成员"
        132 -> "离开IPv6组播组"
        133 -> "查找路由器"
        134 -> "路由器通告网络配置"
        135 -> if (data.optString("sourceAddress") == "::") "检测IPv6地址冲突" else "查询邻居地址"
        136 -> "通告邻居地址"
        else -> "ICMPv6类型" + kind
    } else when (kind) {
        0 -> "回显应答"
        3 -> "目标不可达"
        5 -> "路由重定向"
        8 -> "回显请求，检查连通性"
        11 -> "转发超时"
        else -> "ICMP类型" + kind
    }
}

@Composable
internal fun CaptureProtocolOverview(record: MonitorCommunicationRecord, head: ByteArray?, binary: Boolean) {
    val colors = MiuixTheme.colorScheme
    val details = remember(head, record.type) {
        if (record.type in listOf(MonitorCommunicationType.DHCP, MonitorCommunicationType.DNS, MonitorCommunicationType.ARP,
                MonitorCommunicationType.ICMP, MonitorCommunicationType.OTHER) && head != null && head.firstOrNull() == '{'.code.toByte())
            runCatching { JSONObject(head.toString(Charsets.UTF_8)) }.getOrNull() else null
    }
    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(14.dp)) {
        when {
            record.type == MonitorCommunicationType.DHCP && details != null -> DhcpOverview(details)
            record.type == MonitorCommunicationType.DNS && details != null -> DnsOverview(details)
            record.type == MonitorCommunicationType.ARP && details != null -> {
                Text(if (details.optInt("operation") == 1) "查询局域网设备地址" else "设备通告地址对应关系",
                    style = MiuixTheme.textStyles.headline2)
                CaptureKeyValue("发送方IP", record.source)
                CaptureKeyValue("发送方MAC", details.field("senderMac"))
                CaptureKeyValue("目标IP", record.destination)
                if (details.field("targetMac") !in setOf("", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff"))
                    CaptureKeyValue("目标MAC", details.field("targetMac"))
            }
            record.type == MonitorCommunicationType.ICMP && details != null -> {
                Text(icmpTitle(details), style = MiuixTheme.textStyles.headline2)
                if (details.has("targetAddress")) CaptureKeyValue("查询的地址", details.field("targetAddress"))
                when (details.optInt("icmpType")) {
                    133 -> Note("设备正在查找能提供IPv6网络配置的路由器。")
                    143 -> {
                        Note("设备告诉路由器要收听哪些组播地址，以下为本次报告中的组播组。")
                        val groups = details.optJSONArray("multicastGroups")
                        for (index in 0 until (groups?.length() ?: 0)) {
                            val group = groups?.optJSONObject(index) ?: continue
                            val mode = when (group.optInt("mode")) {
                                1, 3 -> if (group.optInt("sources") == 0) "停止收听" else "仅收听指定来源"
                                2, 4 -> if (group.optInt("sources") == 0) "收听全部来源" else "排除指定来源"
                                5 -> "新增来源"
                                6 -> "屏蔽来源"
                                else -> "组播地址"
                            }
                            CaptureKeyValue(mode, group.field("address"))
                        }
                    }
                }
                CaptureKeyValue("类型和代码", details.field("icmpType") + " / " + details.field("icmpCode"))
                if (details.has("sequence")) CaptureKeyValue("序号", details.field("sequence"))
            }
            record.type == MonitorCommunicationType.HTTP -> {
                Text(when (record.statusCode) {
                    0 -> "暂未捕获响应"
                    in 200..299 -> "请求成功"
                    in 300..399 -> "重定向或缓存验证"
                    in 400..499 -> "请求未被接受"
                    in 500..599 -> "服务器处理失败"
                    else -> "HTTP响应"
                }, style = MiuixTheme.textStyles.headline2)
                if (record.method.isBlank()) Note("只捕获到响应，无法确定请求方法和路径。")
                Note("请求头" + record.requestHeaderCount + "项，响应头" + record.responseHeaderCount + "项。")
            }
            else -> {
                Text(captureRecordSummary(record), style = MiuixTheme.textStyles.headline2)
                when (record.type) {
                    MonitorCommunicationType.TCP, MonitorCommunicationType.UDP -> if (record.messageCount > 0) {
                        Note("同一设备与同一域名或IP之间的相邻报文间隔小于5秒时连续合并。通信页可查看收发顺序和每个包的数据。")
                        if (record.type == MonitorCommunicationType.TCP)
                            Note("已归入HTTP或HTTPS的载荷不计入本组。导出按抓包时间保留未识别的字节和重传。")
                        else Note("原始页按方向和抓包时间排列载荷，保留重复数据。" + if (binary) "当前方向含二进制数据。" else "")
                    } else if (record.type == MonitorCommunicationType.TCP) Note("通信页可按时间查看每次收发，包括重传。")
                    MonitorCommunicationType.HTTPS -> Note("应用正文保持加密，仅显示可见的连接信息。")
                    MonitorCommunicationType.OTHER -> if (details?.has("ipProtocol") == true)
                        CaptureKeyValue("IP协议号", details.field("ipProtocol"))
                    else -> Unit
                }
            }
        }
    }
    val up = record.uploadBytes.coerceAtLeast(0)
    val down = record.downloadBytes.coerceAtLeast(0)
    val total = up.toDouble() + down
    Spacer(Modifier.height(18.dp))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("上传" + formatMonitorByteCount(up), color = colors.primary, style = MiuixTheme.textStyles.body2)
        Text("下载" + formatMonitorByteCount(down), style = MiuixTheme.textStyles.body2)
    }
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(colors.secondaryVariant)) {
        if (up > 0) Spacer(Modifier.weight((up / total).toFloat()).fillMaxHeight().background(colors.primary))
        if (down > 0) Spacer(Modifier.weight((down / total).toFloat()).fillMaxHeight().background(colors.onSurfaceVariantSummary))
    }
    Spacer(Modifier.height(18.dp))
}
