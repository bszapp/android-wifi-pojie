package io.github.bszapp.wifitoolbox.service.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*

import io.github.bszapp.wifitoolbox.service.*

import android.net.wifi.ScanResult
import android.os.ParcelFileDescriptor
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.task.*
import io.github.bszapp.wifitoolbox.contract.wifilist.createScanResultCompat
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
internal class WorldAuditTasks(
    private val flows: WorldModuleFlows,
    private val terminals: TerminalManager,
    private val androidApi: () -> AndroidApi,
    private val scanResults: () -> List<WorldNetwork>,
    private val logs: ModuleTaskLogs,
    private val reportError: (String, Throwable) -> Unit,
    private val module: Long,
    private val configuration: () -> WorldConfiguration?,
    private val onChanged: () -> Unit,
) : AutoCloseable {
    private val lock = Any()
    private var currentHolder: Holder? = null
    private var lastAppliedConfig: PskSecurityAuditConfig? = null

    private inner class Holder {
        val managed = WorldAuditManagedController(flows, androidApi)
        val manager = TaskManager(
            androidApiProvider = { runCatching(androidApi).getOrNull() },
            terminalManager = terminals,
            normalModeTaskReadyProvider = { true },
            scanResultsProvider = { scanResults().map { it.toScanResult() } },
            onSavedWifiNetworksChanged = {},
            onError = { operation, error -> reportError(operation, error) },
            managedAuditController = managed,
            executionAvailable = { true },
            logs = logs,
            onChanged = onChanged,
        )

        fun close() {
            try { manager.close() } finally {
                runCatching { managed.close() }
            }
        }
    }

    fun prepare() {
        // 输入是否足以执行某项检测由该项操作自己的校验和执行结果决定。
    }

    private fun holder(): Holder {
        prepare()
        return synchronized(lock) { currentHolder ?: Holder().also { currentHolder = it } }
    }

    private fun normalize(config: PskSecurityAuditConfig): PskSecurityAuditConfig {
        // 旧字段不再承载运行路由；真实窗口始终来自当前MANAGED输入线。
        return config.copy(selectedInterfaces = emptyList())
    }

    private fun currentConfig(): PskSecurityAuditConfig =
        normalize(configuration() as? PskSecurityAuditConfig ?: PskSecurityAuditConfig())

    fun configure(config: WorldConfiguration?) {
        val normalized = normalize(config as? PskSecurityAuditConfig ?: PskSecurityAuditConfig())
        val target = synchronized(lock) {
            if (lastAppliedConfig == normalized) return
            lastAppliedConfig = normalized
            val manager = currentHolder?.manager ?: return
            val taskId = manager.currentTaskId().takeIf { it != TaskManager.NO_TASK_ID } ?: return
            manager to taskId
        }
        runCatching {
            target.first.update(target.second, TaskUpdateRequest(PskSecurityAuditConfigure(normalized)))
        }.onFailure { error ->
            reportError("更新安全测试模块配置", error)
        }
    }

    private fun normalize(request: TaskStartRequest): TaskStartRequest = when (val payload = request.payload) {
        is PskSecurityAuditRequest -> request.copy(payload = PskSecurityAuditRequest(
            payload.input.copy(config = currentConfig())))
        is WpsSecurityAuditRequest -> request.copy(payload = WpsSecurityAuditRequest(
            payload.input.copy(schedulerConfig = currentConfig())))
        else -> error("安全测试模块只接受弱密码或PIN检测任务")
    }

    private fun normalize(update: TaskUpdateRequest): TaskUpdateRequest = when (val payload = update.payload) {
        is PskSecurityAuditConfigure ->
            update.copy(payload = PskSecurityAuditConfigure(normalize(payload.config)))
        else -> update
    }

    private inline fun <T> start(block: (TaskManager) -> T): T {
        val holder = holder()
        return block(holder.manager)
    }

    fun runPasswords(request: TaskStartRequest,
        dictionary: ParcelFileDescriptor, count: Int): Long =
        start { it.runPskSecurityAuditRecords(normalize(request), dictionary, count) }

    fun joinPasswords(request: TaskStartRequest, count: Int): Long {
        val holder = holder()
        return holder.manager.joinPskSecurityAuditRecords(normalize(request), count)
    }

    fun runPins(request: TaskStartRequest): Long = start { it.start(normalize(request)) }

    fun current(): Long = synchronized(lock) {
        currentHolder?.manager?.currentTaskId() ?: TaskManager.NO_TASK_ID
    }

    fun taskIds(offset: Int): LongArray = synchronized(lock) { currentHolder }
        ?.manager?.auditTaskIds(offset) ?: longArrayOf()

    private fun existingManager(): TaskManager = requireNotNull(synchronized(lock) {
        currentHolder?.manager
    }) { "安全测试任务运行时尚未建立" }

    fun snapshot(task: Long): TaskSnapshot = existingManager().snapshot(task)
    fun records(task: Long, from: Int): AuditRecordPage = existingManager().auditNetworkPage(task, from)
    fun range(task: Long): TaskLogRangeSnapshot = existingManager().taskLogRange(task)
    fun logs(task: Long, from: Long, to: Long): TaskLogBatch = existingManager().taskLogs(task, from, to)

    fun stop(task: Long): Boolean {
        val manager = synchronized(lock) { currentHolder?.manager }
        if (manager == null) {
            Log.d(STOP_TEST_TAG, "host.stop module=$module task=$task holder=false accepted=false")
            return false
        }
        val accepted = manager.stop(task)
        Log.d(STOP_TEST_TAG,
            "host.stop module=$module task=$task holder=true accepted=$accepted current=${manager.currentTaskId()}")
        return accepted
    }

    fun update(task: Long, update: TaskUpdateRequest): Boolean {
        val updateType = update.payload.javaClass.simpleName
        val manager = synchronized(lock) { currentHolder?.manager }
        if (manager == null) {
            Log.d(STOP_TEST_TAG,
                "host.update module=$module task=$task type=$updateType holder=false accepted=false")
            return false
        }
        val accepted = manager.update(task, normalize(update))
        Log.d(STOP_TEST_TAG,
            "host.update module=$module task=$task type=$updateType holder=true accepted=$accepted current=${manager.currentTaskId()}")
        return accepted
    }

    fun active(): Boolean = synchronized(lock) {
        currentHolder?.manager?.currentTaskId() != null &&
            currentHolder?.manager?.currentTaskId() != TaskManager.NO_TASK_ID
    }

    fun stopAll() {
        val active = synchronized(lock) { currentHolder?.let { holder ->
            holder.manager.currentTaskId().takeIf { it != TaskManager.NO_TASK_ID }
                ?.let { holder.manager to it }
        } }
        active?.let { (manager, task) -> manager.stop(task) }
    }

    fun remove() {
        synchronized(lock) { currentHolder.also { currentHolder = null } }?.close()
    }

    fun detachInvalid() {
        // 世界输入变化不销毁模块自己的任务、记录和日志；具体操作按当前输入自行成功或失败。
    }

    fun activitySummary(): String? = synchronized(lock) {
        currentHolder?.takeIf { it.manager.currentTaskId() != TaskManager.NO_TASK_ID }
            ?.let { "安全测试（$module）执行中" }
    }

    override fun close() {
        synchronized(lock) { currentHolder.also { currentHolder = null } }?.close()
    }

    private fun WorldNetwork.toScanResult(): ScanResult = createScanResultCompat().also { result ->
        result.SSID = ssid
        result.BSSID = bssid
        result.frequency = frequency
        result.level = level
        result.capabilities = security
        channelWidth?.let { result.channelWidth = it }
        center0?.let { result.centerFreq0 = it }
        center1?.let { result.centerFreq1 = it }
    }

    private companion object {
        const val STOP_TEST_TAG = "WorldAuditStopTest"
    }
}
