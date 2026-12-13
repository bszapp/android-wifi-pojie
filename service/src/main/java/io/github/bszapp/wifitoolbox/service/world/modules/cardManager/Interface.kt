package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerManagedRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerMonitorRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerOutputPort
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.service.ManagedFlow
import io.github.bszapp.wifitoolbox.service.MonitorFlow
import io.github.bszapp.wifitoolbox.service.WorldPublishedFlow
import io.github.bszapp.wifitoolbox.service.supplyAll
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleRoutingState
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory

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

    override fun start() = controller.start(host::dispatch)
    override fun refresh() {
        when {
            controller.acceptsManaged(host.moduleId) -> {
                monitorPublication?.close()
                monitorPublication = null
                val publication = managedPublication ?: host.flows.publish(
                    CardManagerOutputPort.id,
                    FlowType.MANAGED,
                    controller.routingState().outputName ?: host.moduleName,
                ).also { managedPublication = it }
                publication.supplyAll(managedFlow)
            }
            controller.acceptsMonitor(host.moduleId) -> {
                managedPublication?.close()
                managedPublication = null
                val publication = monitorPublication ?: host.flows.publish(
                    CardManagerOutputPort.id,
                    FlowType.MONITOR,
                    controller.routingState().outputName ?: host.moduleName,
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
        val state = controller.routingState()
        return state.copy(
            status = when {
                state.error != null -> ModuleStatus.ERROR
                controller.acceptsManaged(host.moduleId) || controller.acceptsMonitor(host.moduleId) -> ModuleStatus.WORKING
                else -> ModuleStatus.IDLE
            },
            recipe = when {
                controller.acceptsManaged(host.moduleId) -> CardManagerManagedRecipe
                controller.acceptsMonitor(host.moduleId) -> CardManagerMonitorRecipe
                else -> null
            },
        )
    }

    override fun close() {
        managedPublication?.close()
        monitorPublication?.close()
        controller.close()
    }
}
