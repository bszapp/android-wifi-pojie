package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** 应用离线导入和监听录制共用同一套原生查询及分页转换。 */
open class NativePcapQueries(private val parser: NativePcapParser) {
    private fun query(operation: String, request: JSONObject = JSONObject()): JSONObject =
        JSONObject(parser.queryJson(request.put("op", operation).toString()))

    fun health(): JSONObject = query("health")

    fun configure(options: CaptureParserOptions) {
        query("parserOptions", JSONObject()
            .put("showProbeOnly", options.showProbeOnly)
            .put("frameTypes", JSONArray(options.frameTypes))
            .put("allTypes", options.frameTypes == CaptureFrameTypes.all)
            .put("parseData", options.includesData))
    }

    fun range(): MonitorCommunicationRange = range(query("communicationRange"))

    fun window(request: CaptureReadWindow): MonitorCommunicationWindowPage {
        val filter = request.query
        require(request.start >= 0 && request.limit in 1..100 && filter.keyword.length <= 512)
        val args = JSONObject().put("start", request.start).put("limit", request.limit)
            .put("keyword", filter.keyword.trim()).put("accessPoint", filter.accessPoint.trim())
            .put("device", filter.device.trim()).put("protocols", JSONArray(filter.protocols))
            .put("contentKinds", JSONArray(filter.contentKinds)).put("statusGroups", JSONArray(filter.statusGroups))
        request.session?.let { args.put("sessionGeneration", it) }
        request.before?.let { require(it.size == 3); args.put("before", JSONArray(it.toList())) }
        val page = query("communicationWindow", args)
        return MonitorCommunicationWindowPage(range(page.getJSONObject("range")),
            page.getLong("count").coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            page.getJSONArray("records").objects().map(::communicationRecord),
            page.optJSONArray("next")?.let { cursor -> LongArray(3) { cursor.getLong(it) } })
    }

    fun options(request: CaptureReadOptions): MonitorCommunicationOptionsPage {
        val page = query("communicationOptions", JSONObject().put("sessionGeneration", request.session)
            .put("after", request.after).put("through", request.through))
        val groups = page.getJSONArray("statusGroups")
        return MonitorCommunicationOptionsPage(page.getJSONArray("pairs").strings(),
            page.getJSONArray("protocols").strings(), page.getJSONArray("contentKinds").strings(),
            List(groups.length()) { groups.getInt(it) }, page.getLong("next"))
    }

    fun records(session: Long, ranges: LongArray, keyword: String): MonitorCommunicationPage {
        require(ranges.size in 2..200 && ranges.size % 2 == 0 && keyword.length <= 512)
        val ids = linkedSetOf<Long>()
        for (index in ranges.indices step 2) {
            val from = ranges[index]
            val through = ranges[index + 1]
            require(from > 0 && through >= from && through - from < 100)
            for (id in from..through) {
                ids.add(id)
                require(ids.size <= 100)
            }
        }
        val page = query("communicationRecords", JSONObject().put("sessionGeneration", session)
            .put("ids", JSONArray(ids)).put("keyword", keyword))
        return MonitorCommunicationPage(
            range(page.getJSONObject("range")),
            page.getJSONArray("processedIds").let { values -> LongArray(values.length()) { values.getLong(it) } },
            page.getJSONArray("records").objects().map(::communicationRecord), keyword,
        )
    }

    fun search(session: Long, keyword: String, after: Long, through: Long): MonitorCommunicationSearchPage {
        require(keyword.length in 1..512 && after >= 0 && through >= after)
        val page = query("communicationSearch", JSONObject().put("sessionGeneration", session)
            .put("keyword", keyword).put("after", after).put("through", through))
        return MonitorCommunicationSearchPage(page.getLong("sessionGeneration"), keyword,
            page.getLong("nextId"), page.getLong("throughId"), page.getJSONArray("hits").objects().map {
                MonitorCommunicationSearchHit(it.getLong("id"), it.getLong("version"))
            })
    }

    fun updates(after: Long): WorldRecordUpdates {
        val page = query("recordUpdates", JSONObject().put("after", after))
        return WorldRecordUpdates(range(page.getJSONObject("range")), page.getLong("cursor"), page.getBoolean("reset"),
            page.getJSONArray("ids").let { ids -> LongArray(ids.length()) { ids.getLong(it) } })
    }

