package io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

enum class NetworkInterfaceModeTarget(val label: String) {
    MANAGED("普通模式"),
    MONITOR("监听模式"),
}

@Parcelize
data class NetworkInterfaceModeOperation(
    val target: NetworkInterfaceModeTarget,
    val running: Boolean,
    val operationId: Long,
) : Parcelable

@Parcelize
data class NetworkInterfaceModeState(
    val operation: NetworkInterfaceModeOperation? = null,
) : Parcelable

@Parcelize
class NetworkInterfaceReadModeState : Parcelable

@Parcelize
data class NetworkInterfaceEnterMonitorCommand(val command: String) : Parcelable

@Parcelize
class NetworkInterfaceRestoreManaged : Parcelable

@Parcelize
data class NetworkInterfaceInterruptMode(val operationId: Long) : Parcelable
