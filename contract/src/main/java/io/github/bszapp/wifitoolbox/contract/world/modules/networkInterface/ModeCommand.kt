package io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import kotlinx.parcelize.Parcelize

// 普通模块的编号从1开始，物理网卡编辑不依赖已放置的模块。
const val INTERFACE_EDITOR_ID = 0L

@Parcelize
data class PhysicalInterface(
    val name: String,
    val index: Int,
    val phy: String?,
    val mode: String,
    val up: Boolean?,
) : Parcelable

@Parcelize
data class InterfaceEdit(
    val action: WorldAction,
    val target: String,
    val index: Int = 0,
    val argument: String = "",
    val value: String = "",
) : Parcelable

enum class NetworkInterfaceModeTarget(val label: String) {
    MANAGED("普通模式"),
    MONITOR("监听模式"),
}

@Parcelize
data class NetworkInterfaceModeOperation(
    val target: NetworkInterfaceModeTarget,
    val running: Boolean,
    val operationId: Long,
    val exitCode: Int? = null,
) : Parcelable

@Parcelize
data class NetworkInterfaceModeState(
    val operation: NetworkInterfaceModeOperation? = null,
    val radios: List<String> = emptyList(),
    val interfaces: List<PhysicalInterface> = emptyList(),
) : Parcelable

@Parcelize
class NetworkInterfaceReadModeState : Parcelable

@Parcelize
data class NetworkInterfaceEnterMonitorCommand(val command: String) : Parcelable

@Parcelize
class NetworkInterfaceRestoreManaged : Parcelable

@Parcelize
data class NetworkInterfaceInterruptMode(val operationId: Long) : Parcelable
