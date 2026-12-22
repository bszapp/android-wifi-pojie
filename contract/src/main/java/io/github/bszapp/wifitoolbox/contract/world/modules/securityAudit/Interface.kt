package io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.WorldFlowRequirement
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.standardNetworkModuleMap
import io.github.bszapp.wifitoolbox.contract.settings.AuditLogPanelConfig
import io.github.bszapp.wifitoolbox.contract.settings.SettingItem
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdateRequest
import java.io.File
import kotlinx.coroutines.flow.StateFlow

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

object SecurityAuditModule : WorldModuleContract {
    override val kind = SecurityAuditKind
    override val recipes = listOf(SecurityAuditRecipe)
    override val ports = listOf(SecurityAuditInputPort)
    override val map = standardNetworkModuleMap("item_port_tools_asm_mc_1", ports)
    override val actions = setOf(SecurityAuditScanAction)
    override fun settings(): List<SettingItem> = listOf(PskSecurityAuditSettings())
}

val SecurityAuditInputPort = WorldModulePort("inputs", WorldModulePortDirection.INPUT)

val SecurityAuditKind = ModuleKind("securityAudit", "安全测试", panel = true)
val SecurityAuditRecipe = WorldRecipe(
    "securityAudit.audit", SecurityAuditKind,
    requirements = listOf(
        WorldFlowRequirement(FlowType.SCAN),
        WorldFlowRequirement(FlowType.MANAGED, minimum = 0, maximum = Int.MAX_VALUE),
    ),
)
val SecurityAuditScanAction = WorldAction("securityAudit.scan")
