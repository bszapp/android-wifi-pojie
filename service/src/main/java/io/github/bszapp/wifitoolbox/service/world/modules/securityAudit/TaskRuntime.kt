package io.github.bszapp.wifitoolbox.service.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage

import io.github.bszapp.wifitoolbox.contract.task.TaskProgress

/** 单次连接供服务调度使用；不改变通用任务 FINISHED 的公开契约。 */
internal enum class ConnectionAttemptResult { SUCCESS, FAILED, TIMEOUT, REJECTED, ERROR }
internal class ConnectionCleanupException(cause: Throwable) : Exception(cause)

/** MANAGED连接控制器向任务回传过程事件的纯Kotlin接口。 */
internal interface ManagedConnectionSink {
    val auditConfiguration: (() -> PskSecurityAuditConfig)?
    val attemptError: String?
    fun ensureRunning()
    fun log(text: String)
    fun logAuditResult(text: String)
    fun recordAttemptError(text: String)
    fun updateConnectionStage(stage: ManagedConnectionStage)
}

internal class TaskContext(
    private val taskId: Long,
    private val manager: TaskManager,
    private val progressReceiver: ((ManagedConnectionStage) -> Unit)? = null,
    private val checkAttempt: (() -> Unit)? = null,
    private val logPrefix: String = "",
    override val auditConfiguration: (() -> PskSecurityAuditConfig)? = null,
    private val auditKind: AuditRecordKind? = null,
) : ManagedConnectionSink {
    override fun log(text: String) = manager.appendLog(taskId, logPrefix + text, auditKind = auditKind)

    /** 每次尝试的精简结果或异常，不受详细日志开关过滤。 */
    override fun logAuditResult(text: String) =
        manager.appendLog(taskId, text, compactAuditEntry = true, auditKind = auditKind)

    @Volatile override var attemptError: String? = null
        private set

    override fun recordAttemptError(text: String) { attemptError = text }

    override fun updateConnectionStage(stage: ManagedConnectionStage) =
        requireNotNull(progressReceiver) { "当前上下文没有连接阶段接收器" }.invoke(stage)

    fun forAttempt(ssid: String, onProgress: (ManagedConnectionStage) -> Unit, check: () -> Unit,
        configuration: () -> PskSecurityAuditConfig,
        kind: AuditRecordKind = AuditRecordKind.DICTIONARY) =
        TaskContext(taskId, manager, onProgress, check, "[$ssid] ", configuration, kind)

    fun publishAuditNetworks(config: PskSecurityAuditConfig,
        networks: List<AuditRecord>,
        windows: List<String> = emptyList(),
        pinConfig: WpsSecurityAuditConfig = WpsSecurityAuditConfig()) =
        manager.updateAuditNetworks(taskId, networks) { revision, active ->
            SecurityAuditProgress(revision, active, config, pinConfig, windows)
        }

    fun publishAuditNetworks(config: WpsSecurityAuditConfig,
        networks: List<AuditRecord>) =
        manager.updateAuditNetworks(taskId, networks) { revision, active ->
            WpsSecurityAuditProgress(revision, active, config)
        }

    override fun ensureRunning() {
        if (manager.isStopRequested(taskId) || Thread.currentThread().isInterrupted) {
            throw InterruptedException("任务已收到停止请求")
        }
        manager.ensureExecutionAvailable()
        checkAttempt?.invoke()
    }
}
