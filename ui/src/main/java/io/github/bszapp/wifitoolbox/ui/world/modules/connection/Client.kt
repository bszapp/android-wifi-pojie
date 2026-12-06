package io.github.bszapp.wifitoolbox.ui.world.modules.connection

import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskList
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskState
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.*
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.ui.world.ModuleTaskSource

internal class ConnectionClient(
    private val controller: IWorldController,
    private val world: String,
    private val module: Long,
) : ModuleTaskSource {
    override suspend fun tasks(): WorldTaskList = PagedDataTransport.decode(
        controller.transact(world, module, ConnectionReadTasks()),
        WorldTaskList::class.java,
    )

    override suspend fun task(taskId: Long): WorldTaskState = PagedDataTransport.decode(
        controller.transact(world, module, ConnectionReadTask(taskId)),
        WorldTaskState::class.java,
    )

    override suspend fun stop(taskId: Long) {
        controller.transact(world, module, ConnectionStopTask(taskId)).close()
    }

    suspend fun scan(): WorldScan = PagedDataTransport.decode(
        controller.transact(world, module, ConnectionReadScan()),
        WorldScan::class.java,
    )

    suspend fun managedInputs() = PagedDataTransport.decode(
        controller.transact(world, module, ConnectionReadManagedInputs()),
        ConnectionManagedInputs::class.java,
    ).values

    suspend fun savedNetworks(): List<WorldSavedNetwork> = PagedDataTransport.decode(
        controller.transact(world, module, ConnectionReadSavedNetworks()),
        SavedWifiList::class.java,
    ).networks.map { item ->
        val autoJoin = runCatching {
            item.javaClass.getField("allowAutojoin").getBoolean(item)
        }.getOrNull()
        WorldSavedNetwork(
            item.networkId,
            item.SSID.orEmpty().removeSurrounding("\""),
            item.status != android.net.wifi.WifiConfiguration.Status.DISABLED,
            autoJoin,
            item,
        )
    }

    suspend fun saveNetwork(name: String, password: String, expectedId: Int) {
        controller.transact(
            world,
            module,
            ConnectionSaveNetwork(name, password, expectedId),
        ).close()
    }

    suspend fun changeSavedNetwork(id: Int, patch: io.github.bszapp.wifitoolbox.contract.wifilist.WifiConfigPatch) {
        controller.transact(world, module, ConnectionChangeSavedNetwork(id, patch)).close()
    }

    suspend fun forgetSavedNetwork(id: Int) {
        controller.transact(world, module, ConnectionForgetSavedNetwork(id)).close()
    }

    suspend fun isSystemWifiEnabled(): Boolean = PagedDataTransport.decode(
        controller.transact(world, module, ConnectionReadSystemWifi()),
        ConnectionSetSystemWifi::class.java,
    ).enabled

    suspend fun setSystemWifiEnabled(enabled: Boolean) {
        controller.transact(world, module, ConnectionSetSystemWifi(enabled)).close()
    }

    suspend fun requestScan(): String? = PagedDataTransport.decode(
        controller.transact(world, module, ConnectionRequestScan()),
        ConnectionScanResult::class.java,
    ).error

    suspend fun start(request: WorldConnectionStart) {
        controller.transact(world, module, request).close()
    }

    suspend fun startWps(request: WorldWpsStart) {
        controller.transact(world, module, request).close()
    }
}
