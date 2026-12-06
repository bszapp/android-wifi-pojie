package io.github.bszapp.wifitoolbox.service.world.modules.networkInterface

import io.github.bszapp.wifitoolbox.service.TerminalManager

import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal class WorldInterfaces(private val terminals: TerminalManager) {
    fun change(name: String, action: WorldAction, argument: String, value: String, onLog: (String) -> Unit = {}) {
        require(name.matches(interfaceName)) { "无效的网卡接口名称" }
        val command = when (action) {
            io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.CreateInterfaceAction -> {
                require(argument.matches(interfaceName)) { "接口名称最多15位，仅允许字母、数字、下划线、点和连字符" }
                val mode = mode(value)
                "exec iw dev '$name' interface add '$argument' type $mode"
            }
            io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.DeleteInterfaceAction -> "exec iw dev '$name' del"
            io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.InterfaceModeAction -> {
                val mode = mode(value)
                "exec iw dev '$name' set type $mode"
            }
            else -> error("未知的网卡操作")
        }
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
