package io.github.bszapp.wifitoolbox.service.world.modules.networkInterface

import io.github.bszapp.wifitoolbox.service.TerminalManager
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.*

import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal class WorldInterfaces(private val terminals: TerminalManager) {
    fun edit(edit: InterfaceEdit, state: NetworkInterfaceModeState) {
        if (edit.action == CreateInterfaceAction) {
            require(edit.target in state.radios && edit.target.matches(Regex("phy[0-9]+"))) { "物理网卡已变更" }
            require(validName(edit.argument)) { "接口名称需要1至15个字母、数字、下划线、点或连字符" }
            require(state.interfaces.none { it.name == edit.argument }) { "接口名称已存在" }
            execute("exec iw phy '${edit.target}' interface add '${edit.argument}' type ${mode(edit.value)}")
            return
        }
        val item = requireNotNull(state.interfaces.find {
            it.name == edit.target && it.index == edit.index && it.index > 0
        }) { "接口已变更，请刷新后重试" }
        require(validName(item.name)) { "无效的网卡接口名称" }
        val name = item.name
        when (edit.action) {
            InterfacePowerAction -> {
                require(edit.value == "up" || edit.value == "down")
                execute("exec ip link set dev '$name' ${edit.value}")
            }
            InterfaceModeAction -> {
                val target = mode(edit.value)
                if (item.mode == target) return
                val switch = "iw dev '$name' set type $target"
                when (item.up) {
                    true -> execute("ip link set dev '$name' down || exit $?; $switch; result=$?; " +
                        "ip link set dev '$name' up || exit $?; exit \$result")
                    false -> execute("exec $switch")
                    null -> error("无法读取网卡开关状态")
                }
            }
            DeleteInterfaceAction -> change(name, edit.action, "", "")
            else -> error("未知的网卡操作")
        }
    }

    private fun validName(name: String) = name.matches(interfaceName) && name != "." && name != ".."

    fun change(name: String, action: WorldAction, argument: String, value: String, onLog: (String) -> Unit = {}) {
        require(validName(name)) { "无效的网卡接口名称" }
        val command = when (action) {
            CreateInterfaceAction -> {
                require(validName(argument)) { "接口名称最多15位，仅允许字母、数字、下划线、点和连字符" }
                val mode = mode(value)
                "exec iw dev '$name' interface add '$argument' type $mode"
            }
            DeleteInterfaceAction -> "exec iw dev '$name' del"
            InterfacePowerAction -> {
                require(value == "up" || value == "down")
                "exec ip link set dev '$name' $value"
            }
            InterfaceModeAction -> {
                val mode = mode(value)
                "exec iw dev '$name' set type $mode"
            }
            else -> error("未知的网卡操作")
        }
        execute(command, onLog)
    }

    private fun execute(command: String, onLog: (String) -> Unit = {}) {
        val exited = CompletableFuture<Int>()
        val id = terminals.createChrootTerminal(
            onOutputLines = { _, lines -> lines.forEach(onLog) },
            onExit = { _, code -> exited.complete(code) })
        try {
            terminals.writeInput(id, command)
            check(exited.get(15, TimeUnit.SECONDS) == 0) { "驱动未接受操作，终端$id" }
        } finally {
            if (!exited.isDone) terminals.stopTerminalAndAwait(id, "网卡操作结束")
        }
    }

    private fun mode(text: String): String = when (text) {
        "managed", "monitor" -> text
        else -> error("网卡模式无效")
    }

    private companion object {
        val interfaceName = Regex("[A-Za-z0-9_.-]{1,15}")
    }
}
