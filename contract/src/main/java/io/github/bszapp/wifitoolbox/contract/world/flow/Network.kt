package io.github.bszapp.wifitoolbox.contract.world.flow

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.wifilist.WpsDeviceInfo
import kotlinx.parcelize.Parcelize

@Parcelize
data class WorldNetwork(
    val ssid: String,
    val bssid: String,
    val frequency: Int,
    val level: Int,
    val security: String,
    val wps: WpsDeviceInfo? = null,
    val channelWidth: Int? = null,
    val center0: Int? = null,
    val center1: Int? = null,
) : Parcelable

@Parcelize
data class WorldLinkInfo(
    val ssid: String, val bssid: String?, val localMac: String?, val state: String?,
    val frequency: Int?, val ipv4: String?, val savedId: Int? = null, val supplicantId: Int? = null,
    val signal: Int? = null, val security: String? = null, val androidSecurity: Int? = null,
    val standard: Int? = null, val speed: Int? = null, val txSpeed: Int? = null, val rxSpeed: Int? = null,
    val hidden: Boolean? = null, val mldAddress: String? = null, val mloId: Int? = null,
    val ipv6: String? = null,
) : Parcelable

@Parcelize
data class WorldManagedInputState(
    val inputId: String,
    val inputIndex: Int,
    val name: String,
    val available: Boolean,
    val link: WorldLinkInfo? = null,
    val supportsWps: Boolean = false,
    val localMacSupported: Boolean = false,
) : Parcelable

@Suppress("DEPRECATION")
fun android.net.wifi.WifiInfo.toWorldLinkInfo(): WorldLinkInfo {
    val sdk = android.os.Build.VERSION.SDK_INT
    val ip = ipAddress
    return WorldLinkInfo(
        ssid = ssid.orEmpty().removeSurrounding("\""), bssid = bssid?.takeIf { it.isNotBlank() },
        localMac = macAddress?.takeUnless { it.isBlank() || it == "02:00:00:00:00:00" }, state = supplicantState.name,
        frequency = frequency.takeIf { it > 0 }, ipv4 = ip.takeUnless { it == 0 }?.let { address ->
            (0..3).joinToString(".") { ((address ushr (it * 8)) and 255).toString() }
        },
        savedId = networkId.takeIf { it >= 0 }, signal = rssi.takeIf { it > -127 },
        androidSecurity = if (sdk >= 31) currentSecurityType else null,
        standard = if (sdk >= 30) wifiStandard else null, speed = linkSpeed.takeIf { it >= 0 },
        txSpeed = if (sdk >= 29) txLinkSpeedMbps.takeIf { it >= 0 } else null,
        rxSpeed = if (sdk >= 29) rxLinkSpeedMbps.takeIf { it >= 0 } else null,
        hidden = hiddenSSID, mldAddress = if (sdk >= 33) apMldMacAddress?.toString() else null,
        mloId = if (sdk >= 33) apMloLinkId.takeIf { it >= 0 } else null,
    )
}