    fun detail(session: Long, bssid: String, mac: String, id: String, cursor: Long, channel: String): MonitorCommunicationDetailPage {
        require(id.toLong() > 0 && cursor >= 0)
        check(range().sessionGeneration == session) { "抓包数据已重置" }
        val selected = MonitorCommunicationChannel.valueOf(channel)
        val page = query("detail", JSONObject().put("sessionGeneration", session).put("id", id).put("cursor", cursor)
            .put("channel", selected.nativeName()).put("bssid", bssid.lowercase()).put("mac", mac.lowercase()))
        val record = communicationRecord(page.getJSONObject("record"))
        require(record.bssid.equals(bssid, true) && record.deviceMac.equals(mac, true)) { "通信记录与请求设备不匹配" }
        check(page.getLong("sessionGeneration") == session) { "抓包数据已重置" }
        val current = page.getLong("cursor")
        val next = page.getLong("nextCursor")
        val total = page.getLong("totalBytes")
        return MonitorCommunicationDetailPage(session, id, current,
            if (current <= page.getLong("oldestCursor")) -1 else page.getLong("previousCursor"),
            if (next >= total) -1 else next,
            Base64.decode(page.getString("dataBase64"), Base64.NO_WRAP), total,
            record.complete && !page.optBoolean("loading"), selected, record, page.getLong("startLine"),
            trimmed = page.optBoolean("trimmed"))
    }

    fun accessPoints(session: Long, after: String?): MonitorAccessPointPage {
        val page = entityPage("accessPoints", session, after)
        return MonitorAccessPointPage(page.getLong("sessionGeneration"), page.getLong("revision"), page.getBoolean("reset"),
            page.nullableString("nextAfter"), page.getJSONArray("values").objects().map(::accessPointSummary))
    }

    fun devices(session: Long, bssid: String, after: String?): MonitorDevicePage {
        val page = entityPage("devices", session, after, JSONObject().put("bssid", bssid.lowercase()))
        return MonitorDevicePage(page.getLong("sessionGeneration"), page.getLong("revision"), page.getBoolean("reset"),
            page.nullableString("nextAfter"), page.getJSONArray("values").objects().map(::device))
    }

    fun handshakes(session: Long, bssid: String, mac: String, after: String?): MonitorHandshakePage =
        handshakes(session, bssid, mac, after, publishedOnly = true)

    fun handshakes(session: Long, bssid: String, mac: String, after: String?, publishedOnly: Boolean): MonitorHandshakePage {
        val page = entityPage("handshakes", session, after, JSONObject().put("bssid", bssid.lowercase()).put("mac", mac.lowercase()).put("publishedOnly", publishedOnly))
        return MonitorHandshakePage(page.getLong("sessionGeneration"), page.getLong("revision"), page.getBoolean("reset"),
            page.nullableString("nextAfter"), page.getJSONArray("values").objects().map(::handshake))
    }

    fun disconnections(session: Long, after: String?): MonitorDisconnectionPage {
        val page = entityPage("disconnections", session, after)
        return MonitorDisconnectionPage(page.getLong("sessionGeneration"), page.getLong("revision"), page.getBoolean("reset"),
            page.nullableString("nextAfter"), page.getJSONArray("values").objects().map(::disconnection))
    }

    fun entityCounts(): Triple<Int, Int, Long> {
        val state = health()
        return Triple(state.optInt("accessPointCount"), state.optInt("disconnectionCount"), state.optLong("revision"))
    }

    fun nonHandshakeBytes(): Long = health().optLong("nonHandshakeBytes")

    fun bytes(): Long = health().optLong("totalCaptureBytes")

    fun allAccessPoints(): List<MonitorAccessPoint> {
        val generation = health().optLong("sessionGeneration")
        val result = ArrayList<MonitorAccessPoint>()
        var after: String? = null
        do {
            val page = accessPoints(generation, after)
            for (summary in page.values) {
                val deviceValues = ArrayList<MonitorDevice>()
                var deviceAfter: String? = null
                do {
                    val devicePage = devices(generation, summary.bssid, deviceAfter)
                    deviceValues += devicePage.values
                    deviceAfter = devicePage.nextAfter
                } while (deviceAfter != null)
                result += summary.asAccessPoint().copy(devices = deviceValues)
            }
            after = page.nextAfter
        } while (after != null)
        return result
    }

