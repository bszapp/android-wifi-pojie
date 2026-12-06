package io.github.bszapp.wifitoolbox.contract.world.flow

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

enum class ManagedConnectionStage {
    ROUTER_COMMUNICATION,
    WPA_HANDSHAKE_1_OF_4,
    WPA_HANDSHAKE_2_OF_4,
    WPA_HANDSHAKE_3_OF_4,
    WPA_HANDSHAKE_4_OF_4,
    IP_NEGOTIATION,
}

@Parcelize
data class ManagedHandshakeAttemptsCondition(
    val maxHandshakeAttempts: Int,
) : Parcelable

@Parcelize
data class ManagedHandshakeTimeoutCondition(
    val handshakeStepTimeoutMillis: Long,
) : Parcelable

@Parcelize
data class ManagedConnectionFailureConditions(
    val passwordError: Boolean,
    val handshakeAttemptsExceeded: ManagedHandshakeAttemptsCondition?,
    val handshakeTimeout: ManagedHandshakeTimeoutCondition?,
) : Parcelable

@Parcelize
data class ManagedConnectionConfig(
    val timeoutMillis: Long,
    val failureFlags: ManagedConnectionFailureConditions,
) : Parcelable

/** 当前实际观察到的WPS阶段；packet可为M1至M8、M2D、WSC_Done或WSC_NACK。 */
@Parcelize
data class WpsHandshakeProgress(
    val stage: WpsHandshakeStage,
    val packet: String? = null,
    val direction: WpsPacketDirection? = null,
) : Parcelable

enum class WpsPacketDirection { SENDING, RECEIVED }

enum class WpsHandshakeStage {
    PREPARING, SCANNING, AUTHENTICATING, ASSOCIATING, ASSOCIATED,
    EAPOL_START, IDENTITY_REQUEST, IDENTITY_RESPONSE, HANDSHAKE,
    PROTOCOL_COMPLETED, SAVING_NETWORK, RESTORING_SYSTEM,
}

/** 一次握手捕获到的WPS关键数据，全部为大写hex字符串。 */
@Parcelize
data class WpsHandshake(
    val pke: String,
    val pkr: String,
    val eNonce: String,
    val authKey: String,
    val eHash1: String,
    val eHash2: String,
    val essid: String = "",
) : Parcelable {
    val complete: Boolean
        get() = pke.isNotEmpty() && pkr.isNotEmpty() && eNonce.isNotEmpty() &&
            authKey.isNotEmpty() && eHash1.isNotEmpty() && eHash2.isNotEmpty()
}

@Parcelize
data class WpsCapturedNetwork(
    val ssid: String,
    val mac: String,
    val password: String,
) : Parcelable
