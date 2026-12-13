package io.github.bszapp.wifitoolbox.service.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionConfig

import io.github.bszapp.wifitoolbox.contract.task.TaskExecutionState
import io.github.bszapp.wifitoolbox.contract.task.TaskLogBatch
import io.github.bszapp.wifitoolbox.contract.task.TaskRequestPayload
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdateRequest
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdatePayload
import io.github.bszapp.wifitoolbox.service.AndroidApi
import io.github.bszapp.wifitoolbox.service.ModuleTaskLogs
import io.github.bszapp.wifitoolbox.service.TerminalManager
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import android.os.ParcelFileDescriptor
import android.net.wifi.ScanResult
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.wifilist.supportsWps
import io.github.bszapp.wifitoolbox.contract.task.*

/** 安全测试模块私有任务、记录与日志运行时。 */
internal class TaskManager(
    private val androidApiProvider: () -> AndroidApi?,
    private val terminalManager: TerminalManager,
    private val normalModeTaskReadyProvider: () -> Boolean,
    private val managedAuditController: ManagedAuditController,
    private val scanResultsProvider: () -> List<ScanResult>,
    private val onSavedWifiNetworksChanged: () -> Unit,
    private val onError: (operation: String, error: Throwable) -> Unit,
    private val executionAvailable: () -> Boolean = { true },
    private val logs: ModuleTaskLogs,
) : AutoCloseable {
    private val lock = Any()
    private val records = linkedMapOf<Long, TaskRecord>()
    private val taskExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "service-task-runner").apply { isDaemon = true }
    }

    private var nextTaskId = 1L
    private var currentTaskId: Long? = null
    private var closed = false

    fun start(request: TaskStartRequest): Long {
        val payload = request.payload as? WpsSecurityAuditRequest
            ?: error("漏洞检测模块只接受PIN检测任务")
        return runPinAudit(payload.input)
    }

    private fun newAuditDispatcher(config: PskSecurityAuditConfig, pin: WpsSecurityAuditConfig): SecurityAuditDispatcher {
        val api = androidApiProvider() ?: error("AndroidApi尚未初始化")
        return SecurityAuditDispatcher(config, managedAuditController, pin) { target, selected, context, changed ->
            WpsSecurityAuditAttempt(target, selected, terminalManager, api, scanResultsProvider,
                onSavedWifiNetworksChanged, onError, context, changed)
        }
    }

    private fun runPinAudit(input: WpsSecurityAuditTaskInput): Long {
        val normalized = input.copy(config = input.config.withSharedAuditBehavior(input.schedulerConfig))
        validateWpsAudit(normalized)
        validateAuditConfig(normalized.schedulerConfig)
        require(PagedDataTransport.bytes(normalized).size <= 64 * 1024) { "PIN检测请求元数据过大" }
        val (parent, created) = synchronized(lock) {
            check(!closed) { "任务管理器已关闭" }
            val current = currentTaskId?.let(records::get)
            check(current == null || current.snapshot.request.payload is SecurityAuditRequest &&
                current.snapshot.state == TaskExecutionState.RUNNING && !current.stopRequested) { "已有其他任务正在运行或漏洞检测正在结束" }
            val dispatcher = current?.auditDispatcher ?: newAuditDispatcher(normalized.schedulerConfig, normalized.config)
            check(dispatcher.isAccepting()) { "漏洞检测正在结束" }
            val isNew = current == null
            val record = current ?: run {
                check(nextTaskId < Long.MAX_VALUE) { "任务ID已耗尽" }
                val id = nextTaskId++
                TaskRecord(TaskSnapshot(id, TaskStartRequest(SecurityAuditRequest(
                    normalized.schedulerConfig, normalized.config)),
                    TaskExecutionState.RUNNING, null), auditDispatcher = dispatcher).also {
                    records[id] = it
                    currentTaskId = id
                }
            }
            check(dispatcher.configure(normalized.schedulerConfig) && dispatcher.configurePins(normalized.config) &&
                dispatcher.submitPins(normalized.targets, TaskContext(record.snapshot.taskId, this))) { "漏洞检测正在结束" }
            if (isNew) taskExecutor.execute { executeAudit(dispatcher, record.snapshot.taskId) }
            record to isNew
        }
        appendLog(parent.snapshot.taskId, "漏洞检测已加入${normalized.targets.size}条PIN测试记录", compactAuditEntry = true)
        return parent.snapshot.taskId
    }

    /** 单条内部记录沿用原有事务。 */
    fun runPskSecurityAudit(request: TaskStartRequest, fd: ParcelFileDescriptor): Long =
        runPskSecurityAuditRecords(request, fd, 1)

    /** 一次读取字典，在同一个顶层任务内加入 taskCount 条测试记录。 */
    fun runPskSecurityAuditRecords(request: TaskStartRequest, fd: ParcelFileDescriptor, taskCount: Int): Long {
        require(taskCount in 1..8) { "测试记录数量应为 1～8 条" }
        val input = (request.payload as? PskSecurityAuditRequest)?.input
            ?: error("弱密码检测请求类型不正确")
        validateAudit(input)
        require(input.network.sharedWithRecordId == null) { "共享候选池不能重复提交字典" }
        require(PagedDataTransport.bytes(request).size <= 64 * 1024) { "弱密码检测请求元数据过大" }
        val passwords = PskSecurityAuditDictionaryTransport.read(fd)
        require(passwords.isNotEmpty()) { "字典为空" }
        val (record, created) = synchronized(lock) {
            check(!closed) { "任务管理器已关闭" }
            val current = currentTaskId?.let(records::get)
            check(current == null || current.snapshot.request.payload is SecurityAuditRequest &&
                current.snapshot.state == TaskExecutionState.RUNNING && !current.stopRequested) {
                "已有其他任务正在运行或弱密码检测正在结束"
            }
            val isNew = current == null
            val dispatcher = current?.auditDispatcher ?: run {
                check(isNew) { "弱密码检测调度器不可用" }
                newAuditDispatcher(input.config, WpsSecurityAuditConfig())
            }
            check(dispatcher.isAccepting()) { "弱密码检测正在结束" }
            val parent = current ?: run {
                check(nextTaskId < Long.MAX_VALUE) { "任务 ID 已耗尽" }
                val id = nextTaskId++
                TaskRecord(TaskSnapshot(id, TaskStartRequest(SecurityAuditRequest(input.config, dispatcher.currentPinConfig())),
                    TaskExecutionState.RUNNING, null), auditDispatcher = dispatcher).also {
                    records[id] = it
                    currentTaskId = id
                }
            }
            if (dispatcher.currentConfig() != input.config) check(dispatcher.configure(input.config)) { "调度器已结束" }
            if (!dispatcher.submitGroup(input.network, passwords, taskCount, TaskContext(parent.snapshot.taskId, this))) {
                if (isNew) {
                    records.remove(parent.snapshot.taskId)
                    currentTaskId = null
                    nextTaskId--
                }
                error("调度器已结束")
            }
            if (isNew) taskExecutor.execute { executeAudit(dispatcher, parent.snapshot.taskId) }
            parent to isNew
        }
        appendLog(record.snapshot.taskId, if (created) "弱密码检测任务已创建：加入 $taskCount 条测试记录"
            else "弱密码检测已加入 $taskCount 条测试记录")
        return record.snapshot.taskId
    }

    /** 单条内部记录沿用原有事务。 */
    fun joinPskSecurityAuditPool(request: TaskStartRequest): Long =
        joinPskSecurityAuditRecords(request, 1)

    /** 一次将 taskCount 条内部记录接入同一个候选池。 */
    fun joinPskSecurityAuditRecords(request: TaskStartRequest, taskCount: Int): Long {
        require(taskCount in 1..8) { "测试记录数量应为 1～8 条" }
        val input = (request.payload as? PskSecurityAuditRequest)?.input
            ?: error("共享候选池请求类型不正确")
        validateAudit(input)
        val sourceId = input.network.sharedWithRecordId ?: error("未指定共享来源记录")
        require(PagedDataTransport.bytes(request).size <= 64 * 1024) { "共享候选池请求元数据过大" }
        val taskId = synchronized(lock) {
            check(!closed) { "任务管理器已关闭" }
            val parent = currentTaskId?.let(records::get)?.takeIf {
                it.snapshot.request.payload is SecurityAuditRequest &&
                    it.snapshot.state == TaskExecutionState.RUNNING && !it.stopRequested
            } ?: error("没有运行中的弱密码检测")
            val dispatcher = parent.auditDispatcher?.takeIf { it.isAccepting() }
                ?: error("没有可共享的运行中弱密码检测")
            val source = parent.auditNetworks.asSequence().filterIsInstance<AuditRecord.Dictionary>()
                .firstOrNull { it.id == sourceId && it.active }
                ?: error("共享来源记录已结束")
            require(source.input.dictionaryId == input.network.dictionaryId) { "共享字典标识与来源记录不一致" }
            if (!dispatcher.joinGroup(input.network, taskCount, TaskContext(parent.snapshot.taskId, this))) {
                error("共享候选池已停止接受新任务")
            }
            parent.snapshot.taskId
        }
        appendLog(taskId, "弱密码检测已加入 $taskCount 条共享候选池测试记录")
        return taskId
    }

    private fun executeAudit(dispatcher: SecurityAuditDispatcher, taskId: Long) {
        try {
            appendLog(taskId, "任务开始", compactAuditEntry = true)
            dispatcher.run()
        } catch (_: InterruptedException) {
            Thread.interrupted()
        } catch (error: Throwable) {
            appendLog(taskId, "调度器异常：${error.message ?: error.javaClass.name}")
        } finally {
            appendLog(taskId, "[任务结束]", compactAuditEntry = true)
            finish(taskId)
        }
    }

    fun auditTaskIds(offset: Int): LongArray = synchronized(lock) {
        require(offset >= 0)
        records.values.asSequence().filter {
            it.snapshot.request.payload is SecurityAuditRequest ||
                it.snapshot.request.payload is PskSecurityAuditRequest ||
                it.snapshot.request.payload is WpsSecurityAuditRequest
        }
            .drop(offset).take(100).map { it.snapshot.taskId }.toList().toLongArray()
    }

    fun auditNetworkPage(taskId: Long, fromIndex: Int): AuditRecordPage = synchronized(lock) {
        val record = records[taskId] ?: error("任务 $taskId 不存在")
        val networks = record.auditNetworks
        require(fromIndex in 0..networks.size)
        var end = minOf(fromIndex + 100, networks.size)
        while (true) {
            val page = AuditRecordPage(record.auditRevision, fromIndex, networks.size, networks.subList(fromIndex, end).toList())
            if (PagedDataTransport.bytes(page).size <= PagedDataTransport.MAX_PAGE_BYTES) return@synchronized page
            check(end > fromIndex + 1) { "单条弱密码检测记录超过传输预算" }
            end--
        }
        @Suppress("UNREACHABLE_CODE") error("不可达")
    }

    internal fun updateAuditNetworks(
        taskId: Long,
        networks: List<AuditRecord>,
        progressOf: (revision: Long, activeCount: Int) -> TaskProgress,
    ) {
        synchronized(lock) {
            val record = records[taskId] ?: return
            val active = networks.count { it.active }
            if (record.auditNetworks == networks && record.snapshot.progress == progressOf(record.auditRevision, active)) return
            record.auditNetworks = networks
            record.auditRevision++
            updateProgress(taskId, progressOf(record.auditRevision, networks.count { it.active }))
        }
    }

    fun stop(taskId: Long): Boolean {
        val target = synchronized(lock) {
            val record = records[taskId]
            if (record == null) {
                Log.d(STOP_TEST_TAG, "manager.stop task=$taskId record=false accepted=false")
                return false
            }
            if (record.snapshot.state == TaskExecutionState.FINISHED) {
                Log.d(STOP_TEST_TAG, "manager.stop task=$taskId state=FINISHED accepted=true")
                return true
            }
            if (record.stopRequested) {
                Log.d(STOP_TEST_TAG, "manager.stop task=$taskId state=${record.snapshot.state} alreadyStopping=true accepted=true")
                return true
            }
            val dispatcherAccepted = record.auditDispatcher?.stopAll()
            record.stopRequested = true
            Log.d(STOP_TEST_TAG,
                "manager.stop task=$taskId state=${record.snapshot.state} dispatcher=${record.auditDispatcher != null} " +
                    "dispatcherAccepted=$dispatcherAccepted accepted=true")
            record.auditDispatcher to record.runnerThread
        }
        appendLog(taskId, "收到停止任务指令", compactAuditEntry = true)
        if (target.first == null) target.second?.interrupt()
        return true
    }

    fun update(taskId: Long, update: TaskUpdateRequest): Boolean {
        val updateType = update.payload.javaClass.simpleName
        val accepted = synchronized(lock) {
            val record = records[taskId] ?: return@synchronized false
            if (record.snapshot.state == TaskExecutionState.FINISHED &&
                record.snapshot.request.payload is SecurityAuditRequest) {
                val initial = record.snapshot.request.payload as SecurityAuditRequest
                val previous = record.snapshot.progress as? SecurityAuditProgress
                    ?: SecurityAuditProgress(record.auditRevision, 0, initial.config, initial.pinConfig)
                when (val payload = update.payload) {
                    is PskSecurityAuditConfigure -> {
                        updateProgress(taskId, previous.copy(config = payload.config), allowFinished = true)
                        return@synchronized true
                    }
                    is WpsSecurityAuditConfigure -> {
                        updateProgress(taskId, previous.copy(pinConfig = payload.config), allowFinished = true)
                        return@synchronized true
                    }
                    else -> Unit
                }
            }
            record.auditDispatcher?.let { dispatcher ->
                validateUpdate(record.snapshot, update)
                return@synchronized when (val payload = update.payload) {
                    is WpsSecurityAuditConfigure ->
                        record.snapshot.state == TaskExecutionState.RUNNING && dispatcher.configurePins(payload.config)
                    is PskSecurityAuditConfigure ->
                        record.snapshot.state == TaskExecutionState.RUNNING && dispatcher.configure(payload.config)
                    is PskSecurityAuditStopRecord -> {
                        val target = record.auditNetworks.firstOrNull { it.id == payload.recordId }
                            ?: error("目标测试记录不存在")
                        // 停止是幂等操作，重复点击或快照延迟不应被报告为顶层任务结束。
                        record.stopRequested || !target.active || !dispatcher.isAccepting() ||
                            dispatcher.stopRecord(payload.recordId)
                    }
                    is PskSecurityAuditStopGroup -> {
                        val members = record.auditNetworks.filterIsInstance<AuditRecord.Dictionary>().filter {
                            it.ssid == payload.ssid && (it.groupId ?: it.id) == payload.groupId
                        }
                        require(members.isNotEmpty()) { "目标网络的候选池不存在" }
                        record.stopRequested || members.none { it.active } || !dispatcher.isAccepting() ||
                            dispatcher.stopGroup(payload.ssid, payload.groupId)
                    }
                    is PskSecurityAuditRemove -> {
                        val members = record.auditNetworks.filterIsInstance<AuditRecord.Dictionary>()
                            .filter { it.ssid == payload.ssid }
                        require(members.isNotEmpty()) { "目标网络的测试记录不存在" }
                        record.stopRequested || members.none { it.active } || !dispatcher.isAccepting() ||
                            dispatcher.stopNetwork(payload.ssid)
                    }
                    else -> error("弱密码检测不支持此更新")
                }
            }
            false
        }
        Log.d(STOP_TEST_TAG,
            "manager.update task=$taskId type=$updateType accepted=$accepted " +
                "current=${currentTaskId()} state=${runCatching { snapshot(taskId).state }.getOrNull()}")
        return accepted
    }

    fun currentTaskId(): Long = synchronized(lock) { currentTaskId ?: NO_TASK_ID }

    fun snapshot(taskId: Long): TaskSnapshot = synchronized(lock) {
        records[taskId]?.snapshot ?: throw IllegalArgumentException("任务 $taskId 不存在")
    }

    fun taskLogRange(taskId: Long): TaskLogRangeSnapshot {
        synchronized(lock) {
            require(records.containsKey(taskId)) { "任务 $taskId 不存在" }
        }
        return logs.range(taskId).toRange()
    }

    fun taskLogs(taskId: Long, fromIdInclusive: Long, toIdInclusive: Long): TaskLogBatch {
        synchronized(lock) {
            require(records.containsKey(taskId)) { "任务 $taskId 不存在" }
        }
        return logs.batch(taskId, fromIdInclusive, toIdInclusive)
    }

    internal fun appendLog(taskId: Long, text: String, compactAuditEntry: Boolean = false, auditKind: AuditRecordKind? = null) {
        val accepted = synchronized(lock) {
            val record = records[taskId] ?: return
            // 在分配日志ID、缓存和广播之前过滤，关闭详细日志时不积累原始输出。
            val detailedLogging = when (val payload = record.snapshot.request.payload) {
                is SecurityAuditRequest -> {
                    val progress = record.snapshot.progress as? SecurityAuditProgress
                    val password = record.auditDispatcher?.currentConfig()?.detailedLogging ?: progress?.config?.detailedLogging ?: payload.config.detailedLogging
                    val pin = record.auditDispatcher?.currentPinConfig()?.detailedLogging ?: progress?.pinConfig?.detailedLogging ?: payload.pinConfig.detailedLogging
                    when (auditKind) { AuditRecordKind.DICTIONARY -> password; AuditRecordKind.WPS -> pin; null -> password || pin }
                }
                is PskSecurityAuditRequest -> record.auditDispatcher?.currentConfig()?.detailedLogging
                    ?: (record.snapshot.progress as? PskSecurityAuditProgress)?.config?.detailedLogging
                    ?: payload.input.config.detailedLogging
                is WpsSecurityAuditRequest -> (record.snapshot.progress as? WpsSecurityAuditProgress)?.config?.detailedLogging
                    ?: payload.input.config.detailedLogging
                else -> true
            }
            if (!detailedLogging && !compactAuditEntry) return
            true
        }
        if (accepted) logs.append(taskId, text)
    }

    internal fun updateProgress(
        taskId: Long,
        progress: TaskProgress,
        allowFinished: Boolean = false,
    ) {
        val snapshot = synchronized(lock) {
            val record = records[taskId] ?: return
            if (record.snapshot.state != TaskExecutionState.RUNNING && !allowFinished) return
            record.snapshot = record.snapshot.copy(
                progress = progress,
            )
            record.snapshot
        }
    }

    internal fun isStopRequested(taskId: Long): Boolean = synchronized(lock) {
        records[taskId]?.stopRequested != false
    }

    internal fun ensureExecutionAvailable() {
        check(executionAvailable()) { "任务所属模块的控制输入已变更" }
    }

    internal fun auditNotificationText(): String? = synchronized(lock) {
        val task = currentTaskId?.let(records::get)?.takeIf {
            it.auditDispatcher != null && it.snapshot.state == TaskExecutionState.RUNNING
        } ?: return@synchronized null
        val active = task.auditNetworks.filter { it.active }
        val windows = (task.snapshot.progress as? SecurityAuditProgress)?.windows.orEmpty()
        if (windows.isNotEmpty()) {
            val busy = active.mapNotNull { record ->
                when (record) {
                    is AuditRecord.Dictionary -> record.window?.let { it to "弱密码,${record.ssid},${record.attemptPassword ?: "?"}" }
                    is AuditRecord.Wps -> record.window?.let { it to "PIN,${record.ssid},${record.attemptPin ?: "?"}" }
                }
            }.toMap()
            return@synchronized "漏洞检测\n" + windows.joinToString("\n") { "$it> ${busy[it] ?: "IDLE"}" }
        }
        val current = active.firstOrNull { it.state == PskSecurityAuditNetworkState.CONNECTING }
        if (current != null) "漏洞检测：${current.ssid}，${current.message}"
        else "漏洞检测：${active.size}条记录等待窗口或冷却"
    }

    /** 旧版剩余时间格式：不足1分钟为「<1m」，其余按「Xd Xh Xm」拼接。 */
    private fun formatDurationMinutes(millis: Long): String {
        val totalMinutes = millis.coerceAtLeast(0) / 60000
        if (totalMinutes < 1) return "<1m"
        val days = totalMinutes / (24 * 60)
        val hours = (totalMinutes % (24 * 60)) / 60
        val minutes = totalMinutes % 60
        val parts = mutableListOf<String>()
        if (days > 0) parts.add("${days}d")
        if (hours > 0 || days > 0) parts.add("${hours}h")
        parts.add("${minutes}m")
        return parts.joinToString(" ")
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            records.values.filter { it.snapshot.state == TaskExecutionState.RUNNING }
                .map { it.snapshot.taskId }
        }
        active.forEach(::stop)
        taskExecutor.shutdownNow()
        check(taskExecutor.awaitTermination(20, TimeUnit.SECONDS)) {
            "任务清理尚未完成，不能退出服务"
        }
    }

    private fun finish(taskId: Long) {
        val snapshot = synchronized(lock) {
            val record = records[taskId] ?: return
            if (record.snapshot.state == TaskExecutionState.FINISHED) return
            record.snapshot = record.snapshot.copy(
                state = TaskExecutionState.FINISHED,
            )
            if (currentTaskId == taskId) currentTaskId = null
            record.snapshot
        }
        Log.d(STOP_TEST_TAG,
            "manager.finish task=$taskId state=${snapshot.state} stopRequested=${isStopRequested(taskId)}")
    }

    private fun validateUpdate(snapshot: TaskSnapshot, update: TaskUpdateRequest) {
        val request = snapshot.request
        val requestPayload = request.payload
        if (requestPayload is SecurityAuditRequest) {
            when (val payload = update.payload) {
                is PskSecurityAuditConfigure -> {
                    val previous = (snapshot.progress as? SecurityAuditProgress)?.config ?: requestPayload.config
                    if (payload.config.copy(detailedLogging = previous.detailedLogging) != previous)
                        validateAuditConfig(payload.config)
                }
                is WpsSecurityAuditConfigure -> {
                    val previous = (snapshot.progress as? SecurityAuditProgress)?.pinConfig ?: requestPayload.pinConfig
                    if (payload.config.copy(detailedLogging = previous.detailedLogging) != previous)
                        validateWpsAuditConfig(payload.config)
                }
                is PskSecurityAuditStopRecord -> java.util.UUID.fromString(payload.recordId)
                is PskSecurityAuditStopGroup -> java.util.UUID.fromString(payload.groupId)
                is PskSecurityAuditRemove -> require(payload.ssid.toByteArray(Charsets.UTF_8).size in 1..32)
                else -> error("漏洞检测不支持此更新")
            }
            return
        }
        if (requestPayload is PskSecurityAuditRequest) {
            when (val payload = update.payload) {
                is PskSecurityAuditConfigure -> {
                    val previous = (snapshot.progress as? PskSecurityAuditProgress)?.config
                        ?: requestPayload.input.config
                    // 展示与日志开关不需要重新检查连接环境。
                    if (payload.config.copy(detailedLogging = previous.detailedLogging) != previous)
                        validateAuditConfig(payload.config)
                }
                is PskSecurityAuditStopRecord -> java.util.UUID.fromString(payload.recordId)
                is PskSecurityAuditStopGroup -> {
                    java.util.UUID.fromString(payload.groupId)
                    require(payload.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "网络名称长度应为1到32字节" }
                }
                is PskSecurityAuditRemove -> {
                    require(payload.mac == null) { "弱密码检测按 SSID 停止" }
                    require(payload.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "SSID 长度应为 1～32 字节" }
                }
                else -> error("弱密码检测不支持此更新")
            }
            return
        }
        if (requestPayload is WpsSecurityAuditRequest) {
            when (val payload = update.payload) {
                is WpsSecurityAuditConfigure -> {
                    val previous = (snapshot.progress as? WpsSecurityAuditProgress)?.config
                        ?: requestPayload.input.config
                    if (payload.config.copy(detailedLogging = previous.detailedLogging) != previous)
                        validateWpsAuditConfig(payload.config)
                }
                is PskSecurityAuditRemove -> validateWpsTarget(WpsSecurityAuditTarget(payload.ssid, payload.mac))
                is WpsSecurityAuditAdd -> validateWpsAudit(WpsSecurityAuditTaskInput(
                    (request.payload as WpsSecurityAuditRequest).input.config, payload.targets))
                else -> error("PIN漏洞检测不支持此更新")
            }
            return
        }
        error("当前任务不支持运行时更新")
    }

    private fun validateWpsAudit(input: WpsSecurityAuditTaskInput) {
        require(input.targets.isNotEmpty()) { "至少选择一个网络" }
        val seen = mutableSetOf<String>()
        input.targets.forEach { target ->
            validateWpsTarget(target)
            require(seen.add(wpsAuditTargetKey(target.ssid, target.mac))) { "同一目标只能出现一次" }
        }
        validateWpsAuditConfig(input.config)
    }

    private fun validateWpsTarget(target: WpsSecurityAuditTarget) {
            require(target.resumePhase != WpsSecurityAuditPhase.DONE) { "请选择有效的起始阶段" }
            require(target.resumeFirstHalfIndex in 0..10000 && target.resumeSecondHalfIndex in 0..1000) { "起始数字超出范围" }
            target.resumeFirstHalf?.let { require(it.matches(Regex("[0-9]{4}"))) { "已知前四位必须为四位数字" } }
            require(target.resumePhase != WpsSecurityAuditPhase.SECOND_HALF || target.resumeFirstHalf != null) {
                "从后三位阶段开始必须提供已知前四位"
            }
            require(target.ssid.toByteArray(Charsets.UTF_8).size in 0..32) { "SSID 长度不能超过32字节" }
            require(target.ssid.isNotEmpty() || target.mac != null) { "隐藏网络必须先选择具体接入点" }
            target.mac?.let { mac ->
                require(MAC_ADDRESS.matches(mac)) { "目标设备 MAC 格式非法：$mac" }
                require((mac.substringBefore(':').toInt(16) and 1) == 0 && mac != "00:00:00:00:00:00") {
                    "目标设备 MAC 必须为有效单播地址"
                }
            }
    }

    private fun validateWpsAuditConfig(config: WpsSecurityAuditConfig) {
        require(config.attemptTimeoutMillis in 1000L..10000L) { "PIN单次尝试时间超出范围" }
        check(normalModeTaskReadyProvider()) { "PIN漏洞检测只能在普通模式且容器环境已配置时运行" }
        require(config.retryCount in 0..6 && config.cooldownBaseMillis in 0..8000) { "重试/冷却配置非法" }
        require(config.macChangeThreshold in 1..5) { "异常时更换的连续重试次数应为 1～5" }
        managedAuditController.validateWpsEnvironment()
    }

    private fun validateAudit(input: PskSecurityAuditTaskInput) {
        require(input.network.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "SSID 长度应为 1～32 字节" }
        java.util.UUID.fromString(input.network.dictionaryId)
        input.network.sharedWithRecordId?.let(java.util.UUID::fromString)
        require(input.network.dictionaryNames.isNotEmpty()) { "未选择字典" }
        require(input.network.startIndex >= 0) { "字典起始位置非法" }
        validateAuditConfig(input.config)
    }

    private fun validateAuditConfig(config: PskSecurityAuditConfig) {
        check(normalModeTaskReadyProvider()) { "弱密码检测只能在普通网卡模式运行" }
        require(config.retryCount in 0..6 && config.cooldownBaseMillis in 0..8000) { "重试/冷却配置非法" }
        require(config.macChangeThreshold in 1..5) { "异常时更换的连续重试次数应为 1～5" }
        require(config.selectedInterfaces.distinct().size == config.selectedInterfaces.size &&
            config.selectedInterfaces.all { it.matches(Regex("[A-Za-z0-9_.-]{1,15}")) }) { "所选网卡名称非法或重复" }
        require(config.managedSourceBlacklist.distinct().size == config.managedSourceBlacklist.size &&
            config.managedSourceBlacklist.all(String::isNotBlank)) { "MANAGED输入名称黑名单非法或重复" }
        validateConnectionConfig(config.connection)
        if (managedAuditController.inputs().any { it.source !in config.managedSourceBlacklist }) {
            managedAuditController.validatePasswordEnvironment()
        }
    }

    private fun validateConnectionConfig(config: ManagedConnectionConfig) {
        require(config.timeoutMillis > 0L) { "任务超时时间必须大于 0" }
        config.failureFlags.handshakeAttemptsExceeded?.let {
            require(it.maxHandshakeAttempts > 0) { "最大握手次数必须大于 0" }
        }
        config.failureFlags.handshakeTimeout?.let {
            require(it.handshakeStepTimeoutMillis > 0L) { "握手超时时间必须大于 0" }
        }
    }


    private fun TaskLogBatch.toRange() = TaskLogRangeSnapshot(
        taskId = scopeTaskId,
        generation = generation,
        oldestAvailableId = oldestAvailableId,
        latestId = latestId,
        lineCount = lineCount,
    )

    private data class TaskRecord(
        var snapshot: TaskSnapshot,
        val auditDispatcher: SecurityAuditDispatcher? = null,
        var auditNetworks: List<AuditRecord> = emptyList(),
        var auditRevision: Long = 0,
        var runnerThread: Thread? = null,
        var stopRequested: Boolean = false,
    )

    companion object {
        const val NO_TASK_ID = 0L
        private const val STOP_TEST_TAG = "WorldAuditStopTest"
        private val MAC_ADDRESS = Regex("(?i)^[0-9a-f]{2}(?::[0-9a-f]{2}){5}$")
    }
}

internal data class TaskLogRangeSnapshot(
    val taskId: Long,
    val generation: Long,
    val oldestAvailableId: Long,
    val latestId: Long,
    val lineCount: Int,
)
