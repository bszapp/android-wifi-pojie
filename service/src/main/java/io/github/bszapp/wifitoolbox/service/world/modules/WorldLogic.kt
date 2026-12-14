package io.github.bszapp.wifitoolbox.service.world.modules

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.LogicMatch
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.LogicCalculatorModule
import io.github.bszapp.wifitoolbox.contract.world.modules.LogicGeneratorModule
import io.github.bszapp.wifitoolbox.service.LogicFlow
import io.github.bszapp.wifitoolbox.service.WorldPublishedFlow
import io.github.bszapp.wifitoolbox.service.supplyAll

private class LogicOutput(private val host: WorldModuleHost, private val port: String) {
    private var publication: WorldPublishedFlow? = null

    fun set(enabled: Boolean) {
        if (enabled) {
            val flow = publication ?: host.flows.publish(port, FlowType.LOGIC, port).also { publication = it }
            flow.supplyAll(LogicFlow)
        } else {
            publication?.close()
            publication = null
        }
    }
}

internal object LogicGeneratorFactory : WorldServiceModuleFactory {
    override val contract = LogicGeneratorModule

    override fun create(host: WorldModuleHost): WorldServiceModule = object : WorldServiceModule {
        override val contract = LogicGeneratorModule
        private val output = LogicOutput(host, "out")

        override fun refresh() {
            val config = host.configuration as WorldConfiguration.Generator
            val types = host.flows.inputs("in").mapTo(mutableSetOf()) { it.type }
            output.set(when (config.match) {
                LogicMatch.ANY -> types.any { it in config.types }
                LogicMatch.ALL -> types.containsAll(config.types)
                LogicMatch.EXACT -> types == config.types
            })
        }

        override fun close() = output.set(false)
    }
}

internal object LogicCalculatorFactory : WorldServiceModuleFactory {
    override val contract = LogicCalculatorModule

    override fun create(host: WorldModuleHost): WorldServiceModule = object : WorldServiceModule {
        override val contract = LogicCalculatorModule
        private val c = LogicOutput(host, "c")
        private val d = LogicOutput(host, "d")

        private fun bit(port: String): Int? {
            val sources = host.flows.inputs(port)
            return when {
                sources.isEmpty() -> 0
                sources.singleOrNull()?.type == FlowType.LOGIC -> 1
                else -> null
            }
        }

        override fun refresh() {
            val config = host.configuration as WorldConfiguration.Calculator
            val a = bit("a")
            val b = bit("b")
            val row = if (a == null || b == null) null else config.rows[2 * a + b]
            c.set(row?.c == true)
            d.set(row?.d == true)
        }

        override fun close() {
            c.set(false)
            d.set(false)
        }
    }
}
