package io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit

import android.content.Context
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.settings.ISettingsManager
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import kotlinx.coroutines.CoroutineScope

internal class SecurityAuditClient(
    private val controller: IWorldController,
    private val world: String,
    private val module: Long,
) {
    fun tasks(
        context: Context,
        settings: ISettingsManager,
        scope: CoroutineScope,
        reportError: (Throwable) -> Unit,
    ) = SecurityAuditTaskController(
        context,
        settings,
        scope,
        world,
        module,
        controller,
        reportError,
    )

    suspend fun scan(): WorldScan = PagedDataTransport.decode(
        controller.transact(world, module, SecurityAuditReadScan()),
        WorldScan::class.java,
    )

    suspend fun managedInputs() = PagedDataTransport.decode(
        controller.transact(world, module, SecurityAuditReadManagedInputs()),
        SecurityAuditManagedInputs::class.java,
    ).values

    suspend fun savedNetworks() = PagedDataTransport.decode(
        controller.transact(world, module, SecurityAuditReadSavedNetworks()),
        SavedWifiList::class.java,
    ).networks

    suspend fun requestScan(): String? = PagedDataTransport.decode(
        controller.transact(world, module, SecurityAuditRequestScan()),
        SecurityAuditScanResult::class.java,
    ).error
}
