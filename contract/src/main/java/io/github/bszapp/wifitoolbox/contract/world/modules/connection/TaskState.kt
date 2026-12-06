package io.github.bszapp.wifitoolbox.contract.world.modules.connection

import io.github.bszapp.wifitoolbox.contract.task.TaskLogState
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsCapturedNetwork

/** App和UI侧对连接模块任务的只读镜像。 */
data class ConnectionTrackedTask(
    val snapshot: TaskSnapshot,
    val logs: TaskLogState,
    val capturedNetworks: List<WpsCapturedNetwork> = emptyList(),
    /** 日志面板的显示起点，仅用于本地展示，不裁剪服务端任务日志。 */
    val logPanelMinIndex: Long = 0L,
)
