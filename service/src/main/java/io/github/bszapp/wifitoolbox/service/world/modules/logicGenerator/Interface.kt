package io.github.bszapp.wifitoolbox.service.world.modules.logicGenerator

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorInputPort
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorModule
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorOutputPort
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicMatch
import io.github.bszapp.wifitoolbox.service.LogicFlow
import io.github.bszapp.wifitoolbox.service.WorldPublishedFlow
import io.github.bszapp.wifitoolbox.service.supplyAll
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleRoutingState
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory

internal object LogicGeneratorServiceModule : WorldServiceModuleFactory {
    override val contract = LogicGeneratorModule

    override fun create(host: WorldModuleHost): WorldServiceModule = Instance(host)
}

private class Instance(private val host: WorldModuleHost) : WorldServiceModule {
    override val contract = LogicGeneratorModule
    private var publication: WorldPublishedFlow? = null
    private var result = false

    override fun refresh() {
        val config = host.configuration as LogicGeneratorConfiguration
        val types = host.flows.inputs(LogicGeneratorInputPort.id).mapTo(mutableSetOf()) { it.type }
        result = when (config.match) {
            LogicMatch.ANY -> types.any { it in config.types }
            LogicMatch.ALL -> types.containsAll(config.types)
            LogicMatch.EXACT -> types == config.types
        }
        if (result) {
            val output = publication ?: host.flows.publish(
                LogicGeneratorOutputPort.id,
                FlowType.LOGIC,
                host.moduleName,
            ).also { publication = it }
            output.supplyAll(LogicFlow)
        } else {
            publication?.close()
            publication = null
        }
    }

    override fun routingState() = WorldModuleRoutingState(
        status = if (result && publication?.demands?.value?.isEmpty() == true) {
            ModuleStatus.BLOCKED
        } else {
            ModuleStatus.WORKING
        },
    )

    override fun close() {
        publication?.close()
        publication = null
    }
}
