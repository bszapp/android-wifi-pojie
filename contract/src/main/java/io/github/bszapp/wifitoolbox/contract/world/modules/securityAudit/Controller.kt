package io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.settings.AuditLogPanelConfig
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdateRequest
import java.io.File
import kotlinx.coroutines.flow.StateFlow

/** 安全测试业务圈的任务控制接口；外壳声明仅保留在 Interface.kt。 */
interface ISecurityAuditTaskController {
    val state: StateFlow<SecurityAuditTaskControllerState>
    val auditHistory: StateFlow<List<AuditHistoryRecord>>
    val auditConfig: StateFlow<PskSecurityAuditConfig>
    val wpsAuditConfig: StateFlow<WpsSecurityAuditConfig>
    val logPanelConfig: StateFlow<AuditLogPanelConfig>

    fun configurePskSecurityAudit(config: PskSecurityAuditConfig)
    fun configureWpsSecurityAudit(config: WpsSecurityAuditConfig)
    fun configureLogPanel(config: AuditLogPanelConfig)
    fun stopTask(taskId: Long)
    fun updateTask(taskId: Long, update: TaskUpdateRequest)
    fun trackTask(taskId: Long)
    fun clearLogPanel(taskId: Long)

    suspend fun runPskSecurityAudit(
        input: PskSecurityAuditTaskInput,
        dictionary: File,
        taskCount: Int,
    ): Long

    suspend fun joinPskSecurityAuditPool(
        input: PskSecurityAuditTaskInput,
        taskCount: Int,
    ): Long

    suspend fun runWpsSecurityAudit(input: WpsSecurityAuditTaskInput): Long
    fun deleteAuditHistory(recordId: String)
}
