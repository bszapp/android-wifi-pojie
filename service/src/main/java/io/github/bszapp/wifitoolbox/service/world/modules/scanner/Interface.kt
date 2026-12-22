package io.github.bszapp.wifitoolbox.service.world.modules.scanner

import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerInputPort
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerOutputPort
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerScanAction
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.service.FlowCommandResult
import io.github.bszapp.wifitoolbox.service.WorldPublishedFlow
import io.github.bszapp.wifitoolbox.service.supplyAll
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.inputState

internal object ScannerServiceModule : WorldServiceModuleFactory {
    override val contract = ScannerModule

    override fun create(host: WorldModuleHost): WorldServiceModule = Instance(host)
}

private class Instance(private val host: WorldModuleHost) : WorldServiceModule {
    override val contract = ScannerModule
    private val controllers = WorldScanControllers(host.flows)
    private val flow = controllers.flow()
    private var publication: WorldPublishedFlow? = null

    override fun routingState() = contract.inputState(host.flows.inputs(ScannerInputPort.id)).let { state ->
        if (state.recipe != null && publication?.demands?.value?.isNotEmpty() != true) {
            state.copy(status = ModuleStatus.BLOCKED)
        } else {
            state
        }
    }

    override fun refresh() {
        val inputs = host.flows.inputs(ScannerInputPort.id)
        if (contract.inputState(inputs).recipe == null) {
            publication?.close()
            publication = null
            controllers.refresh(emptyList())
            return
        }
        controllers.refresh(inputs)
        val output = publication ?: host.flows.publish(ScannerOutputPort.id, FlowType.SCAN, host.moduleName)
            .also { publication = it }
        output.supplyAll(flow)
    }

    override fun scanState(): WorldScan = controllers.state()

    override fun scan(): FlowCommandResult = controllers.scan()

    override fun actionLabel(action: WorldAction): String? =
        if (action == ScannerScanAction) "扫描" else null

    override fun logsAction(action: WorldAction): Boolean = action != ScannerScanAction

    override fun action(action: WorldAction, argument: String, value: String): Boolean {
        if (action != ScannerScanAction) return false
        val result = scan()
        check(result.success) { result.message ?: "扫描失败" }
        return true
    }

    override fun close() {
        publication?.close()
        controllers.close()
    }
}
