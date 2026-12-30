package io.github.bszapp.wifitoolbox.service.world.modules.securityAudit

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditInputPort
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditModule
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditScanAction
import io.github.bszapp.wifitoolbox.service.FlowCommandResult
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory
import io.github.bszapp.wifitoolbox.service.world.modules.inputState
import kotlinx.coroutines.runBlocking

internal object SecurityAuditServiceModule : WorldServiceModuleFactory {
    override val contract = SecurityAuditModule

    override fun create(host: WorldModuleHost): WorldServiceModule = SecurityAuditRuntime(host)
}

internal interface SecurityAuditService : WorldServiceModule {
    fun auditTasks(): WorldAuditTasks
    fun prepare()
}

private class SecurityAuditRuntime(
    private val host: WorldModuleHost,
) : SecurityAuditService {
    override val contract = SecurityAuditModule
    private val module = host.moduleId
    private val auditTasks = WorldAuditTasks(
        flows = host.flows,
        terminals = host.terminalManager(),
        androidApi = host::androidService,
        scanResults = { scanState().results },
        logs = host.taskLogs(),
        reportError = host::report,
        module = module,
        configuration = { host.configuration },
        onChanged = host::notifyChanged,
    )
    private val requestRouter = SecurityAuditRequestRouter(
        auditTasks = auditTasks,
        prepare = ::prepare,
        scanState = ::scanState,
        scan = ::scan,
        managedInputStates = ::managedInputStates,
        savedWifiConfigurations = host::savedWifiConfigurations,
    )

    override fun auditTasks(): WorldAuditTasks = auditTasks

    override fun prepare() = auditTasks.prepare()

    override fun refresh() = auditTasks.configure(host.configuration)

    override fun activitySummary(): String? = auditTasks.activitySummary()

    override fun routingState() = contract.inputState(host.flows.inputs(SecurityAuditInputPort.id))

    override fun setContainerAvailable(available: Boolean) {
        if (!available) auditTasks.stopAll()
    }

    override fun detachInvalid() = auditTasks.detachInvalid()
    override fun close() = auditTasks.close()

    override fun scanState(): WorldScan {
        val states = scanInputIds().map {
            host.flows.scanFlow(SecurityAuditInputPort.id, it).state.value
        }
        return WorldScan(
            results = states.flatMap { it.results }
                .groupBy { it.bssid to it.frequency }
                .values
                .map { rows -> rows.maxBy { it.level } },
            scanning = states.any { it.scanning },
        )
    }

    override fun scan(): FlowCommandResult {
        val inputs = scanInputIds()
        if (inputs.isEmpty()) return FlowCommandResult(false, "模块的SCAN输入为空")
        val failures = inputs.mapIndexedNotNull { index, inputSourceId ->
            val result = runBlocking {
                host.flows.scanFlow(SecurityAuditInputPort.id, inputSourceId).scan()
            }
            result.message?.takeUnless { result.success }?.let { "扫描输入${index + 1}:$it" }
                ?: if (result.success) null else "扫描输入${index + 1}:扫描失败"
        }
        return if (failures.isEmpty()) FlowCommandResult(true, null)
        else FlowCommandResult(false, failures.joinToString("\n"))
    }

    private fun scanInputIds(): List<String> = host.flows.inputs(SecurityAuditInputPort.id)
        .filter { it.type == FlowType.SCAN }
        .map { it.id }

    private fun managedInputStates(): List<WorldManagedInputState> = host.flows.inputs(SecurityAuditInputPort.id)
        .filter { it.type == FlowType.MANAGED }
        .mapIndexed { index, input ->
            val flow = host.flows.managedFlow(SecurityAuditInputPort.id, input.id)
            val state = flow.state.value
            WorldManagedInputState(
                inputId = input.id,
                inputIndex = index,
                name = flow.upstreamName,
                available = state.available,
                link = state.link,
                supportsWps = state.supportsWps,
                localMacSupported = state.supportsLocalMac,
            )
        }

    override fun actionLabel(action: WorldAction): String? =
        if (action == SecurityAuditScanAction) "扫描" else null

    override fun logsAction(action: WorldAction): Boolean = action != SecurityAuditScanAction

    override fun action(action: WorldAction, argument: String, value: String): Boolean {
        if (action != SecurityAuditScanAction) return false
        val result = scan()
        check(result.success) { result.message ?: "扫描失败" }
        return true
    }

    override fun removed() = auditTasks.remove()

    override fun request(
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? = requestRouter.handle(request, attachment)
}
