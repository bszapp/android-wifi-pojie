package io.github.bszapp.wifitoolbox.service.world.modules

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.*

private class LineFactory(override val contract: WorldModuleContract) : WorldServiceModuleFactory {
    override fun create(host: WorldModuleHost) = object : WorldServiceModule {
        override val contract = this@LineFactory.contract
    }
}

/** §8.3 透过性由控制阀自身的普通输入决定。 */
internal class ControlValve(private val host: WorldModuleHost) : WorldServiceModule {
    override val contract = ControlValveModule
    val open: Boolean get() = host.flows.inputs("logic").singleOrNull()?.type == FlowType.LOGIC
}

internal val lineModuleFactories: List<WorldServiceModuleFactory> = listOf(
    LineFactory(WarehouseSource), LineFactory(WarehouseSegment), LineFactory(WarehouseOutlet),
    LineFactory(JunctionModule),
    LineFactory(PipeJunctionModule),
    LineFactory(PipeBridgeModule),
    LineFactory(LogisticsBridgeModule),
    LineFactory(FilterModule),
    LineFactory(OneWayValveModule),
    object : WorldServiceModuleFactory {
        override val contract = ControlValveModule
        override fun create(host: WorldModuleHost) = ControlValve(host)
    },
)
