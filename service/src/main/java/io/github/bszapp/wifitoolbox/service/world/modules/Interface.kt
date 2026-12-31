package io.github.bszapp.wifitoolbox.service.world.modules

import android.os.Parcelable
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.service.AndroidApi
import io.github.bszapp.wifitoolbox.service.FlowCommandResult
import io.github.bszapp.wifitoolbox.service.LogcatRecorder
import io.github.bszapp.wifitoolbox.service.ModuleTaskLogs
import io.github.bszapp.wifitoolbox.service.TerminalManager
import io.github.bszapp.wifitoolbox.service.WorldModuleFlows
import android.net.wifi.WifiConfiguration
import io.github.bszapp.wifitoolbox.service.world.modules.androidNetwork.AndroidNetworkServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.capture.CaptureServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.cardManager.CardManagerServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.connection.ConnectionServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.networkInterface.NetworkInterfaceServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.scanner.ScannerServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.securityAudit.SecurityAuditServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.logicGenerator.LogicGeneratorServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.logicCalculator.LogicCalculatorServiceModule

internal data class WorldModuleRoutingState(
    val available: Boolean = true,
    val outputName: String? = null,
    val error: String? = null,
    val status: ModuleStatus = ModuleStatus.IDLE,
    val recipe: WorldRecipe? = null,
    val interfaceInputs: List<String> = emptyList(),
)

/** 模块只能通过此宿主取得自身身份、标准流接口及平台能力。 */
internal interface WorldModuleHost {
    val moduleId: Long
    val moduleName: String
    val configuration: WorldConfiguration?
    val flows: WorldModuleFlows
    fun terminalManager(): TerminalManager
    fun androidService(): AndroidApi
    fun systemWifiLogs(): LogcatRecorder
    fun savedWifiConfigurations(): List<WifiConfiguration>
    fun taskLogs(): ModuleTaskLogs
    fun report(operation: String, error: Throwable)
    fun dispatch(work: () -> Unit)
    fun updateConfiguration(change: (WorldConfiguration) -> WorldConfiguration)
    fun notifyChanged()
    fun discoverHardware()
    fun record(task: Long, line: String)
}

internal interface WorldServiceModuleFactory {
    val contract: WorldModuleContract

    fun create(host: WorldModuleHost): WorldServiceModule
}

internal interface WorldServiceModule {
    val contract: WorldModuleContract

    fun start() = Unit
    fun refresh() = Unit
    fun detachInvalid() = Unit
    fun setContainerAvailable(available: Boolean) = Unit
    fun routingState(): WorldModuleRoutingState = WorldModuleRoutingState()
    fun claimedInterfaces(candidates: Set<String>): Set<String> = emptySet()
    fun activitySummary(): String? = null
    fun close() = Unit

    fun scanState(): WorldScan? = null
    fun scan(): FlowCommandResult? = null
    fun actionLabel(action: WorldAction): String? = null
    fun logsAction(action: WorldAction): Boolean = true
    fun action(action: WorldAction, argument: String, value: String): Boolean = false
    fun removed() = Unit
    fun deleteExternal(name: String): Boolean = false
    fun request(
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? = null
}

internal val worldServiceModuleFactories: List<WorldServiceModuleFactory> = listOf(
    AndroidNetworkServiceModule,
    AndroidControlService, AndroidAccessService, AndroidConverterService,
    NetworkInterfaceServiceModule,
    CardManagerServiceModule,
    HotspotServiceModule,
    ScannerServiceModule,
    ConnectionServiceModule,
    SecurityAuditServiceModule,
    CaptureServiceModule,
    *lineModuleFactories.toTypedArray(),
    LogicGeneratorServiceModule,
    LogicCalculatorServiceModule,
)

