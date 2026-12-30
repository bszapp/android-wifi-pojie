package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerInputPort
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerManagedRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerMonitorRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerOutputPort
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.service.NetworkEdge
import io.github.bszapp.wifitoolbox.service.NetworkOutlet
import io.github.bszapp.wifitoolbox.service.NetworkRouter
import io.github.bszapp.wifitoolbox.contract.world.NetworkSegment
import io.github.bszapp.wifitoolbox.service.ManagedFlow
import io.github.bszapp.wifitoolbox.service.MonitorFlow
import io.github.bszapp.wifitoolbox.service.WorldPublishedFlow
import io.github.bszapp.wifitoolbox.service.supplyAll
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleRoutingState
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory
import io.github.bszapp.wifitoolbox.service.world.modules.inputState

internal object CardManagerServiceModule : WorldServiceModuleFactory {
    override val contract = CardManagerModule

    override fun create(host: WorldModuleHost): WorldServiceModule = CardManagerRuntime(host)
}

private class CardManagerRuntime(
    private val host: WorldModuleHost,
) : WorldServiceModule {
    override val contract = CardManagerModule
    private val controller = CardManagerController(
        module = host.moduleId,
        flows = host.flows,
        terminals = host.terminalManager(),
        deviceName = { host.androidService().getDeviceName() },
    )
    private val managedBackend = CardManagedBackend(host.moduleId, controller)
    private val monitorBackend = CardMonitorBackend(host.moduleId, controller)
    private val managedFlow: ManagedFlow = host.flows.managedBackend(host.moduleId, managedBackend)
    private val monitorFlow: MonitorFlow = host.flows.monitorBackend(host.moduleId, monitorBackend)
    private var managedPublication: WorldPublishedFlow? = null
    private var monitorPublication: WorldPublishedFlow? = null

    private val router = NetworkRouter()
    private val outlet = NetworkOutlet(host, "lan", router)
    private val edge = NetworkEdge(host, router)
    private val lan = NetworkSegment("192.168.100.0/24", "fd00:100::/64")

    override fun start() = controller.start(host::dispatch)
    override fun refresh() {
        val state = routingState()
        val network = if (state.recipe == CardManagerManagedRecipe) controller.state(host.moduleId)?.network else null
        outlet.update(if (network != null) lan else null)
        edge.station(state.outputName, network?.takeIf { outlet.active })
        when (state.recipe) {
            CardManagerManagedRecipe -> {
                host.flows.refreshManagedState(managedFlow)
                monitorPublication?.close()
                monitorPublication = null
                val publication = managedPublication ?: host.flows.publish(
                    CardManagerOutputPort.id,
                    FlowType.MANAGED,
                    state.outputName ?: host.moduleName,
                ).also { managedPublication = it }
                publication.supplyAll(managedFlow)
            }
            CardManagerMonitorRecipe -> {
                managedPublication?.close()
                managedPublication = null
                val publication = monitorPublication ?: host.flows.publish(
                    CardManagerOutputPort.id,
                    FlowType.MONITOR,
                    state.outputName ?: host.moduleName,
                ).also { monitorPublication = it }
                publication.supplyAll(monitorFlow)
            }
            else -> {
                managedPublication?.close()
                monitorPublication?.close()
                managedPublication = null
                monitorPublication = null
            }
        }
    }
    override fun detachInvalid() = controller.detachInvalid()
    override fun setContainerAvailable(available: Boolean) = controller.setContainerAvailable(available)
    override fun routingState(): WorldModuleRoutingState {
        val inputs = host.flows.inputs(CardManagerInputPort.id)
        val input = inputs.singleOrNull { it.type == FlowType.INTERFACE }
            ?: return contract.inputState(inputs)
        val state = controller.routingState()
        if (state.error != null) return state.copy(status = ModuleStatus.ERROR)
        if (!state.available) return state
        // 输入口交付可能先于控制器切换设备，旧设备的能力不能借给新输入。
        val name = runCatching { host.flows.interfaceFlow(CardManagerInputPort.id, input.id).interfaceName }.getOrNull()
        if (name == null || name != state.outputName) return WorldModuleRoutingState(available = false)
        val mode = when {
            controller.acceptsManaged(host.moduleId) -> CardManagerManagedRecipe.interfaceMode
            controller.acceptsMonitor(host.moduleId) -> CardManagerMonitorRecipe.interfaceMode
            else -> null
        }
        val matched = contract.inputState(inputs, mode).copy(outputName = name)
        val publication = when (matched.recipe) {
            CardManagerManagedRecipe -> managedPublication
            CardManagerMonitorRecipe -> monitorPublication
            else -> null
        }
        edge.failure?.let { error ->
            if (matched.recipe == CardManagerManagedRecipe) return matched.copy(status = ModuleStatus.ERROR, error = error)
        }
        return if (matched.recipe != null && !outlet.active && publication?.demands?.value?.isNotEmpty() != true) {
            matched.copy(status = ModuleStatus.BLOCKED)
        } else {
            matched
        }
    }

    override fun close() {
        managedPublication?.close()
        monitorPublication?.close()
        edge.close()
        outlet.close()
        router.close()
        controller.close()
    }
}
