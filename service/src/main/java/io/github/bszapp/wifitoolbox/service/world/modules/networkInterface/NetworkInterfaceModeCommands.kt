package io.github.bszapp.wifitoolbox.service.world.modules.networkInterface

import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModeOperation
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModeState
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModeTarget
import io.github.bszapp.wifitoolbox.service.TerminalManager

internal class NetworkInterfaceModeCommands(
    private val terminals: TerminalManager,
    private val reportError: (String, Throwable) -> Unit,
) : AutoCloseable {
    private data class Operation(val id: Long, val target: NetworkInterfaceModeTarget, val terminal: Long)

    private var nextOperationId = 0L
    private var operation: Operation? = null
    private var state = NetworkInterfaceModeState()

    @Synchronized
    fun state(): NetworkInterfaceModeState = state

    fun enterMonitor(command: String) {
        require(command.isNotBlank()) { "进入监听模式命令不能为空" }
        start(NetworkInterfaceModeTarget.MONITOR, command)
    }

    fun restoreManaged() = start(NetworkInterfaceModeTarget.MANAGED, MONITOR_EXIT_COMMAND)

    @Synchronized
    private fun start(target: NetworkInterfaceModeTarget, command: String) {
        val id: Long
        var createdTerminal: Long? = null
        synchronized(this) {
            check(operation == null) { "网卡模式命令正在执行" }
            id = ++nextOperationId
        }
        try {
            val terminal = terminals.createChrootTerminal(
                onExit = { exited, code -> finish(id, exited, target, code) },
            )
            createdTerminal = terminal
            synchronized(this) {
                operation = Operation(id, target, terminal)
                state = NetworkInterfaceModeState(NetworkInterfaceModeOperation(target, true, id))
            }
            terminals.writeInput(terminal, command.trimEnd() + "\nexit")
        } catch (error: Throwable) {
            createdTerminal?.let { terminals.stopTerminal(it, "网卡模式命令启动失败") }
            synchronized(this) {
                operation = null
                state = NetworkInterfaceModeState(NetworkInterfaceModeOperation(target, false, id))
            }
            reportError("执行网卡模式命令", error)
            throw error
        }
    }

    private fun finish(id: Long, terminal: Long, target: NetworkInterfaceModeTarget, code: Int) {
        synchronized(this) {
            val current = operation
            if (current?.id != id || current.terminal != terminal) return
            operation = null
            state = NetworkInterfaceModeState(NetworkInterfaceModeOperation(target, false, id, code))
        }
        if (code != 0) {
            reportError("执行网卡模式命令", IllegalStateException("网卡模式命令退出码为$code"))
        }
    }

    fun interrupt(operationId: Long) {
        val terminal = synchronized(this) {
            operation?.takeIf { it.id == operationId }?.terminal
        } ?: return
        terminals.stopTerminal(terminal, "用户停止网卡模式命令")
    }

    override fun close() {
        val terminal = synchronized(this) { operation?.terminal }
        if (terminal != null) terminals.stopTerminalAndAwait(terminal, "服务结束网卡模式命令")
    }

    companion object {
        internal const val MONITOR_EXIT_COMMAND = """con_mode=""
for candidate in /sys/module/qca_cld3_qca6750/parameters/con_mode /sys/module/wlan/parameters/con_mode /sys/module/*/parameters/con_mode; do
    if [ -w "${'$'}candidate" ]; then con_mode="${'$'}candidate"; break; fi
done
if [ -n "${'$'}con_mode" ] && { [ "${'$'}(cat "${'$'}con_mode" 2>/dev/null)" = "4" ] || [ ! -e /sys/class/net/wlan0 ]; }; then
    stop wpa_supplicant
    stop vendor.wifi_hal_legacy
    stop wificond
    monitor_phy=${'$'}(basename "${'$'}(readlink /sys/class/net/wlan0/phy80211)" 2>/dev/null)
    if [ -z "${'$'}monitor_phy" ] || [ ! -d "/sys/class/ieee80211/${'$'}monitor_phy" ]; then
        set -- /sys/class/ieee80211/*
        if [ "${'$'}#" -eq 1 ] && [ -d "${'$'}1" ]; then monitor_phy=${'$'}(basename "${'$'}1"); fi
    fi
    for interface in wlan0 wlan1 p2p0; do
        if ip link show "${'$'}interface" >/dev/null 2>&1; then
            ip link set "${'$'}interface" down || echo "Warning: failed to bring ${'$'}interface down; continuing Wi-Fi recovery" >&2
        fi
    done
    reset_result=0
    printf '0\n' > "${'$'}con_mode" || reset_result=${'$'}?
    i=0
    while [ ! -e /sys/class/net/wlan0 ] && [ ${'$'}i -lt 40 ]; do
        sleep 0.25
        i=${'$'}((i + 1))
    done
    if [ ! -e /sys/class/net/wlan0 ] && [ -n "${'$'}monitor_phy" ] && [ -d "/sys/class/ieee80211/${'$'}monitor_phy" ]; then
        echo "Driver reset result=${'$'}reset_result; rebuilding wlan0 on ${'$'}monitor_phy"
        iw phy "${'$'}monitor_phy" interface add wlan0 type managed || echo "Warning: failed to rebuild wlan0; continuing Wi-Fi recovery" >&2
    fi
    if [ ! -e /sys/class/net/wlan0 ]; then
        echo "Driver reset did not recreate wlan0" >&2
    fi
else
    ip link set wlan0 down || echo "Warning: failed to bring wlan0 down; continuing Wi-Fi recovery" >&2
fi
iw dev wlan0 set type managed || echo "Warning: failed to set wlan0 managed; continuing Wi-Fi recovery" >&2
ip link set wlan0 up || echo "Warning: failed to bring wlan0 up; continuing Wi-Fi recovery" >&2
setprop ctl.restart wificond
setprop ctl.restart vendor.wifi_hal_legacy
start wificond
start vendor.wifi_hal_legacy
svc wifi enable
setprop vendor.hardware.wlan.runtcpdump start
start getgameserver 2>/dev/null || true"""
    }
}
