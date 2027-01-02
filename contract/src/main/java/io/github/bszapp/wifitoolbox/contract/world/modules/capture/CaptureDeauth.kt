package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.flow.MonitorChannel
import kotlinx.parcelize.Parcelize

enum class CaptureDeauthMode { DEAUTH, INJECTION_TEST }

@Parcelize
data class CaptureDeauthRequest(
    val mode: CaptureDeauthMode,
    val monitorInputId: String,
    val frequencyMhz: Int,
    val ssid: String = "",
    val bssid: String? = null,
    val clientMac: String? = null,
    val count: Int = 3,
    val reasonCode: Int = 7,
) : Parcelable

@Parcelize
data class CaptureDeauthState(
    val mode: CaptureDeauthMode? = null,
    val running: Boolean = false,
    val targetSsid: String = "",
    val bssid: String? = null,
    val clientMac: String? = null,
    val frequencyMhz: Int = 0,
    val interfaceName: String = "",
    val count: Int = 0,
    val reasonCode: Int = 0,
    val exitCode: Int? = null,
    val message: String = "",
    val output: List<String> = emptyList(),
    val injectionConfirmed: Boolean = false,
    val startedAt: Long = 0L,
    val updatedAt: Long = 0L,
) : Parcelable

@Parcelize
data class CaptureMonitorInputState(
    val inputId: String,
    val index: Int,
    val interfaceName: String,
    val available: Boolean,
    val frequencyMhz: Int? = null,
    val channels: List<MonitorChannel> = emptyList(),
) : Parcelable

@Parcelize
data class CaptureMonitorInputs(
    val values: List<CaptureMonitorInputState>,
) : Parcelable
