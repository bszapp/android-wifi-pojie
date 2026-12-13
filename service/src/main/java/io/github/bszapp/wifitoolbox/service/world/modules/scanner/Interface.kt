package io.github.bszapp.wifitoolbox.service.world.modules.scanner

import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerOutputPort
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerScanAction
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.service.FlowCommandResult
import io.github.bszapp.wifitoolbox.service.WorldPublishedFlow
import io.github.bszapp.wifitoolbox.service.supplyAll
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost

internal object ScannerServiceModule : WorldServiceModuleFactory {
    override val contract = ScannerModule

    override fun create(host: WorldModuleHost): WorldServiceModule = Instance(host)
}

private class Instance(private val host: WorldModuleHost) : WorldServiceModule {
    override val contract = ScannerModule
    private val controllers = WorldScanControllers(host.flows)
    private val flow = controllers.flow()
    private val publication: WorldPublishedFlow = host.flows.publish(
        ScannerOutputPort.id,
        FlowType.SCAN,
        host.moduleName,
    )

    override fun refresh() {
        controllers.refresh()
        publication.supplyAll(flow)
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

    override fun close() = publication.close()
}
