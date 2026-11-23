package io.github.bszapp.wifitoolbox.service.task.old

import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdateRequest

internal interface ServiceTask {
    @Throws(InterruptedException::class)
    fun run(context: TaskContext)

    fun update(update: TaskUpdateRequest): Boolean = false
}

/** 单次连接供服务调度使用；不改变通用任务 FINISHED 的公开契约。 */
internal enum class ConnectionAttemptResult { SUCCESS, FAILED, TIMEOUT, REJECTED, ERROR }
internal class ConnectionCleanupException(cause: Throwable) : Exception(cause)

/** MANAGED连接控制器向任务回传过程事件的纯Kotlin接口。 */
internal interface ManagedConnectionSink {
    val auditConfiguration: (() -> io.github.bszapp.wifitoolbox.contract.task.PskSecurityAuditConfig)?
    val attemptError: String?
    fun ensureRunning()
    fun log(text: String)
    fun logAuditResult(text: String)
    fun recordAttemptError(text: String)
    fun updateProgress(progress: TaskProgress)
}

internal class TaskContext(
    private val taskId: Long,
    private val manager: TaskManager,
    private val progressReceiver: ((TaskProgress) -> Unit)? = null,
    private val checkAttempt: (() -> Unit)? = null,
    private val logPrefix: String = "",
    override val auditConfiguration: (() -> io.github.bszapp.wifitoolbox.contract.task.PskSecurityAuditConfig)? = null,
    private val auditKind: io.github.bszapp.wifitoolbox.contract.task.AuditRecordKind? = null,
) : ManagedConnectionSink {
    fun recordCapturedNetwork(network: io.github.bszapp.wifitoolbox.contract.task.WpsCapturedNetwork) =
        manager.recordCapturedNetwork(taskId, network)

    override fun log(text: String) = manager.appendLog(taskId, logPrefix + text, auditKind = auditKind)

    /** 每次尝试的精简结果或异常，不受详细日志开关过滤。 */
    override fun logAuditResult(text: String) =
        manager.appendLog(taskId, text, compactAuditEntry = true, auditKind = auditKind)

    @Volatile override var attemptError: String? = null
        private set

    override fun recordAttemptError(text: String) { attemptError = text }

    override fun updateProgress(progress: TaskProgress) {
        if (progressReceiver != null) progressReceiver.invoke(progress)
        else manager.updateProgress(taskId, progress)
    }

    fun forAttempt(ssid: String, onProgress: (TaskProgress) -> Unit, check: () -> Unit,
        configuration: () -> io.github.bszapp.wifitoolbox.contract.task.PskSecurityAuditConfig,
        kind: io.github.bszapp.wifitoolbox.contract.task.AuditRecordKind = io.github.bszapp.wifitoolbox.contract.task.AuditRecordKind.DICTIONARY) =
        TaskContext(taskId, manager, onProgress, check, "[$ssid] ", configuration, kind)

    fun publishAuditNetworks(config: io.github.bszapp.wifitoolbox.contract.task.PskSecurityAuditConfig,
        networks: List<io.github.bszapp.wifitoolbox.contract.task.AuditRecord>,
        windows: List<String> = emptyList(),
        pinConfig: io.github.bszapp.wifitoolbox.contract.task.WpsSecurityAuditConfig =
            io.github.bszapp.wifitoolbox.contract.task.WpsSecurityAuditConfig()) =
        manager.updateAuditNetworks(taskId, networks) { revision, active ->
            TaskProgress.SecurityAudit(revision, active, config, pinConfig, windows)
        }

    fun publishAuditNetworks(config: io.github.bszapp.wifitoolbox.contract.task.WpsSecurityAuditConfig,
        networks: List<io.github.bszapp.wifitoolbox.contract.task.AuditRecord>) =
        manager.updateAuditNetworks(taskId, networks) { revision, active ->
            TaskProgress.WpsSecurityAudit(revision, active, config)
        }

    override fun ensureRunning() {
        if (manager.isStopRequested(taskId) || Thread.currentThread().isInterrupted) {
            throw InterruptedException("任务已收到停止请求")
        }
        manager.ensureExecutionAvailable()
        checkAttempt?.invoke()
    }
}
