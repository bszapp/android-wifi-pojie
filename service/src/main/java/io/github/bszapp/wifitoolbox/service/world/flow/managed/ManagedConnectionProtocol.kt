package io.github.bszapp.wifitoolbox.service.world.flow.managed

import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsCapturedNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshake
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldLinkInfo
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import io.github.bszapp.wifitoolbox.service.wifilog.WifiLogEvent

internal data class ManagedState(
    val available: Boolean,
    val scanning: Boolean,
    val scanResults: List<WorldNetwork>,
    val link: WorldLinkInfo?,
    val supportsWps: Boolean,
    val supportsLocalMac: Boolean,
)

internal enum class ManagedConnectionOutcome { SUCCESS, FAILED, TIMEOUT, REJECTED, ERROR }

internal enum class ManagedConnectionMode { NEW, SAVED }

internal data class ManagedConnectRequest(
    val mode: ManagedConnectionMode,
    val ssid: String,
    val credential: String = "",
    val savedNetworkId: Int = -1,
    val replaceExisting: Boolean = false,
    val localMac: String? = null,
    val deviceName: String? = null,
    val timeoutMillis: Long,
    val handshakeTimeoutMillis: Long? = null,
    val maxHandshakeAttempts: Int? = null,
    val passwordError: Boolean = true,
    val handshakeOnly: Boolean = false,
    val retainConnection: Boolean = true,
    val retainConfiguration: Boolean = true,
)

internal enum class ManagedWpsMode { PIN, PBC }

internal data class ManagedWpsRequest(
    val mode: ManagedWpsMode,
    val targetMac: String? = null,
    val pin: String? = null,
    val localMac: String? = null,
    val completeProtocol: Boolean = true,
    val excludeMacs: List<String> = emptyList(),
    val timeoutMillis: Long = 0,
)

internal sealed interface ManagedRequest {
    data object Scan : ManagedRequest
    data object ReadState : ManagedRequest
    data class Connect(val value: ManagedConnectRequest) : ManagedRequest
    data class Disconnect(val connectionId: Int? = null) : ManagedRequest
    data class Wps(val value: ManagedWpsRequest) : ManagedRequest
}

internal sealed interface ManagedResult {
    data class State(val value: ManagedState) : ManagedResult
    data class Connection(
        val outcome: ManagedConnectionOutcome,
        val ssid: String,
        val connectionId: Int = -1,
        val configurationPrepared: Boolean = false,
        val rejectionDescription: String? = null,
        val failureType: ManagedConnectionFailureType? = null,
        val failureReason: String? = null,
    ) : ManagedResult
    data class Wps(
        val network: WpsCapturedNetwork?,
        val success: Boolean,
        val firstHalfValid: Boolean,
        val maxMMessage: Int,
        val failure: ManagedWpsFailure?,
        val handshake: WpsHandshake?,
        val status: String,
        val timedOut: Boolean,
    ) : ManagedResult
    data object Accepted : ManagedResult
}

internal data class ManagedWpsFailure(
    val code: String,
    val detail: String,
    val maxMMessage: Int,
)

internal interface ManagedEventSink {
    fun ensureRunning()
    fun userLog(text: String, time: Long = System.currentTimeMillis())
    fun connectionState(value: ManagedConnectionState) = Unit
    fun wpsProgress(value: WpsHandshakeProgress) = Unit
}

internal interface ManagedConnectionFeedbackSink {
    fun userLog(text: String, time: Long = System.currentTimeMillis())
    fun state(value: ManagedConnectionState)
}

internal enum class ManagedConnectionStateType {
    ASSOCIATION_STARTED,
    ROUTER_ASSOCIATED,
    HANDSHAKE,
    SUCCEEDED,
    PASSWORD_ERROR,
    HANDSHAKE_FAILED,
    ASSOCIATION_REJECTED,
    DISCONNECTED,
}

internal enum class ManagedConnectionFailureType {
    TOTAL_TIMEOUT,
    HANDSHAKE_TIMEOUT,
    HANDSHAKE_ATTEMPTS_EXCEEDED,
    PASSWORD_ERROR,
    ASSOCIATION_REJECTED,
    DHCP_TIMEOUT,
    CANCELLED,
    INTERFACE_DISABLED,
    BACKEND_FAILURE,
}

internal data class ManagedConnectionState(
    val type: ManagedConnectionStateType,
    val stage: ManagedConnectionStage? = null,
    val wpaHandshakeStep: Int? = null,
    val bssid: String? = null,
    val reason: String? = null,
    val receivedAtElapsed: Long,
)

internal fun WifiLogEvent.toManagedConnectionState(receivedAtElapsed: Long): ManagedConnectionState = when (this) {
    is WifiLogEvent.AssociationStarted -> ManagedConnectionState(
        ManagedConnectionStateType.ASSOCIATION_STARTED,
        stage = ManagedConnectionStage.ROUTER_COMMUNICATION,
        receivedAtElapsed = receivedAtElapsed,
    )
    is WifiLogEvent.RouterAssociated -> ManagedConnectionState(
        ManagedConnectionStateType.ROUTER_ASSOCIATED,
        stage = ManagedConnectionStage.ROUTER_COMMUNICATION,
        bssid = bssid,
        receivedAtElapsed = receivedAtElapsed,
    )
    is WifiLogEvent.Handshake1Of4 -> handshake(1, ManagedConnectionStage.WPA_HANDSHAKE_1_OF_4, receivedAtElapsed)
    is WifiLogEvent.Handshake2Of4 -> handshake(2, ManagedConnectionStage.WPA_HANDSHAKE_2_OF_4, receivedAtElapsed)
    is WifiLogEvent.Handshake3Of4 -> handshake(3, ManagedConnectionStage.WPA_HANDSHAKE_3_OF_4, receivedAtElapsed)
    is WifiLogEvent.Handshake4Of4 -> handshake(4, ManagedConnectionStage.WPA_HANDSHAKE_4_OF_4, receivedAtElapsed)
    is WifiLogEvent.KeyNegotiationCompleted -> ManagedConnectionState(
        ManagedConnectionStateType.SUCCEEDED,
        stage = ManagedConnectionStage.WPA_HANDSHAKE_4_OF_4,
        wpaHandshakeStep = 4,
        bssid = bssid,
        receivedAtElapsed = receivedAtElapsed,
    )
    is WifiLogEvent.PasswordError -> ManagedConnectionState(
        ManagedConnectionStateType.PASSWORD_ERROR,
        reason = reason,
        receivedAtElapsed = receivedAtElapsed,
    )
    is WifiLogEvent.HandshakeFailed -> ManagedConnectionState(
        ManagedConnectionStateType.HANDSHAKE_FAILED,
        receivedAtElapsed = receivedAtElapsed,
    )
    is WifiLogEvent.AssociationRejected -> ManagedConnectionState(
        ManagedConnectionStateType.ASSOCIATION_REJECTED,
        reason = reason,
        receivedAtElapsed = receivedAtElapsed,
    )
    is WifiLogEvent.Disconnected -> ManagedConnectionState(
        ManagedConnectionStateType.DISCONNECTED,
        bssid = bssid,
        reason = reason,
        receivedAtElapsed = receivedAtElapsed,
    )
}

private fun handshake(step: Int, stage: ManagedConnectionStage, receivedAtElapsed: Long) =
    ManagedConnectionState(
        ManagedConnectionStateType.HANDSHAKE,
        stage = stage,
        wpaHandshakeStep = step,
        receivedAtElapsed = receivedAtElapsed,
    )
