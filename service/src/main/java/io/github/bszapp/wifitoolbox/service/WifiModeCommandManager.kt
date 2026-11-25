package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.wifilist.WifiMode
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiModeState
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiModeSwitch

/** 网卡模式页的命令执行器。只运行请求命令并以终端退出结果结束操作。 */
internal class WifiModeCommandManager(
    private val terminals: TerminalManager,
    private val publish: (WifiModeState) -> Unit,
    private val reportError: (String, Throwable) -> Unit,
) : AutoCloseable {
    private data class Operation(val id: Long, val target: WifiMode, val terminal: Long)

    private var nextOperationId = 0L
    private var operation: Operation? = null
    private var state = WifiModeState(mode = WifiMode.NORMAL)

    @Synchronized
    fun getState(): WifiModeState = state

    fun enterMonitor(command: String) {
        require(command.isNotBlank()) { "进入监听模式命令不能为空" }
        start(WifiMode.MONITOR, command)
    }

    fun setMode(mode: WifiMode) {
        require(mode == WifiMode.NORMAL) { "监听模式通过命令编辑入口进入" }
        start(mode, MONITOR_EXIT_COMMAND)
    }

    private fun start(target: WifiMode, command: String) {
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
                state = state.copy(modeSwitch = WifiModeSwitch(target, true, id))
                publish(state)
            }
            terminals.writeInput(terminal, command.trimEnd() + "\nexit")
        } catch (error: Throwable) {
            createdTerminal?.let { terminals.stopTerminal(it, "网卡模式命令启动失败") }
            val snapshot = synchronized(this) {
                operation = null
                state = state.copy(modeSwitch = WifiModeSwitch(target, false, id))
                state
            }
            publish(snapshot)
            reportError("执行网卡模式命令", error)
        }
    }

    private fun finish(id: Long, terminal: Long, target: WifiMode, code: Int) {
        val snapshot = synchronized(this) {
            val current = operation
            if (current?.id != id || current.terminal != terminal) return
            operation = null
            state = state.copy(
                mode = if (code == 0) target else state.mode,
                modeSwitch = WifiModeSwitch(target, false, id),
            )
            state
        }
        publish(snapshot)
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

    private companion object {
        const val MONITOR_EXIT_COMMAND = """if [ -w /sys/module/wlan/parameters/con_mode ] && { [ "$(cat /sys/module/wlan/parameters/con_mode)" = "4" ] || [ ! -e /sys/class/net/wlan0 ]; }; then
    stop wpa_supplicant
    stop vendor.wifi_hal_legacy
    stop wificond
    monitor_phy=$(basename "$(readlink /sys/class/net/wlan0/phy80211)")
    if [ ! -d "/sys/class/ieee80211/${'$'}monitor_phy" ]; then
        set -- /sys/class/ieee80211/*
        if [ "${'$'}#" -eq 1 ] && [ -d "${'$'}1" ]; then monitor_phy=$(basename "${'$'}1"); fi
    fi
    for interface in wlan0 wlan1 p2p0; do
        if ip link show "${'$'}interface" >/dev/null 2>&1; then
            ip link set "${'$'}interface" down || echo "Warning: failed to bring ${'$'}interface down; continuing Wi-Fi recovery" >&2
        fi
    done
    reset_result=0
    printf '0\n' > /sys/module/wlan/parameters/con_mode || reset_result=${'$'}?
    if [ ! -e /sys/class/net/wlan0 ] && [ -d "/sys/class/ieee80211/${'$'}monitor_phy" ]; then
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
