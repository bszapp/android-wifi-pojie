package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

enum class MonitorCaptureClearStage { PREPARING, SWITCHING, FINISHED }

@Parcelize
data class MonitorCaptureClearProgress(
    val handshakesOnly: Boolean,
    val isRunning: Boolean,
    val stage: MonitorCaptureClearStage = MonitorCaptureClearStage.PREPARING,
    val processedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val operationId: Long = 0L,
) : Parcelable

@Parcelize
data class MonitorModeStatistics(
    val sessionGeneration: Long = 0L,
    val revision: Long = 0L,
    val recordedBytes: Long = 0L,
    val channel: Int = 0,
    val frequencyMhz: Int = 0,
    val accessPoints: List<MonitorAccessPoint> = emptyList(),
    val disconnections: List<MonitorDisconnectionRecord> = emptyList(),
    val nonHandshakeBytes: Long = 0L,
) : Parcelable

@Parcelize
data class MonitorAccessPoint(
    val bssid: String,
    val ssid: String?,
    val ssidVisibility: MonitorSsidVisibility = MonitorSsidVisibility.UNKNOWN,
    val securityProtocols: List<MonitorSecurityProtocol> = emptyList(),
    val signal: MonitorSignalStatistics? = null,
    val devices: List<MonitorDevice>,
) : Parcelable

@Parcelize
data class MonitorAccessPointSummary(
    val bssid: String,
    val ssid: String?,
    val ssidVisibility: MonitorSsidVisibility = MonitorSsidVisibility.UNKNOWN,
    val securityProtocols: List<MonitorSecurityProtocol> = emptyList(),
    val signal: MonitorSignalStatistics? = null,
    val deviceCount: Int = 0,
    val handshakeDeviceCount: Int = 0,
) : Parcelable {
    fun asAccessPoint(): MonitorAccessPoint = MonitorAccessPoint(
        bssid = bssid,
        ssid = ssid,
        ssidVisibility = ssidVisibility,
        securityProtocols = securityProtocols,
        signal = signal,
        devices = emptyList(),
    )
}

enum class MonitorSecurityProtocol { WPA, WPA2 }

enum class MonitorSsidVisibility { UNKNOWN, VISIBLE, HIDDEN }

@Parcelize
data class MonitorDevice(
    val mac: String,
    val name: String?,
    val frameGroups: List<MonitorFrameGroupStatistics> = emptyList(),
    val handshakes: List<MonitorHandshakeRecord> = emptyList(),
    val realtime: MonitorDeviceRealtime = MonitorDeviceRealtime(),
    val probeOnly: Boolean = false,
    val protocol: MonitorDeviceProtocol = MonitorDeviceProtocol.UNKNOWN,
    val decryptionStatus: MonitorDecryptionStatus = MonitorDecryptionStatus.PROTOCOL_UNKNOWN,
    val communicationCount: Long = 0L,
    val communicationRevision: Long = 0L,
    val parsedCommunicationCount: Long = 0L,
    val handshakeCount: Int = handshakes.size,
    val successfulHandshakeCount: Int = handshakes.count {
        it.status == MonitorHandshakeStatus.SUCCESS &&
            it.captureQuality == MonitorHandshakeCaptureQuality.COMPLETE
    },
) : Parcelable

@Parcelize
data class MonitorAccessPointPage(
    val sessionGeneration: Long,
    val revision: Long,
    val reset: Boolean,
    val nextAfter: String?,
    val values: List<MonitorAccessPointSummary>,
) : Parcelable

@Parcelize
data class MonitorDevicePage(
    val sessionGeneration: Long,
    val revision: Long,
    val reset: Boolean,
    val nextAfter: String?,
    val values: List<MonitorDevice>,
) : Parcelable

@Parcelize
data class MonitorHandshakePage(
    val sessionGeneration: Long,
    val revision: Long,
    val reset: Boolean,
    val nextAfter: String?,
    val values: List<MonitorHandshakeRecord>,
) : Parcelable

@Parcelize
data class MonitorDisconnectionPage(
    val sessionGeneration: Long,
    val revision: Long,
    val reset: Boolean,
    val nextAfter: String?,
    val values: List<MonitorDisconnectionRecord>,
) : Parcelable

@Parcelize
data class MonitorHandshakeRecord(
    val id: String,
    val startUnixMillis: Long,
    val durationMillis: Long?,
    val status: MonitorHandshakeStatus,
    val canValidate: Boolean,
    val captureQuality: MonitorHandshakeCaptureQuality = MonitorHandshakeCaptureQuality.COMPLETE,
    val capturedSteps: List<MonitorHandshakeStep> = emptyList(),
    val failedAtStep: MonitorHandshakeStep? = null,
    val failureReason: MonitorHandshakeFailureReason? = null,
    val m2AttemptCount: Int = 0,
    val exportPacketCount: Int = 0,
    val hc22000: String? = null,
    val capturedPacketTypes: List<MonitorHandshakePacketType> = emptyList(),
) : Parcelable

enum class MonitorHandshakePacketType {
    SSID_CONTEXT,
    AUTHENTICATION_REQUEST, AUTHENTICATION_RESPONSE,
    ASSOCIATION_REQUEST, ASSOCIATION_RESPONSE,
    REASSOCIATION_REQUEST, REASSOCIATION_RESPONSE,
    EAPOL1, EAPOL2, EAPOL3, EAPOL4,
    DEAUTHENTICATION, DISASSOCIATION,
}

enum class MonitorHandshakeCaptureQuality { COMPLETE, DATA_INCOMPLETE, PARTIALLY_MISSING }

enum class MonitorHandshakeStatus { IN_PROGRESS, SUCCESS, FAILED, UNKNOWN }

enum class MonitorHandshakeStep {
    AUTHENTICATION,
    ASSOCIATION,
    EAPOL_MESSAGE_1,
    EAPOL_MESSAGE_2,
    EAPOL_MESSAGE_3,
    EAPOL_MESSAGE_4,
    DISCONNECTION,
}

enum class MonitorHandshakeFailureReason {
    ROUTER_REJECTED_CONNECTION,
    M2_RETRY_LIMIT_EXCEEDED,
    DISCONNECTED_AFTER_M2,
    DISCONNECTED_DURING_HANDSHAKE,
    REPLACED_BY_NEW_ATTEMPT,
}

@Parcelize
data class MonitorDisconnectionRecord(
    val id: String,
    val timestampUnixMillis: Long,
    val bssid: String,
    val deviceMac: String,
    val type: MonitorDisconnectionType,
    val reasonCode: Int? = null,
    val exportPacketCount: Int = 1,
) : Parcelable

enum class MonitorDisconnectionType { DISASSOCIATION, DEAUTHENTICATION }

@Parcelize
data class MonitorFrameGroupStatistics(
    val id: String,
    val displayName: String,
    val packetCount: Long,
    val byteCount: Long,
    val subtypes: List<MonitorFrameSubtypeStatistics>,
) : Parcelable

@Parcelize
data class MonitorFrameSubtypeStatistics(
    val id: String,
    val displayName: String,
    val packetCount: Long,
    val byteCount: Long,
) : Parcelable

@Parcelize
data class MonitorDeviceRealtime(
    val uploadBytesPerSecond: Long = 0L,
    val downloadBytesPerSecond: Long = 0L,
    val signal: MonitorSignalStatistics? = null,
) : Parcelable

@Parcelize
data class MonitorSignalStatistics(
    val latestDbm: Int,
    val averageDbm: Float,
    val minimumDbm: Int,
    val maximumDbm: Int,
    val sampleCount: Int,
    val lastSeenUnixMillis: Long,
) : Parcelable
