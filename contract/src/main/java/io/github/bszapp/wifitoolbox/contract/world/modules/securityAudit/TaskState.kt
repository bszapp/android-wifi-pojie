package io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.task.TaskLogState
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot

/** App/UI侧对单个漏洞检测任务的只读镜像。 */
data class SecurityAuditTrackedTask(
    val snapshot: TaskSnapshot,
    val logs: TaskLogState,
    val records: List<AuditRecord> = emptyList(),
    /** 日志面板的显示起点，仅用于本地展示，不裁剪服务端任务日志。 */
    val logPanelMinIndex: Long = 0L,
)

/** 漏洞检测模块自己的任务列表状态。 */
data class SecurityAuditTaskControllerState(
    val currentTaskId: Long? = null,
    val tasks: Map<Long, SecurityAuditTrackedTask> = emptyMap(),
) {
    val currentTask: TaskSnapshot?
        get() = currentTaskId?.let { tasks[it]?.snapshot }
}
