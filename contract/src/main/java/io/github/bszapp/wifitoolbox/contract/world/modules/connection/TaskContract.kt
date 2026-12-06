package io.github.bszapp.wifitoolbox.contract.world.modules.connection

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.TaskRequestPayload
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdatePayload
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionConfig
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsCapturedNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeStage
import kotlinx.parcelize.Parcelize

@Parcelize
data class ConnectWifiTaskProgress(val stage: ManagedConnectionStage) : TaskProgress()

@Parcelize
data class WpsPbcTaskProgress(
    val continuousCapture: Boolean,
    val autoSaveToDevice: Boolean,
    val useIncompleteProtocol: Boolean,
    val ignoreRepeatedDevices: Boolean,
    val networkCount: Int,
    val handshake: WpsHandshakeProgress? = null,
) : TaskProgress()

@Parcelize
data class WpsPinTaskProgress(
    val targetMac: String?,
    val networkCount: Int,
    val handshake: WpsHandshakeProgress = WpsHandshakeProgress(WpsHandshakeStage.PREPARING),
) : TaskProgress()

enum class ConnectWifiTaskType { USE_SAVED_NETWORK, CONNECT_TO_NETWORK }

@Parcelize
sealed class ConnectWifiTarget : Parcelable {
    data class SavedNetwork(val networkId: Int) : ConnectWifiTarget()
    data class TemporaryNetwork(val ssid: String, val password: String) : ConnectWifiTarget()
    data class NetworkCard(
        val ssid: String,
        val passwords: List<String>,
        val mac: String? = null,
        val name: String? = null,
    ) : ConnectWifiTarget()
}

@Parcelize
data class ConnectWifiTaskInput(
    val type: ConnectWifiTaskType,
    val target: ConnectWifiTarget,
) : Parcelable

@Parcelize
data class ConnectWifiTaskRequest(
    val input: ConnectWifiTaskInput,
    val config: ManagedConnectionConfig,
) : Parcelable

@Parcelize
data class WpsPbcTaskInput(
    val continuousCapture: Boolean = false,
    val autoSaveToDevice: Boolean = true,
    val useIncompleteProtocol: Boolean = true,
    val ignoreRepeatedDevices: Boolean = true,
    val targetMac: String? = null,
    val interfaceName: String = "wlan0",
    val localMac: String? = null,
) : Parcelable

@Parcelize
data class WpsPinTaskInput(
    val ssid: String,
    val pin: String,
    val localMac: String? = null,
    val interfaceName: String = "wlan0",
) : Parcelable

@Parcelize
data class ConnectWifiTaskPayload(val request: ConnectWifiTaskRequest) : TaskRequestPayload()

@Parcelize
data class WpsPbcTaskPayload(val input: WpsPbcTaskInput) : TaskRequestPayload()

@Parcelize
data class WpsPinTaskPayload(val input: WpsPinTaskInput) : TaskRequestPayload()

@Parcelize
data class WpsPbcContinuousCaptureUpdate(val enabled: Boolean) : TaskUpdatePayload()

@Parcelize
data class WpsPbcAutoSaveToDeviceUpdate(val enabled: Boolean) : TaskUpdatePayload()

@Parcelize
data class WpsPbcUseIncompleteProtocolUpdate(val enabled: Boolean) : TaskUpdatePayload()

@Parcelize
data class WpsPbcIgnoreRepeatedDevicesUpdate(val enabled: Boolean) : TaskUpdatePayload()

fun TaskStartRequest.Companion.connectWifi(
    input: ConnectWifiTaskInput,
    config: ManagedConnectionConfig,
) = TaskStartRequest(ConnectWifiTaskPayload(ConnectWifiTaskRequest(input, config)))

fun TaskStartRequest.Companion.wpsPbc(input: WpsPbcTaskInput = WpsPbcTaskInput()) =
    TaskStartRequest(WpsPbcTaskPayload(input))

fun TaskStartRequest.Companion.wpsPin(
    ssid: String,
    pin: String,
    localMac: String? = null,
    interfaceName: String = "wlan0",
) = TaskStartRequest(WpsPinTaskPayload(WpsPinTaskInput(ssid, pin, localMac, interfaceName)))

@Parcelize
data class WpsCapturedNetworkPage(
    val fromIndex: Int,
    val totalCount: Int,
    val networks: List<WpsCapturedNetwork>,
) : Parcelable
