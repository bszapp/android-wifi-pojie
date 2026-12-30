package io.github.bszapp.wifitoolbox.service.world.modules.networkInterface

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModule
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.CreateInterfaceAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.DeleteInterfaceAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.InterfaceModeAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.InterfacePowerAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceEnterMonitorCommand
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceInterruptMode
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceReadModeState
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceRestoreManaged
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceOutputPort
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleStatus
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceRadioRecipe
import io.github.bszapp.wifitoolbox.service.InterfaceFlow
import io.github.bszapp.wifitoolbox.service.WorldPublishedFlow
import io.github.bszapp.wifitoolbox.service.supplyAll
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleRoutingState

internal object NetworkInterfaceServiceModule : WorldServiceModuleFactory {
    override val contract = NetworkInterfaceModule

    override fun create(host: WorldModuleHost): WorldServiceModule = Instance(host)
}

internal interface InterfaceSource : WorldServiceModule {
    fun hardwareChanged(index: Int?)
}

private class Instance(private val host: WorldModuleHost) : InterfaceSource {
    override val contract = NetworkInterfaceModule
    private val interfaces = WorldInterfaces(host.terminalManager())
    private val modeCommands = NetworkInterfaceModeCommands(host.terminalManager(), host::report)
    private val output = InterfaceFlow(host.moduleName)
    @Volatile private var publication: WorldPublishedFlow? = null
    private var activeIndex: Int? = null

    override fun hardwareChanged(index: Int?) {
        if (index == activeIndex) return
        activeIndex = index
        publication?.close()
        publication = index?.let {
            host.flows.publish(NetworkInterfaceOutputPort.id, FlowType.INTERFACE, host.moduleName)
        }
    }

    override fun refresh() { publication?.supplyAll(output) }

    override fun routingState(): WorldModuleRoutingState {
        val flow = publication ?: return WorldModuleRoutingState(available = false, status = ModuleStatus.IDLE)
        return WorldModuleRoutingState(
            outputName = host.moduleName,
            status = if (flow.demands.value.isEmpty()) ModuleStatus.BLOCKED else ModuleStatus.WORKING,
            recipe = NetworkInterfaceRadioRecipe,
        )
    }

    override fun actionLabel(action: WorldAction): String? = when (action) {
        CreateInterfaceAction -> "请求创建网卡接口"
        DeleteInterfaceAction -> "请求删除网卡接口"
        InterfaceModeAction -> "请求更改网卡模式"
        InterfacePowerAction -> "请求开关网卡接口"
        else -> null
    }

    override fun action(action: WorldAction, argument: String, value: String): Boolean {
        if (action !in contract.actions) return false
        try {
            interfaces.change(host.moduleName, action, argument, value) { line ->
                host.record(0L, line)
            }
        } finally {
            host.discoverHardware()
        }
        return true
    }

    override fun deleteExternal(name: String): Boolean {
        interfaces.change(name, DeleteInterfaceAction, "", "")
        return true
    }

    override fun request(
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? {
        require(attachment == null) { "网卡接口模块请求不接受附件" }
        return when (request) {
            is NetworkInterfaceReadModeState -> PagedDataTransport.encode(modeCommands.state())
            is NetworkInterfaceEnterMonitorCommand -> {
                modeCommands.enterMonitor(request.command)
                PagedDataTransport.encode(modeCommands.state())
            }
            is NetworkInterfaceRestoreManaged -> {
                modeCommands.restoreManaged()
                PagedDataTransport.encode(modeCommands.state())
            }
            is NetworkInterfaceInterruptMode -> {
                modeCommands.interrupt(request.operationId)
                PagedDataTransport.encode(modeCommands.state())
            }
            else -> null
        }
    }

    override fun close() {
        publication?.close()
        modeCommands.close()
    }
}
