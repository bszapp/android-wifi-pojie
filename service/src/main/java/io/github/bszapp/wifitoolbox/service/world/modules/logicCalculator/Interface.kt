package io.github.bszapp.wifitoolbox.service.world.modules.logicCalculator

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorInputA
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorInputB
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorModule
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorOutputC
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorOutputD
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorRecipe
import io.github.bszapp.wifitoolbox.service.LogicFlow
import io.github.bszapp.wifitoolbox.service.WorldPublishedFlow
import io.github.bszapp.wifitoolbox.service.supplyAll
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleRoutingState
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory

internal object LogicCalculatorServiceModule : WorldServiceModuleFactory {
    override val contract = LogicCalculatorModule

    override fun create(host: WorldModuleHost): WorldServiceModule = Instance(host)
}

private class Instance(private val host: WorldModuleHost) : WorldServiceModule {
    override val contract = LogicCalculatorModule
    private var c: WorldPublishedFlow? = null
    private var d: WorldPublishedFlow? = null
    private var valid = false
    private var cValue = false
    private var dValue = false

    override fun refresh() {
        val config = host.configuration as LogicCalculatorConfiguration
        val a = host.flows.inputs(LogicCalculatorInputA.id)
        val b = host.flows.inputs(LogicCalculatorInputB.id)
        valid = LogicCalculatorRecipe.matches(
            a.groupingBy { it.type }.eachCount(), mode = null, inputPort = LogicCalculatorInputA.id,
        ) && LogicCalculatorRecipe.matches(
            b.groupingBy { it.type }.eachCount(), mode = null, inputPort = LogicCalculatorInputB.id,
        )
        val row = if (valid) config.rows[2 * a.size + b.size] else null
        cValue = row?.c == true
        dValue = row?.d == true
        c = updateOutput(c, LogicCalculatorOutputC.id, cValue)
        d = updateOutput(d, LogicCalculatorOutputD.id, dValue)
    }

    private fun updateOutput(
        current: WorldPublishedFlow?,
        port: String,
        enabled: Boolean,
    ): WorldPublishedFlow? {
        if (!enabled) {
            current?.close()
            return null
        }
        return (current ?: host.flows.publish(port, FlowType.LOGIC, port)).also {
            it.supplyAll(LogicFlow)
        }
    }

    override fun routingState(): WorldModuleRoutingState {
        if (!valid) return WorldModuleRoutingState(status = ModuleStatus.IDLE)
        return WorldModuleRoutingState(
            status = ModuleStatus.WORKING,
            recipe = LogicCalculatorRecipe,
        )
    }

    override fun close() {
        c?.close()
        d?.close()
        c = null
        d = null
    }
}