    fun changes(session: Long, afterRevision: Long): MonitorChangesPage {
        require(afterRevision >= 0L)
        val state = health()
        val generation = state.getLong("sessionGeneration")
        val after = if (session != 0L && session != generation) 0L else afterRevision
        val page = query("changes", JSONObject().put("sessionGeneration", generation).put("after", after).put("limit", 100))
        val changes = ArrayList<MonitorChange>()
        for (value in page.getJSONArray("values").objects()) {
            if (value.optBoolean("removed")) continue
            val entity = value.optString("entity")
            val key = value.optString("key")
            runCatching {
                when (entity) {
                    "accessPoint" -> changes += MonitorChange.AccessPoint(accessPoint(query("accessPoint", JSONObject().put("bssid", key))))
                    "device" -> {
                        val separator = key.indexOf('/')
                        if (separator > 0) {
                            val bssid = key.substring(0, separator)
                            val mac = key.substring(separator + 1)
                            changes += MonitorChange.Device(bssid, device(query("device", JSONObject().put("bssid", bssid).put("mac", mac))))
                        }
                    }
                    "handshake" -> {
                        val item = query("handshake", JSONObject().put("id", key))
                        if (item.optBoolean("canValidate")) changes += MonitorChange.Handshake(
                            item.getString("bssid"), item.getString("deviceMac"), handshake(item))
                    }
                    "disconnection" -> {
                        val item = query("disconnection", JSONObject().put("id", key))
                        if (item.length() > 0) changes += MonitorChange.Disconnection(disconnection(item))
                    }
                }
            }
        }
        val header = MonitorModeStatistics(
            sessionGeneration = state.optLong("sessionGeneration"),
            revision = state.optLong("revision"),
            recordedBytes = state.optLong("totalCaptureBytes"),
            nonHandshakeBytes = state.optLong("nonHandshakeBytes"),
        )
        return MonitorChangesPage(header, page.optLong("nextAfter", after), changes)
    }

    private fun entityPage(op: String, session: Long, after: String?, request: JSONObject = JSONObject()): JSONObject {
        request.put("sessionGeneration", session)
        if (after != null) request.put("after", after)
        return query(op, request)
    }

    private fun range(value: JSONObject) = MonitorCommunicationRange(value.getLong("sessionGeneration"),
        value.getLong("oldestAvailableId"), value.getLong("latestId"))

    private fun accessPointSummary(value: JSONObject): MonitorAccessPointSummary = MonitorAccessPointSummary(
        value.getString("bssid"), value.nullableString("ssid"),
        enumOr(value.optString("ssidVisibility", "UNKNOWN"), MonitorSsidVisibility.UNKNOWN),
        value.optJSONArray("securityProtocols")?.strings()?.mapNotNull { enumNullable<MonitorSecurityProtocol>(it) }.orEmpty(),
        signal(value.optJSONObject("signal")), value.optInt("deviceCount"), value.optInt("handshakeDeviceCount"))

    private fun accessPoint(value: JSONObject): MonitorAccessPoint {
        val summary = accessPointSummary(value)
        val devices = value.optJSONArray("devices")?.objects()?.map(::device).orEmpty()
        return summary.asAccessPoint().copy(devices = devices)
    }

    private fun device(value: JSONObject): MonitorDevice {
        val realtime = value.optJSONObject("realtime") ?: JSONObject()
        return MonitorDevice(value.getString("mac"), value.nullableString("name"),
            value.optJSONArray("frameGroups")?.objects().orEmpty().map { group ->
                MonitorFrameGroupStatistics(group.getString("id"), group.getString("displayName"),
                    group.getLong("packetCount"), group.getLong("byteCount"), group.optJSONArray("subtypes")?.objects().orEmpty().map { subtype ->
                        MonitorFrameSubtypeStatistics(subtype.getString("id"), subtype.getString("displayName"),
                            subtype.getLong("packetCount"), subtype.getLong("byteCount"))
                    })
            }, realtime = MonitorDeviceRealtime(realtime.optLong("uploadBytesPerSecond"), realtime.optLong("downloadBytesPerSecond"),
                signal(realtime.optJSONObject("signal"))), probeOnly = value.optBoolean("probeOnly"),
            protocol = enumOr(enumName(value.optString("protocol", "unknown")), MonitorDeviceProtocol.UNKNOWN),
            decryptionStatus = enumOr(enumName(value.optString("decryptionStatus", "protocolUnknown")), MonitorDecryptionStatus.PROTOCOL_UNKNOWN),
            communicationCount = value.optLong("communicationCount"), communicationRevision = value.optLong("communicationRevision"),
            parsedCommunicationCount = value.optLong("parsedCommunicationCount"), handshakeCount = value.optInt("handshakeCount"),
            successfulHandshakeCount = value.optInt("successfulHandshakeCount"))
    }

