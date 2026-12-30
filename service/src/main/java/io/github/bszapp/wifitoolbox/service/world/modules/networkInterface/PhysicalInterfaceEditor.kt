package io.github.bszapp.wifitoolbox.service.world.modules.networkInterface

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.*
import io.github.bszapp.wifitoolbox.service.TerminalManager
import io.github.bszapp.wifitoolbox.service.WirelessInterfaceNetlink

/** 由世界持有，空地图以及最后一个接口删除后仍然可以管理物理网卡。 */
internal class PhysicalInterfaceEditor(
    terminals: TerminalManager,
    report: (String, Throwable) -> Unit,
    private val discovered: (List<PhysicalInterface>) -> Unit,
) : AutoCloseable {
    private val changes = WorldInterfaces(terminals)
    private val commands = NetworkInterfaceModeCommands(terminals, report)
    private var closed = false

    @Synchronized
    fun discover(): NetworkInterfaceModeState {
        check(!closed) { "世界已关闭" }
        val links = WirelessInterfaceNetlink.interfaceStatus()
        val radios = WirelessInterfaceNetlink.physicalRadios() + links.mapNotNull { it.phy }
        discovered(links)
        return commands.state().copy(radios = radios.distinct().sorted(), interfaces = links)
    }

    @Synchronized
    fun request(request: Parcelable): NetworkInterfaceModeState {
        check(!closed) { "世界已关闭" }
        when (request) {
            is NetworkInterfaceReadModeState -> return discover()
            is NetworkInterfaceEnterMonitorCommand -> commands.enterMonitor(request.command)
            is NetworkInterfaceRestoreManaged -> commands.restoreManaged()
            is NetworkInterfaceInterruptMode -> commands.interrupt(request.operationId)
            is InterfaceEdit -> {
                check(commands.state().operation?.running != true) { "网卡模式命令正在执行" }
                val before = discover()
                val after = try {
                    changes.edit(request, before)
                    discover()
                } catch (e: Exception) {
                    runCatching { discover() }
                    throw e
                }
                val item = after.interfaces.find { it.name == request.target && it.index == request.index }
                val applied = when (request.action) {
                    CreateInterfaceAction -> after.interfaces.any {
                        it.name == request.argument && it.phy == request.target && it.mode == request.value
                    }
                    DeleteInterfaceAction -> item == null
                    InterfaceModeAction -> item != null && item.mode == request.value &&
                        item.up == before.interfaces.first { it.index == request.index }.up
                    InterfacePowerAction -> item?.up == (request.value == "up")
                    else -> false
                }
                check(applied) { "驱动回读与请求不一致，请查看接口当前状态" }
                return after
            }
            else -> error("未知的网卡编辑请求")
        }
        return discover()
    }

    @Synchronized
    override fun close() {
        closed = true
        commands.close()
    }
}
