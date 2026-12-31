package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.CardStatus
import io.github.bszapp.wifitoolbox.contract.world.ReadCardStatus
import io.github.bszapp.wifitoolbox.service.WirelessInterfaceNetlink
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
    private val router = NetworkRouter()
    private val outlet = NetworkOutlet(host, "lan", router)
    private val edge = NetworkEdge(host, router)
    private val managedBackend = CardManagedBackend(host.moduleId, controller, edge::stationIpv6)
    private val monitorBackend = CardMonitorBackend(host.moduleId, controller)
    private val managedFlow: ManagedFlow = host.flows.managedBackend(host.moduleId, managedBackend)
    private val monitorFlow: MonitorFlow = host.flows.monitorBackend(host.moduleId, monitorBackend)
    private var managedPublication: WorldPublishedFlow? = null
    private var monitorPublication: WorldPublishedFlow? = null

    override fun start() = controller.start(host::dispatch)
    override fun refresh() {
        val state = routingState()
        val network = if (state.recipe == CardManagerManagedRecipe) controller.state(host.moduleId)?.network else null
        outlet.update(if (network != null) host.configuration as NetworkSegment else null)
        edge.station(state.outputName, network, outlet.active)
        router.forwardingError = edge.failure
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
    override fun request(request: Parcelable, attachment: ParcelFileDescriptor?): ParcelFileDescriptor? {
        if (request !is ReadCardStatus) return null
        val input = host.flows.inputs(CardManagerInputPort.id).singleOrNull { it.type == FlowType.INTERFACE }
        val name = input?.let { host.flows.interfaceFlow(CardManagerInputPort.id, it.id).interfaceName }.orEmpty()
        val radio = if (name.isEmpty()) null else WirelessInterfaceNetlink.radioStatus(name)
        val state = if (controller.routingState().outputName == name && managedBackend.accepts(host.moduleId))
            controller.state(host.moduleId) else null
        val network = state?.network
        val mac = radio?.mac ?: runCatching { java.io.File("/sys/class/net/$name/address").readText().trim() }.getOrNull()
        val observers = controller.monitorObservers()
        return PagedDataTransport.encode(CardStatus(name, mac ?: state?.link?.localMac, radio?.frequency ?: state?.link?.frequency,
            radio?.mode == 6 || observers != null, observers, state?.link?.let { link ->
                link.copy(ipv6 = network?.ip?.let(edge::stationIpv6) ?: link.ipv6)
            }, network?.gateway, network?.ip?.let { router.dnsServers().ifEmpty { network.dns } }.orEmpty()))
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
