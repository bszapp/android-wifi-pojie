package io.github.bszapp.wifitoolbox.service.world.modules.networkInterface

import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModule
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.CreateInterfaceAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.DeleteInterfaceAction
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.InterfaceModeAction
import io.github.bszapp.wifitoolbox.service.WorldRuntime
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule

internal object NetworkInterfaceServiceModule : WorldServiceModule {
    override val contract = NetworkInterfaceModule

    override fun instance(runtime: WorldRuntime): WorldServiceModule = Instance(runtime)
}

private class Instance(runtime: WorldRuntime) : WorldServiceModule {
    override val contract = NetworkInterfaceModule
    private val interfaces = WorldInterfaces(runtime.terminalManager())

    override fun actionLabel(action: WorldAction): String? = when (action) {
        CreateInterfaceAction -> "请求创建网卡接口"
        DeleteInterfaceAction -> "请求删除网卡接口"
        InterfaceModeAction -> "请求更改网卡模式"
        else -> null
    }

    override fun action(runtime: WorldRuntime, world: String, module: Long, action: WorldAction,
        argument: String, value: String): Boolean {
        if (action !in contract.actions) return false
        val name = runtime.router.interfaceName(world, module)
        try {
            interfaces.change(name, action, argument, value) { line ->
                runtime.record(module, 0L, line)
            }
        } finally {
            runtime.discover()
        }
        return true
    }

    override fun deleteExternal(runtime: WorldRuntime, name: String): Boolean {
        interfaces.change(name, DeleteInterfaceAction, "", "")
        return true
    }
}
