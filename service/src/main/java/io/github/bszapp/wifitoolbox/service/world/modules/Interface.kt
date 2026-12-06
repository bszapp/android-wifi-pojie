package io.github.bszapp.wifitoolbox.service.world.modules

import android.os.Parcelable
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.service.FlowCommandResult
import io.github.bszapp.wifitoolbox.service.WorldRuntime
import io.github.bszapp.wifitoolbox.service.world.modules.androidNetwork.AndroidNetworkServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.capture.CaptureServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.cardManager.CardManagerServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.connection.ConnectionServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.networkInterface.NetworkInterfaceServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.scanner.ScannerServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.securityAudit.SecurityAuditServiceModule

internal interface WorldServiceModule {
    val contract: WorldModuleContract

    fun instance(runtime: WorldRuntime): WorldServiceModule = this
    fun start() = Unit
    fun refresh() = Unit
    fun detachInvalid() = Unit
    fun setContainerAvailable(available: Boolean) = Unit
    fun activitySummary(): String? = null
    fun close() = Unit

    fun scanState(runtime: WorldRuntime, world: String, module: Long): WorldScan? = null
    fun scan(runtime: WorldRuntime, world: String, module: Long): FlowCommandResult? = null
    fun actionLabel(action: WorldAction): String? = null
    fun logsAction(action: WorldAction): Boolean = true
    fun action(runtime: WorldRuntime, world: String, module: Long, action: WorldAction,
        argument: String, value: String): Boolean = false
    fun removed(runtime: WorldRuntime, module: Long) = Unit
    fun deleteExternal(runtime: WorldRuntime, name: String): Boolean = false
    fun request(
        runtime: WorldRuntime,
        world: String,
        module: Long,
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? = null
}

internal val worldServiceModules: List<WorldServiceModule> = listOf(
    AndroidNetworkServiceModule,
    NetworkInterfaceServiceModule,
    CardManagerServiceModule,
    ScannerServiceModule,
    ConnectionServiceModule,
    SecurityAuditServiceModule,
    CaptureServiceModule,
)

internal fun worldServiceModule(kind: ModuleKind): WorldServiceModule =
    worldServiceModules.single { it.contract.kind == kind }