    private fun handshake(value: JSONObject): MonitorHandshakeRecord {
        val status = enumOr(enumName(value.optString("status", "unknown")), MonitorHandshakeStatus.UNKNOWN)
        val start = value.optLong("startUnixMillis")
        val last = value.optLong("lastUnixMillis", start)
        return MonitorHandshakeRecord(
            id = value.getString("id"), startUnixMillis = start,
            durationMillis = if (status == MonitorHandshakeStatus.UNKNOWN || status == MonitorHandshakeStatus.IN_PROGRESS) null else (last - start).coerceAtLeast(0L),
            status = status, canValidate = value.optBoolean("canValidate", false),
            captureQuality = enumOr(enumName(value.optString("captureQuality", "complete")), MonitorHandshakeCaptureQuality.COMPLETE),
            capturedSteps = value.optJSONArray("capturedSteps")?.strings()?.mapNotNull { enumNullable<MonitorHandshakeStep>(handshakeStepName(it)) }.orEmpty(),
            failedAtStep = value.nullableString("failedAtStep")?.let { enumNullable<MonitorHandshakeStep>(handshakeStepName(it)) },
            failureReason = value.nullableString("failureReason")?.let { enumNullable<MonitorHandshakeFailureReason>(enumName(it)) },
            m2AttemptCount = value.optInt("m2AttemptCount"), exportPacketCount = value.optInt("exportPacketCount"),
            hc22000 = value.nullableString("hc22000"),
            capturedPacketTypes = value.optJSONArray("capturedPacketTypes")?.strings()?.mapNotNull { enumNullable<MonitorHandshakePacketType>(it) }.orEmpty(),
        )
    }

    private fun disconnection(value: JSONObject): MonitorDisconnectionRecord = MonitorDisconnectionRecord(
        id = value.getString("id"), timestampUnixMillis = value.optLong("timestampUnixMillis"),
        bssid = value.optString("bssid"), deviceMac = value.optString("deviceMac"),
        type = enumOr(value.optString("type", "DISASSOCIATION"), MonitorDisconnectionType.DISASSOCIATION),
        reasonCode = if (value.isNull("reasonCode")) null else value.optInt("reasonCode"),
        exportPacketCount = value.optInt("exportPacketCount", 1))

    private fun communicationRecord(value: JSONObject): MonitorCommunicationRecord {
        return MonitorCommunicationRecord(value.getString("id"), value.getLong("timestampUnixMillis"),
            enumOr(value.getString("kind").uppercase(), MonitorCommunicationType.OTHER),
            value.optString("sourceAddress"), value.optString("destinationAddress"), value.optString("displaySummary", value.optString("summary")), value.optBoolean("complete"),
            bssid = value.optString("bssid"), deviceMac = value.optString("deviceMac"), ssid = value.optString("ssid"), deviceName = value.optString("deviceName"),
            uploadBytes = value.optLong("uploadBytes"), downloadBytes = value.optLong("downloadBytes"), revision = value.optLong("revision"),
            matchesSearch = value.optBoolean("matchesSearch", true), tcpStreamId = value.optString("tcpStreamId"),
            transport = enumOr(value.optString("transport", "other").uppercase(), MonitorCommunicationTransport.OTHER),
            method = value.optString("method"), url = value.optString("url"), domain = value.optString("domain"), protocol = value.optString("protocol"),
            peerAddress = value.optString("peerAddress"),
            statusCode = value.optInt("statusCode"), contentType = value.optString("contentType"),
            requestHeaderCount = value.optInt("requestHeaderCount"), responseHeaderCount = value.optInt("responseHeaderCount"),
            streamContainer = value.optBoolean("streamContainer"),
            messageCount = value.optLong("messageCount"),
            firstUnixMillis = value.optLong("firstUnixMillis", value.getLong("timestampUnixMillis")),
            handshake = value.optJSONObject("handshake")?.let(::handshake))
    }

    private fun signal(value: JSONObject?): MonitorSignalStatistics? = value?.let {
        MonitorSignalStatistics(it.optInt("latestDbm"), it.optDouble("averageDbm").toFloat(), it.optInt("minimumDbm"),
            it.optInt("maximumDbm"), it.optInt("sampleCount"), it.optLong("lastSeenUnixMillis"))
    }

    private fun handshakeStepName(value: String): String = when (value.lowercase()) {
        "eapol1" -> "EAPOL_MESSAGE_1"
        "eapol2" -> "EAPOL_MESSAGE_2"
        "eapol3" -> "EAPOL_MESSAGE_3"
        "eapol4" -> "EAPOL_MESSAGE_4"
        else -> enumName(value)
    }
    private fun enumName(value: String) = value.replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), "_").uppercase()
    private inline fun <reified T : Enum<T>> enumNullable(value: String): T? =
        runCatching { enumValueOf<T>(value.uppercase()) }.getOrNull()
    private fun <T : Enum<T>> enumOr(value: String, fallback: T): T =
        runCatching { java.lang.Enum.valueOf(fallback.javaClass, value.uppercase()) }.getOrDefault(fallback)
    private fun MonitorCommunicationChannel.nativeName(): String = name.lowercase().split('_').let { words ->
        words.first() + words.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
    }
    private fun JSONObject.nullableString(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
    private fun JSONArray.objects(): List<JSONObject> = List(length()) { getJSONObject(it) }
    private fun JSONArray.strings(): List<String> = List(length()) { getString(it) }
}
