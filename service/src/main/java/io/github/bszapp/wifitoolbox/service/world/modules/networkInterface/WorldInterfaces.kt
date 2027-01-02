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
                val fallback = deviceLevelSwitch(name, target, item.up)
                when (item.up) {
                    true -> execute(fallback + "ip link set dev '$name' down || exit $?; $switch; result=$?; " +
                        "ip link set dev '$name' up || exit $?; exit \$result", timeoutSeconds = 90)
                    false -> execute(fallback + "exec $switch", timeoutSeconds = 90)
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
                deviceLevelSwitch(name, mode, null) + "exec iw dev '$name' set type $mode"
            }
            else -> error("未知的网卡操作")
        }
        execute(command, onLog)
    }

    /**
     * qcacld 驱动（如 WCN6750）拒绝接口级 iw dev set type，
     * 只能通过 con_mode 模块参数整卡切换。存在可写 con_mode 时走设备级流程并 exit 0，
     * 否则输出空串，调用方继续原来的 iw set type 命令。
     */
    private fun deviceLevelSwitch(name: String, target: String, up: Boolean?): String {
        if (name != "wlan0") return ""
        val linkState = if (up == false) "down" else "up"
        val detect = """con_mode=""
for candidate in /sys/module/qca_cld3_qca6750/parameters/con_mode /sys/module/wlan/parameters/con_mode /sys/module/*/parameters/con_mode; do
    if [ -w "${'$'}candidate" ]; then con_mode="${'$'}candidate"; break; fi
done
"""
        return if (target == "monitor") detect + """if [ -n "${'$'}con_mode" ]; then
    svc wifi disable
    i=0
    while [ ${'$'}i -lt 20 ]; do
        if cmd wifi status 2>/dev/null | grep -q "Wifi is disabled"; then break; fi
        sleep 0.5
        i=${'$'}((i + 1))
    done
    sleep 2
    printf '4\n' > "${'$'}con_mode" || exit 1
    i=0
    while [ ${'$'}i -lt 20 ]; do
        if iw dev "$name" info 2>/dev/null | grep -q "type monitor"; then break; fi
        sleep 0.5
        i=${'$'}((i + 1))
    done
    iw dev "$name" info 2>/dev/null | grep -q "type monitor" || { echo "wlan0 did not enter monitor mode" >&2; exit 1; }
    ip link set "$name" $linkState || exit 1
    exit 0
fi
""" else detect + """if [ -n "${'$'}con_mode" ]; then
    ${NetworkInterfaceModeCommands.MONITOR_EXIT_COMMAND}
    ip link set "$name" $linkState || exit 1
    exit 0
fi
"""
    }

    private fun execute(command: String, onLog: (String) -> Unit = {}, timeoutSeconds: Long = 15) {
        val exited = CompletableFuture<Int>()
        val id = terminals.createChrootTerminal(
            onOutputLines = { _, lines -> lines.forEach(onLog) },
            onExit = { _, code -> exited.complete(code) })
        try {
            terminals.writeInput(id, command)
            check(exited.get(timeoutSeconds, TimeUnit.SECONDS) == 0) { "网卡操作未完成（退出码非 0 或超时），终端$id" }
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
