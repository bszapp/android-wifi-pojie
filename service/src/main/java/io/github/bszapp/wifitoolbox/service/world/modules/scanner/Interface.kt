package io.github.bszapp.wifitoolbox.service.world.modules.scanner

import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerScanAction
import io.github.bszapp.wifitoolbox.service.FlowCommandResult
import io.github.bszapp.wifitoolbox.service.WorldRuntime
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule

internal object ScannerServiceModule : WorldServiceModule {
    override val contract = ScannerModule

    override fun instance(runtime: WorldRuntime): WorldServiceModule = Instance(runtime)
}

private class Instance(runtime: WorldRuntime) : WorldServiceModule {
    override val contract = ScannerModule
    private val controllers = WorldScanControllers(runtime.router, runtime.flows)

    init {
        runtime.flows.attachScanProvider(controllers::flow)
    }

    override fun refresh() = controllers.refresh()

    override fun scanState(runtime: WorldRuntime, world: String, module: Long): WorldScan =
        controllers.state(world, module)

    override fun scan(runtime: WorldRuntime, world: String, module: Long): FlowCommandResult =
        controllers.scan(world, module)

    override fun actionLabel(action: WorldAction): String? =
        if (action == ScannerScanAction) "扫描" else null

    override fun logsAction(action: WorldAction): Boolean = action != ScannerScanAction

    override fun action(runtime: WorldRuntime, world: String, module: Long, action: WorldAction,
        argument: String, value: String): Boolean {
        if (action != ScannerScanAction) return false
        val result = scan(runtime, world, module)
        check(result.success) { result.message ?: "扫描失败" }
        return true
    }
}
