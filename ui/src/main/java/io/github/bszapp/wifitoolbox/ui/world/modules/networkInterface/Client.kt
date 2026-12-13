package io.github.bszapp.wifitoolbox.ui.world.modules.networkInterface

import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceEnterMonitorCommand
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceInterruptMode
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModeState
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceReadModeState
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceRestoreManaged

internal class NetworkInterfaceClient(
    private val controller: IWorldController,
    private val module: Long,
) {
    suspend fun state(): NetworkInterfaceModeState = decode(NetworkInterfaceReadModeState())
    suspend fun enterMonitor(command: String): NetworkInterfaceModeState =
        decode(NetworkInterfaceEnterMonitorCommand(command))
    suspend fun restoreManaged(): NetworkInterfaceModeState = decode(NetworkInterfaceRestoreManaged())
    suspend fun interrupt(operationId: Long): NetworkInterfaceModeState =
        decode(NetworkInterfaceInterruptMode(operationId))

    private suspend fun decode(request: android.os.Parcelable): NetworkInterfaceModeState =
        PagedDataTransport.decode(
            controller.transact(module, request),
            NetworkInterfaceModeState::class.java,
        )
}
