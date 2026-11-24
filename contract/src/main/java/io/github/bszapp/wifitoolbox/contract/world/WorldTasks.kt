package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.task.ConnectWifiTaskConfig
import io.github.bszapp.wifitoolbox.contract.task.WpsCapturedNetwork
import io.github.bszapp.wifitoolbox.contract.task.WpsHandshakeProgress
import kotlinx.parcelize.Parcelize

@Parcelize
data class WorldConnectionStart(
    val action: WorldAction,
    val ssid: String = "",
    val networkId: Int = -1,
    val bssid: String = "",
    val credential: String = "",
    val localMac: String = "",
    val deviceName: String = "",
    val config: ConnectWifiTaskConfig? = null,
    val replaceExisting: Boolean = false,
    val managedInputId: Long = -1L,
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
    val managedInputId: Long = -1L,
) : Parcelable

/** WPS-PBC 运行配置与结果，供旧版 WpsPbcTaskSheet 直接复用。 */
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

enum class WorldTaskSlot { CONNECTION, WPS, RECORD, CLEAR }
enum class WorldTaskPhase(val label: String) {
    RUNNING("运行中"), SUCCEEDED("已完成"), FAILED("失败"), STOPPED("已停止")
}

@Parcelize
data class WorldTaskEvent(val time: Long, val text: String) : Parcelable

@Parcelize
data class WorldTaskState(
    val id: Long, val slot: WorldTaskSlot, val action: WorldAction, val title: String, val target: String,
    val phase: WorldTaskPhase, val stage: String, val events: List<WorldTaskEvent>,
    val wps: WorldWpsState? = null,
) : Parcelable

@Parcelize
data class WorldTaskList(val tasks: List<WorldTaskState>) : Parcelable
