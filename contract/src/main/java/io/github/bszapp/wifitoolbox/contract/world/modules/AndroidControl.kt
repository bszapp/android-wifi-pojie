package io.github.bszapp.wifitoolbox.contract.world.modules

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection.*
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkKind
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind

// 斜杠不能出现在网卡名中。空串仍然指系统WiFi管理。
const val ANDROID_CONTROL_SOURCE = "android/control"

fun coreSourceKind(key: String) = when (key) {
    "" -> AndroidNetworkKind
    ANDROID_CONTROL_SOURCE -> AndroidControlModule.kind
    else -> NetworkInterfaceKind
}

fun coreSourceName(key: String) = if (coreSourceKind(key) == NetworkInterfaceKind) key else coreSourceKind(key).label

fun WorldModule.coreSourceKey() = when (kind) {
    AndroidNetworkKind -> ""
    AndroidControlModule.kind -> ANDROID_CONTROL_SOURCE
    else -> name
}

object AndroidControlModule : WorldModuleContract {
    override val kind = ModuleKind("androidControl", "Android网络控制", external = true)
    override val ports = listOf(WorldModulePort("control", OUTPUT))
    override val map = WorldModuleMap(kind.id, mapOf("control" to listOf(WorldModuleMapSocket(0, 0, WorldBeltEdge.SOUTH))))
    override val actions = emptySet<WorldAction>()
    override val recipes = listOf(WorldRecipe("androidControl.publish", kind, outputs = listOf(FlowType.ANDROID_CONTROL)))
}

sealed class AndroidNetworkDevice(id: String, label: String, val converter: Boolean) : WorldModuleContract {
    final override val kind = ModuleKind(id, label)
    final override val ports = listOf(WorldModulePort("control", INPUT),
        WorldModulePort("network", if (converter) OUTPUT else INPUT, pipe = true))
    final override val map = WorldModuleMap(id, mapOf(
        "control" to listOf(WorldModuleMapSocket(0, -1, WorldBeltEdge.NORTH, label = "控制")),
        "network" to listOf(WorldModuleMapSocket(0, 1, WorldBeltEdge.SOUTH, label = if (converter) "输出" else "接入")),
    ), width = 3, height = 3)
    final override val actions = emptySet<WorldAction>()
    final override val recipes = listOf(WorldRecipe("$id.run", kind, buildList {
        add(WorldFlowRequirement(FlowType.ANDROID_CONTROL, inputPort = "control"))
        if (!converter) add(WorldFlowRequirement(FlowType.NETWORK, inputPort = "network"))
    }, if (converter) listOf(FlowType.NETWORK) else emptyList(),
        outputPorts = if (converter) listOf("network") else emptyList()))
}

object NetworkAccessModule : AndroidNetworkDevice("networkAccess", "网络接入器", false) {
    override val defaultConfiguration = NetworkAccessConfig()
}
object NetworkConverterModule : AndroidNetworkDevice("networkConverter", "网络导出器", true) {
    override val defaultConfiguration = NetworkConverterConfig("192.168.60.0/24", "fd60::/64")
}
