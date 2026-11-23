package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationChannel
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationDetailPage
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationPage
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationRecord
import kotlinx.coroutines.flow.StateFlow
import kotlinx.parcelize.Parcelize
import io.github.bszapp.wifitoolbox.contract.task.ITaskController

enum class FlowType(val label: String) {
    INTERFACE("网卡接口"),
    MANAGED("managed控制流"),
    MONITOR("monitor控制流"),
    SCAN("扫描控制流"),
}

enum class ModuleKind(val label: String, val panel: Boolean = false, val external: Boolean = false) {
    ANDROID("Android网络管理", external = true),
    INTERFACE("网卡接口", external = true),
    CARD_MANAGER("网卡管理器"),
    SPLITTER("分流器"),
    SCANNER("扫描控制器"),
    CONNECTION("网络连接", panel = true),
    AUDIT("漏洞检测", panel = true),
    CAPTURE("监听模式", panel = true),
}

fun ModuleKind.inputCount(): Int = when (this) {
    ModuleKind.ANDROID, ModuleKind.INTERFACE -> 0
    ModuleKind.CONNECTION, ModuleKind.AUDIT, ModuleKind.SCANNER, ModuleKind.CAPTURE -> Int.MAX_VALUE
    else -> 1
}

fun ModuleKind.outputCount(): Int = when (this) {
    ModuleKind.ANDROID, ModuleKind.INTERFACE, ModuleKind.CARD_MANAGER, ModuleKind.SCANNER, ModuleKind.SPLITTER -> Int.MAX_VALUE
    ModuleKind.AUDIT, ModuleKind.CAPTURE, ModuleKind.CONNECTION -> 0
    else -> 1
}

@Parcelize
data class WorldModule(
    val id: Long, val kind: ModuleKind, val name: String,
    val x: Int, val y: Int, val radio: String? = null,
    val status: ModuleStatus = ModuleStatus.IDLE, val recipe: WorldRecipe? = null,
) : Parcelable

@Parcelize
data class WorldPort(val moduleId: Long, val index: Int) : Parcelable

@Parcelize
data class WorldWire(
    val id: Long,
    val from: WorldPort,
    val to: WorldPort,
    val type: FlowType?,
    val readOnly: Boolean = false,
) : Parcelable

@Parcelize
data class WorldSnapshot(
    val worldId: String,
    val revision: Long,
    val modules: List<WorldModule>,
    val wires: List<WorldWire>,
    val errors: Map<Long, String>,
    val lockedModules: List<Long>,
) : Parcelable

@Parcelize
data class WorldNetwork(
    val ssid: String,
    val bssid: String,
    val frequency: Int,
    val level: Int,
    val security: String,
    val wps: io.github.bszapp.wifitoolbox.contract.wifilist.WpsDeviceInfo? = null,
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
) : Parcelable

