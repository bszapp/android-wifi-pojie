package io.github.bszapp.wifitoolbox.ui.model

import io.github.bszapp.wifitoolbox.contract.task.TaskExecutionState
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiMode
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.UsbMonitorTaskPayload
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectWifiTaskPayload
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcTaskPayload
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinTaskPayload

/** 仅供界面使用的有效模式，不写回服务保存的网卡模式。 */
internal data class WifiListDisplayMode(
    val mode: WifiMode,
    val taskRunning: Boolean,
)

internal fun resolveWifiListDisplayMode(
    mode: WifiMode?,
    currentTask: TaskSnapshot?,
): WifiListDisplayMode {
    val running = currentTask?.takeIf { it.state == TaskExecutionState.RUNNING }
        ?: return WifiListDisplayMode(mode ?: WifiMode.NORMAL, taskRunning = false)
    return when (running.request.payload) {
        is ConnectWifiTaskPayload,
        is WpsPbcTaskPayload,
        is WpsPinTaskPayload -> WifiListDisplayMode(
            WifiMode.NORMAL, taskRunning = true,
        )
        UsbMonitorTaskPayload -> WifiListDisplayMode(
            WifiMode.MONITOR, taskRunning = true,
        )
        else -> WifiListDisplayMode(mode ?: WifiMode.NORMAL, taskRunning = true)
    }
}
