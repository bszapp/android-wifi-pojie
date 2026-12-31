package io.github.bszapp.wifitoolbox.contract.world.modules.connection

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionConfig
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsCapturedNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import kotlinx.parcelize.Parcelize

const val ConnectionTaskSlot = "connection"
const val WpsTaskSlot = "wps"

@Parcelize
data class ConnectionSteps(
    val secured: Boolean,
    val stage: io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage,
) : Parcelable

@Parcelize
data class WorldConnectionStart(
    val action: WorldAction,
    val ssid: String = "",
    val bssid: String = "",
    val credential: String = "",
    val localMac: String = "",
    val deviceName: String = "",
    val config: ManagedConnectionConfig? = null,
    val managedInputId: String = "",
) : Parcelable

@Parcelize
data class WorldWpsStart(
    val action: WorldAction,
    val ssid: String = "",
    val pin: String = "",
    val localMac: String = "",
    val autoSaveToDevice: Boolean = true,
    val continuousCapture: Boolean = false,
    val useIncompleteProtocol: Boolean = true,
    val ignoreRepeatedDevices: Boolean = true,
    val managedInputId: String = "",
) : Parcelable

@Parcelize
data class WorldWpsState(
    val inputName: String = "",
    val ssid: String = "",
    val pin: String = "",
    val targetMac: String = "",
    val localMac: String = "",
    val continuousCapture: Boolean = false,
    val autoSaveToDevice: Boolean = true,
    val useIncompleteProtocol: Boolean = true,
    val ignoreRepeatedDevices: Boolean = true,
    val networkCount: Int = 0,
    val handshake: WpsHandshakeProgress? = null,
    val networks: List<WpsCapturedNetwork> = emptyList(),
) : Parcelable

@Parcelize
data class WorldSavedNetwork(
    val id: Int,
    val name: String,
    val enabled: Boolean,
    val autoJoin: Boolean?,
    val configuration: android.net.wifi.WifiConfiguration? = null,
) : Parcelable