@Parcelize
data class WorldManagedInputState(
    val inputId: Long,
    val inputIndex: Int,
    val name: String,
    val available: Boolean,
    val connectedName: String? = null,
    val connectedId: Int? = null,
    val connectionState: String? = null,
    val controls: Set<WorldAction> = emptySet(),
    val wifiEnabled: Boolean? = null,
    val pairingState: String? = null,
    val failure: String? = null,
    val ipv4Address: String? = null,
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

@Parcelize
data class WorldScan(
    val results: List<WorldNetwork>,
    val scanning: Boolean,
    val connectedName: String?,
    val connectedId: Int?,
    val connectionState: String? = null,
    val controls: Set<WorldAction> = emptySet(),
    val wifiEnabled: Boolean? = null,
    val pairingState: String? = null,
    val failure: String? = null,
    val ipv4Address: String? = null,
    val link: WorldLinkInfo? = null,
    val wpsInputName: String? = null,
    val localMacSupported: Boolean = false,
    val managedInputs: List<WorldManagedInputState> = emptyList(),
    val auditManagedSources: List<String> = emptyList(),
) : Parcelable

@Parcelize
data class WorldSavedNetwork(val id: Int, val name: String, val enabled: Boolean, val autoJoin: Boolean?,
    val configuration: android.net.wifi.WifiConfiguration? = null) : Parcelable

@Parcelize
data class WorldCaptureState(
    val recording: Boolean,
    val clearProgress: io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCaptureClearProgress? = null,
    val bytes: Long,
    val sources: List<String>,
    val activeSources: List<String>,
    val errors: Map<String, String>,
    val accessPoints: List<io.github.bszapp.wifitoolbox.contract.wifilist.MonitorAccessPoint>,
    val disconnections: List<io.github.bszapp.wifitoolbox.contract.wifilist.MonitorDisconnectionRecord> = emptyList(),
    val channels: Map<String, List<io.github.bszapp.wifitoolbox.contract.wifilist.MonitorChannel>>,
    val frequencies: Map<String, Int>,
    val hopping: List<String>,
    val scanning: Boolean,
    val networks: List<WorldNetwork>,
    val communicationSession: Long,
    val latestCommunicationId: Long,
) : Parcelable

@Parcelize
data class WorldRecordUpdates(
    val range: io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationRange,
    val cursor: Long, val reset: Boolean, val ids: LongArray,
) : Parcelable

enum class WorldAction {
    SCAN, CONNECT, CONNECT_SAVED, DISCONNECT, WIFI_ON, WIFI_OFF, LOCK, UNLOCK, RECORD, STOP_RECORDING, FORGET, WPS_PBC, WPS_PIN, WPS_CANCEL,
    CREATE_INTERFACE, DELETE_INTERFACE, INTERFACE_MODE, MONITOR_FREQUENCY, MONITOR_SCAN, MONITOR_HOP, MONITOR_CHANNELS, CONNECT_REPLACE, CLEAR_CAPTURE, CLEAR_NON_HANDSHAKE, INTERRUPT_CLEAR,
    TEST_CONNECTION,
    WPS_CAPTURE_CONTINUOUS, WPS_AUTO_SAVE, WPS_INCOMPLETE_PROTOCOL, WPS_IGNORE_REPEATED,
}

interface IWorldController {
    val snapshot: StateFlow<WorldSnapshot?>
    suspend fun add(worldId: String, kind: ModuleKind, x: Int, y: Int)
    suspend fun move(worldId: String, id: Long, x: Int, y: Int)
    suspend fun remove(worldId: String, id: Long)
    suspend fun wire(worldId: String, from: WorldPort, to: WorldPort)
    suspend fun unwire(worldId: String, id: Long)
    suspend fun action(worldId: String, moduleId: Long, action: WorldAction, argument: String = "", value: String = "")
    suspend fun startConnection(worldId: String, moduleId: Long, input: WorldConnectionStart)
    suspend fun startWps(worldId: String, moduleId: Long, input: WorldWpsStart)
    suspend fun moduleTasks(worldId: String, moduleId: Long): WorldTaskList
    suspend fun moduleTask(worldId: String, moduleId: Long, taskId: Long): WorldTaskState
    suspend fun stopModuleTask(worldId: String, moduleId: Long, taskId: Long)
    suspend fun captureState(worldId: String, moduleId: Long): WorldCaptureState
    suspend fun exportCapture(worldId: String, moduleId: Long, destination: android.net.Uri)
    suspend fun exportCaptureSelection(worldId: String, moduleId: Long, bssid: String, device: String,
        handshake: String, disconnection: String, subtypes: List<String>, destination: android.net.Uri)
    suspend fun exportCaptureRecord(
        worldId: String, moduleId: Long, record: MonitorCommunicationRecord, destination: android.net.Uri,
    )
    suspend fun captureWindow(world: String, module: Long,
        query: io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationQuery, first: Int, last: Int):
        io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationWindow
    suspend fun captureDetail(
        worldId: String, moduleId: Long, session: Long, record: MonitorCommunicationRecord,
        cursor: Long, channel: MonitorCommunicationChannel,
    ): MonitorCommunicationDetailPage
    suspend fun prepareDetail(world: String, module: Long, session: Long, record: MonitorCommunicationRecord, progress: (Long, Long) -> Unit): String
    suspend fun refreshDetail(token: String): Boolean
    suspend fun readDetail(token: String, cursor: Long, channel: MonitorCommunicationChannel): MonitorCommunicationDetailPage
    suspend fun saveDetail(token: String, channel: MonitorCommunicationChannel, destination: android.net.Uri)
    fun releaseDetail(token: String)
    suspend fun savedNetworks(): List<WorldSavedNetwork>
    suspend fun saveNetwork(name: String, password: String, expectedId: Int)
    suspend fun changeSavedNetwork(id: Int, patch: io.github.bszapp.wifitoolbox.contract.wifilist.WifiConfigPatch)
    suspend fun forgetSavedNetwork(id: Int)
    suspend fun scanState(worldId: String, moduleId: Long): WorldScan
    fun auditTasks(worldId: String, moduleId: Long): ITaskController
}
