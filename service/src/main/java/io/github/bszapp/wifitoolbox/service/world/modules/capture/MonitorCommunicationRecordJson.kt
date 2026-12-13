package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import org.json.JSONObject

internal fun monitorCommunicationRecord(value: JSONObject) = MonitorCommunicationRecord(
    id = value.getString("id"), timestampUnixMillis = value.getLong("timestampUnixMillis"),
    type = MonitorCommunicationType.valueOf(value.getString("kind").uppercase()),
    source = value.getString("sourceAddress"), destination = value.getString("destinationAddress"),
    summary = value.getString("summary"), complete = value.getBoolean("complete"),
    bssid = value.getString("bssid"), deviceMac = value.getString("deviceMac"),
    ssid = value.optString("ssid"), deviceName = value.optString("deviceName"),
    uploadBytes = value.optLong("uploadBytes"), downloadBytes = value.optLong("downloadBytes"), revision = value.getLong("revision"),
    matchesSearch = value.optBoolean("matchesSearch", true),
    tcpStreamId = value.optString("tcpStreamId"),
    transport = MonitorCommunicationTransport.valueOf(value.optString("transport", "other").uppercase()),
    method = value.optString("method"), url = value.optString("url"), domain = value.optString("domain"),
    protocol = value.optString("protocol"), statusCode = value.optInt("statusCode"),
    contentType = value.optString("contentType"), requestHeaderCount = value.optInt("requestHeaderCount"),
    responseHeaderCount = value.optInt("responseHeaderCount"), streamContainer = value.optBoolean("streamContainer"),
    handshake = value.optJSONObject("handshake")?.let { data ->
        MonitorHandshakeRecord(
            id = data.getString("id"), startUnixMillis = data.getLong("startUnixMillis"),
            durationMillis = if (data.isNull("durationMillis")) null else data.getLong("durationMillis"), status = MonitorHandshakeStatus.valueOf(data.getString("status")),
            canValidate = true, hc22000 = data.getString("hc22000"),
            captureQuality = MonitorHandshakeCaptureQuality.valueOf(data.getString("captureQuality")),
            capturedSteps = data.getJSONArray("capturedSteps").let { steps ->
                List(steps.length()) { MonitorHandshakeStep.valueOf(steps.getString(it)) }
            },
            capturedPacketTypes = data.getJSONArray("capturedPacketTypes").let { types ->
                List(types.length()) { MonitorHandshakePacketType.valueOf(types.getString(it)) }
            },
            failedAtStep = if (data.isNull("failedAtStep")) null else
                data.optString("failedAtStep").takeIf(String::isNotBlank)?.let(MonitorHandshakeStep::valueOf),
            failureReason = if (data.isNull("failureReason")) null else
                data.optString("failureReason").takeIf(String::isNotBlank)?.let(MonitorHandshakeFailureReason::valueOf),
            m2AttemptCount = data.getInt("m2AttemptCount"), exportPacketCount = data.getInt("exportPacketCount"),
        )
    },
)
