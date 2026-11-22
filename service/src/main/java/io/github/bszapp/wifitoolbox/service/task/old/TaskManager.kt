package io.github.bszapp.wifitoolbox.service.task.old

import android.os.RemoteCallbackList
import io.github.bszapp.wifitoolbox.contract.task.ConnectWifiTarget
import io.github.bszapp.wifitoolbox.contract.task.ConnectWifiTaskType
import io.github.bszapp.wifitoolbox.contract.task.TaskExecutionState
import io.github.bszapp.wifitoolbox.contract.task.TaskLogBatch
import io.github.bszapp.wifitoolbox.contract.task.TaskLogEntry
import io.github.bszapp.wifitoolbox.contract.task.TaskRequestPayload
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdateRequest
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdatePayload
import io.github.bszapp.wifitoolbox.service.AndroidApi
import io.github.bszapp.wifitoolbox.service.ITaskManagerCallback
import io.github.bszapp.wifitoolbox.service.TerminalManager
import io.github.bszapp.wifitoolbox.service.WirelessInterfaceNetlink
import io.github.bszapp.wifitoolbox.service.wifilog.WifiLogAnalyzer
import io.github.bszapp.wifitoolbox.service.wifilog.decodeHexSsid
import io.github.bszapp.wifitoolbox.contract.task.WpsCapturedNetwork
import io.github.bszapp.wifitoolbox.contract.task.WpsCapturedNetworkPage
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.log.sliceLogRange
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import android.os.ParcelFileDescriptor
import android.net.wifi.ScanResult
import io.github.bszapp.wifitoolbox.contract.wifilist.supportsWps
import io.github.bszapp.wifitoolbox.contract.task.*

internal class TaskManager(
    private val androidApiProvider: () -> AndroidApi?,
    private val wifiLogAnalyzer: WifiLogAnalyzer,
    private val terminalManager: TerminalManager,
    private val normalModeTaskReadyProvider: () -> Boolean,
    private val scanResultsProvider: () -> List<ScanResult>,
    private val usbMonitorTaskReadyProvider: () -> Boolean,
    private val acquireUsbMonitor: () -> AutoCloseable,
    private val onSavedWifiNetworksChanged: () -> Unit,
    private val onError: (operation: String, error: Throwable) -> Unit,
    private val managedInterfacesProvider: () -> List<String> = {
        runCatching { WirelessInterfaceNetlink.managedInterfaceNames() }.getOrElse { emptyList() }
    },
    private val managedLeaseProvider: (String) -> AutoCloseable = { AutoCloseable {} },
    private val executionAvailable: () -> Boolean = { true },
    private val onLogEntry: (TaskLogEntry) -> Unit = {},
) : AutoCloseable {
    private val lock = Any()
    private val records = linkedMapOf<Long, TaskRecord>()
    private val globalLogs = ArrayList<TaskLogEntry>()
    private val callbacks = RemoteCallbackList<ITaskManagerCallback>()
    private val taskExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "service-task-runner").apply { isDaemon = true }
    }
    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "service-task-callback").apply { isDaemon = true }
    }

    private val changedTasks = linkedSetOf<Long>()
    private val changedLogRanges = linkedSetOf<Long>()
    private var globalRangeDirty = false
    private var notificationScheduled = false

    private var nextTaskId = 1L
    private var nextGlobalLogId = 0L
    private var globalLogGeneration = 0L
    private var currentTaskId: Long? = null
    private var closed = false

    fun start(request: TaskStartRequest): Long {
        require(request.payload !is TaskRequestPayload.PskSecurityAudit) { "弱密码检测必须通过字典流接口启动" }
        require(request.payload !is TaskRequestPayload.SecurityAudit) { "请通过具体检测类型提交漏洞检测任务" }
        (request.payload as? TaskRequestPayload.WpsSecurityAudit)?.let { return runPinAudit(it.input) }
        return createTask(request)
    }

    private fun createTask(request: TaskStartRequest): Long {
        validate(request)
        val record = synchronized(lock) {
            check(!closed) { "任务管理器已关闭" }
            check(currentTaskId == null) { "已有任务正在运行：taskId=$currentTaskId" }
            check(nextTaskId < Long.MAX_VALUE) { "任务 ID 已耗尽" }
            val taskId = nextTaskId++
            TaskRecord(
                snapshot = TaskSnapshot(
                    taskId = taskId,
                    request = request,
                    state = TaskExecutionState.RUNNING,
                    progress = null,
                ),
            ).also {
                records[taskId] = it
                currentTaskId = taskId
            }
        }
        broadcastManagerChanged(record.snapshot)
        appendLog(record.snapshot.taskId, "任务已创建：type=${request.payload.javaClass.simpleName}")
        taskExecutor.execute { execute(record.snapshot.taskId) }
        return record.snapshot.taskId
    }

    private fun newAuditDispatcher(config: PskSecurityAuditConfig, pin: WpsSecurityAuditConfig): SecurityAuditDispatcher {
        val api = androidApiProvider() ?: error("AndroidApi尚未初始化")
        return SecurityAuditDispatcher(config, PskSecurityAuditConnectWorker(
            api, wifiLogAnalyzer, terminalManager, managedLeaseProvider,
        ),
            ::managedInterfaces, pin) { target, selected, context, changed ->
            WpsSecurityAuditAttempt(target, selected, terminalManager, api, scanResultsProvider,
                onSavedWifiNetworksChanged, onError, context, changed)
        }
    }

    private fun runPinAudit(input: WpsSecurityAuditTaskInput): Long {
        validateWpsAudit(input)
        validateAuditConfig(input.schedulerConfig)
        require(PagedDataTransport.bytes(input).size <= 64 * 1024) { "PIN检测请求元数据过大" }
        val (parent, created) = synchronized(lock) {
            check(!closed) { "任务管理器已关闭" }
            val current = currentTaskId?.let(records::get)
            check(current == null || current.snapshot.request.payload is TaskRequestPayload.SecurityAudit &&
                current.snapshot.state == TaskExecutionState.RUNNING && !current.stopRequested) { "已有其他任务正在运行或漏洞检测正在结束" }
            val dispatcher = current?.auditDispatcher ?: newAuditDispatcher(input.schedulerConfig, input.config)
            check(dispatcher.isAccepting()) { "漏洞检测正在结束" }
            val isNew = current == null
            val record = current ?: run {
                check(nextTaskId < Long.MAX_VALUE) { "任务ID已耗尽" }
                val id = nextTaskId++
                TaskRecord(TaskSnapshot(id, TaskStartRequest(TaskRequestPayload.SecurityAudit(input.schedulerConfig, input.config)),
                    TaskExecutionState.RUNNING, null), auditDispatcher = dispatcher).also {
                    records[id] = it
                    currentTaskId = id
                }
            }
            check(dispatcher.configure(input.schedulerConfig) && dispatcher.configurePins(input.config) &&
                dispatcher.submitPins(input.targets, TaskContext(record.snapshot.taskId, this))) { "漏洞检测正在结束" }
            if (isNew) taskExecutor.execute { executeAudit(dispatcher, record.snapshot.taskId) }
            record to isNew
        }
        if (created) broadcastManagerChanged(parent.snapshot)
        appendLog(parent.snapshot.taskId, "漏洞检测已加入${input.targets.size}条PIN测试记录", compactAuditEntry = true)
        return parent.snapshot.taskId
    }

    /** 单条内部记录沿用原有事务。 */
    fun runPskSecurityAudit(request: TaskStartRequest, fd: ParcelFileDescriptor): Long =
        runPskSecurityAuditRecords(request, fd, 1)

    /** 一次读取字典，在同一个顶层任务内加入 taskCount 条测试记录。 */
    fun runPskSecurityAuditRecords(request: TaskStartRequest, fd: ParcelFileDescriptor, taskCount: Int): Long {
        require(taskCount in 1..8) { "测试记录数量应为 1～8 条" }
        val input = (request.payload as? TaskRequestPayload.PskSecurityAudit)?.input
            ?: error("弱密码检测请求类型不正确")
        validateAudit(input)
        require(input.network.sharedWithRecordId == null) { "共享候选池不能重复提交字典" }
        require(PagedDataTransport.bytes(request).size <= 64 * 1024) { "弱密码检测请求元数据过大" }
        val passwords = PskSecurityAuditDictionaryTransport.read(fd)
        require(passwords.isNotEmpty()) { "字典为空" }
        val (record, created) = synchronized(lock) {
            check(!closed) { "任务管理器已关闭" }
            val current = currentTaskId?.let(records::get)
            check(current == null || current.snapshot.request.payload is TaskRequestPayload.SecurityAudit &&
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
                TaskRecord(TaskSnapshot(id, TaskStartRequest(TaskRequestPayload.SecurityAudit(input.config, dispatcher.currentPinConfig())),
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
        if (created) broadcastManagerChanged(record.snapshot)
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
        val input = (request.payload as? TaskRequestPayload.PskSecurityAudit)?.input
            ?: error("共享候选池请求类型不正确")
        validateAudit(input)
        val sourceId = input.network.sharedWithRecordId ?: error("未指定共享来源记录")
        require(PagedDataTransport.bytes(request).size <= 64 * 1024) { "共享候选池请求元数据过大" }
        val taskId = synchronized(lock) {
            check(!closed) { "任务管理器已关闭" }
            val parent = currentTaskId?.let(records::get)?.takeIf {
                it.snapshot.request.payload is TaskRequestPayload.SecurityAudit &&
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
            it.snapshot.request.payload is TaskRequestPayload.SecurityAudit ||
                it.snapshot.request.payload is TaskRequestPayload.PskSecurityAudit ||
                it.snapshot.request.payload is TaskRequestPayload.WpsSecurityAudit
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
            if (record?.snapshot?.state != TaskExecutionState.RUNNING) {
                return false
            }
            if (record.auditDispatcher != null && !record.auditDispatcher.stopAll()) return false
            record.stopRequested = true
            record.auditDispatcher to record.runnerThread
        }
        appendLog(taskId, "收到停止任务指令")
        if (target.first == null) target.second?.interrupt()
        return true
    }

    fun update(taskId: Long, update: TaskUpdateRequest): Boolean {
        val task = synchronized(lock) {
            val record = records[taskId] ?: return false
            if (record.snapshot.state == TaskExecutionState.FINISHED &&
                record.snapshot.request.payload is TaskRequestPayload.SecurityAudit) {
                val initial = record.snapshot.request.payload as TaskRequestPayload.SecurityAudit
                val previous = record.snapshot.progress as? TaskProgress.SecurityAudit
                    ?: TaskProgress.SecurityAudit(record.auditRevision, 0, initial.config, initial.pinConfig)
                when (val payload = update.payload) {
                    is TaskUpdatePayload.PskSecurityAuditConfigure -> {
                        updateProgress(taskId, previous.copy(config = payload.config), allowFinished = true)
                        return true
                    }
                    is TaskUpdatePayload.WpsSecurityAuditConfigure -> {
                        updateProgress(taskId, previous.copy(pinConfig = payload.config), allowFinished = true)
                        return true
                    }
                    else -> Unit
                }
            }
            record.auditDispatcher?.let { dispatcher ->
                validateUpdate(record.snapshot, update)
                return when (val payload = update.payload) {
                    is TaskUpdatePayload.WpsSecurityAuditConfigure ->
                        record.snapshot.state == TaskExecutionState.RUNNING && dispatcher.configurePins(payload.config)
                    is TaskUpdatePayload.PskSecurityAuditConfigure ->
                        record.snapshot.state == TaskExecutionState.RUNNING && dispatcher.configure(payload.config)
                    is TaskUpdatePayload.PskSecurityAuditStopRecord -> {
                        val target = record.auditNetworks.firstOrNull { it.id == payload.recordId }
                            ?: error("目标测试记录不存在")
                        // 停止是幂等操作，重复点击或快照延迟不应被报告为顶层任务结束。
                        record.stopRequested || !target.active ||
                            dispatcher.stopRecord(payload.recordId)
                    }
                    is TaskUpdatePayload.PskSecurityAuditStopGroup -> {
                        val members = record.auditNetworks.filterIsInstance<AuditRecord.Dictionary>().filter {
                            it.ssid == payload.ssid && (it.groupId ?: it.id) == payload.groupId
                        }
                        require(members.isNotEmpty()) { "目标网络的候选池不存在" }
                        record.stopRequested || members.none { it.active } ||
                            dispatcher.stopGroup(payload.ssid, payload.groupId)
                    }
                    is TaskUpdatePayload.PskSecurityAuditRemove -> {
                        val members = record.auditNetworks.filterIsInstance<AuditRecord.Dictionary>()
                            .filter { it.ssid == payload.ssid }
                        require(members.isNotEmpty()) { "目标网络的测试记录不存在" }
                        record.stopRequested || members.none { it.active } ||
                            dispatcher.stopNetwork(payload.ssid)
                    }
                    else -> error("弱密码检测不支持此更新")
                }
            }
            if (record.snapshot.state != TaskExecutionState.RUNNING) return false
            validateUpdate(record.snapshot, update)
            if (currentTaskId != taskId) return false
            record.activeTask ?: run {
                record.pendingUpdates.addLast(update)
                return true
            }
        }
        return task.update(update)
    }

    fun currentTaskId(): Long = synchronized(lock) { currentTaskId ?: NO_TASK_ID }

    fun snapshot(taskId: Long): TaskSnapshot = synchronized(lock) {
        records[taskId]?.snapshot ?: throw IllegalArgumentException("任务 $taskId 不存在")
    }

    fun taskLogRange(taskId: Long): TaskLogRangeSnapshot = synchronized(lock) {
        records[taskId]?.rangeLocked() ?: throw IllegalArgumentException("任务 $taskId 不存在")
    }

    fun globalLogRange(): TaskLogRangeSnapshot = synchronized(lock) {
        globalRangeLocked()
    }

    fun taskLogs(taskId: Long, fromIdInclusive: Long, toIdInclusive: Long): TaskLogBatch =
        synchronized(lock) {
            val record = records[taskId] ?: throw IllegalArgumentException("任务 $taskId 不存在")
            val range = record.rangeLocked()
            TaskLogBatch(
                scopeTaskId = taskId,
                generation = range.generation,
                oldestAvailableId = range.oldestAvailableId,
                latestId = range.latestId,
                lineCount = range.lineCount,
                entries = record.logs.sliceLogRange(range.oldestAvailableId, fromIdInclusive, toIdInclusive, 500),
            )
        }

    fun globalLogs(fromIdInclusive: Long, toIdInclusive: Long): TaskLogBatch =
        synchronized(lock) {
            val range = globalRangeLocked()
            TaskLogBatch(
                scopeTaskId = NO_TASK_ID,
                generation = range.generation,
                oldestAvailableId = range.oldestAvailableId,
                latestId = range.latestId,
                lineCount = range.lineCount,
                entries = globalLogs.sliceLogRange(range.oldestAvailableId, fromIdInclusive, toIdInclusive, 500),
            )
        }

    internal fun recordCapturedNetwork(taskId: Long, network: WpsCapturedNetwork) {
        synchronized(lock) {
            val record = records[taskId] ?: error("任务 $taskId 不存在")
            record.capturedNetworks.add(network)
        }
    }

    fun capturedNetworkPage(taskId: Long, fromIndex: Int): WpsCapturedNetworkPage =
        synchronized(lock) {
            val networks = records[taskId]?.capturedNetworks ?: error("任务 $taskId 不存在")
            require(fromIndex in 0..networks.size) { "捕获结果起始下标非法" }
            var end = minOf(fromIndex + 50, networks.size)
            while (true) {
                val page = WpsCapturedNetworkPage(fromIndex, networks.size, networks.subList(fromIndex, end).toList())
                if (PagedDataTransport.bytes(page).size <= PagedDataTransport.MAX_PAGE_BYTES) return@synchronized page
                check(end > fromIndex + 1) { "单条捕获结果超出传输预算" }
                end--
            }
            @Suppress("UNREACHABLE_CODE")
            error("不可达")
        }

    fun clearLogs() {
        val ranges = synchronized(lock) {
            records.values.map { record ->
                record.logs.clear()
                record.logGeneration++
                record.rangeLocked()
            }.also {
                globalLogs.clear()
                globalLogGeneration++
            }
        }
        ranges.forEach(::broadcastTaskLogRange)
        broadcastGlobalLogRange(globalLogRange())
    }

    fun registerCallback(callback: ITaskManagerCallback) {
        callbacks.register(callback)
        val state = synchronized(lock) {
            ManagerCallbackState(
                currentTaskId = currentTaskId ?: NO_TASK_ID,
                changedSnapshot = currentTaskId?.let { records[it]?.snapshot },
                globalRange = globalRangeLocked(),
                currentRange = currentTaskId?.let { records[it]?.rangeLocked() },
            )
        }
        pushManagerChanged(callback, state.changedSnapshot, state.currentTaskId)
        state.currentRange?.let { pushTaskLogRange(callback, it) }
        pushGlobalLogRange(callback, state.globalRange)
    }

    fun unregisterCallback(callback: ITaskManagerCallback) {
        callbacks.unregister(callback)
    }

    internal fun appendLog(taskId: Long, text: String, compactAuditEntry: Boolean = false, auditKind: AuditRecordKind? = null) {
        val written = synchronized(lock) {
            val record = records[taskId] ?: return
            // 在分配日志ID、缓存和广播之前过滤，关闭详细日志时不积累原始输出。
            val detailedLogging = when (val payload = record.snapshot.request.payload) {
                is TaskRequestPayload.SecurityAudit -> {
                    val progress = record.snapshot.progress as? TaskProgress.SecurityAudit
                    val password = record.auditDispatcher?.currentConfig()?.detailedLogging ?: progress?.config?.detailedLogging ?: payload.config.detailedLogging
                    val pin = record.auditDispatcher?.currentPinConfig()?.detailedLogging ?: progress?.pinConfig?.detailedLogging ?: payload.pinConfig.detailedLogging
                    when (auditKind) { AuditRecordKind.DICTIONARY -> password; AuditRecordKind.WPS -> pin; null -> password || pin }
                }
                is TaskRequestPayload.PskSecurityAudit -> record.auditDispatcher?.currentConfig()?.detailedLogging
                    ?: (record.snapshot.progress as? TaskProgress.PskSecurityAudit)?.config?.detailedLogging
                    ?: payload.input.config.detailedLogging
                is TaskRequestPayload.WpsSecurityAudit -> (record.snapshot.progress as? TaskProgress.WpsSecurityAudit)?.config?.detailedLogging
                    ?: payload.input.config.detailedLogging
                else -> true
            }
            if (!detailedLogging && !compactAuditEntry) return
            val entry = TaskLogEntry(
                taskId = taskId,
                taskLineId = record.nextLogId++,
                globalLineId = nextGlobalLogId++,
                timestampMillis = System.currentTimeMillis(),
                text = text,
            )
            record.logs.add(entry)
            globalLogs.add(entry)
            record.logGeneration++
            globalLogGeneration++
            (record.rangeLocked() to globalRangeLocked()) to entry
        }
        val ranges = written.first
        onLogEntry(written.second)
        broadcastTaskLogRange(ranges.first)
        broadcastGlobalLogRange(ranges.second)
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
        broadcastManagerChanged(snapshot)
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
        val windows = (task.snapshot.progress as? TaskProgress.SecurityAudit)?.windows.orEmpty()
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
        callbackExecutor.shutdown()
        callbacks.kill()
    }

    private fun execute(taskId: Long) {
        synchronized(lock) { records[taskId]?.runnerThread = Thread.currentThread() }
        val request = snapshot(taskId).request
        try {
            val androidApi = androidApiProvider()
                ?: throw IllegalStateException("AndroidApi 尚未初始化")
            val task = when (val payload = request.payload) {
                is TaskRequestPayload.SecurityAudit, is TaskRequestPayload.PskSecurityAudit -> error("漏洞检测任务由共享窗口调度器执行")
                TaskRequestPayload.UsbMonitor -> UsbMonitorTask(terminalManager, acquireUsbMonitor)
                is TaskRequestPayload.ConnectWifi -> {
                    createConnectionTask(payload.request, androidApi)
                }
                is TaskRequestPayload.WpsPbc -> WpsPbcTask(
                    input = payload.input,
                    terminalManager = terminalManager,
                    androidApi = androidApi,
                    onSavedWifiNetworksChanged = onSavedWifiNetworksChanged,
                    onError = onError,
                )
                is TaskRequestPayload.WpsSecurityAudit -> error("PIN检测由共享窗口调度器执行")
                is TaskRequestPayload.WpsPin -> {
                    val target = scanResultsProvider().filter {
                        it.SSID == payload.input.ssid && it.supportsWps()
                    }.maxByOrNull { if (it.level == 0) Int.MIN_VALUE else it.level }
                        ?: error("当前扫描结果没有同名且带 WPS 广播的接入点")
                    WpsPinTask(payload.input, target.BSSID, terminalManager, androidApi,
                        onSavedWifiNetworksChanged, onError)
                }
            }
            val pendingUpdates = synchronized(lock) {
                val record = records[taskId] ?: return
                record.activeTask = task
                buildList {
                    while (record.pendingUpdates.isNotEmpty()) {
                        add(record.pendingUpdates.removeFirst())
                    }
                }
            }
            pendingUpdates.forEach { update ->
                check(task.update(update)) { "任务不支持更新 ${update.payload.javaClass.simpleName}" }
            }
            task.run(TaskContext(taskId, this))
        } catch (_: InterruptedException) {
            appendLog(taskId, "任务已停止")
            Thread.interrupted()
        } catch (error: Throwable) {
            appendLog(
                taskId,
                "任务失败：${error.message ?: error.javaClass.name}",
            )
            if (request.payload is TaskRequestPayload.UsbMonitor) onError("电脑控制", error)
        } finally {
            synchronized(lock) { records[taskId]?.runnerThread = null }
            finish(taskId)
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
            record.activeTask = null
            record.pendingUpdates.clear()
            record.snapshot
        }
        broadcastManagerChanged(snapshot)
    }

    private fun validate(request: TaskStartRequest) {
        when (val payload = request.payload) {
            is TaskRequestPayload.SecurityAudit -> error("请通过具体检测类型提交漏洞检测任务")
            is TaskRequestPayload.PskSecurityAudit -> validateAudit(payload.input)
            is TaskRequestPayload.WpsSecurityAudit -> validateWpsAudit(payload.input)
            TaskRequestPayload.UsbMonitor -> {
                require(android.os.Process.myUid() == 0) { "电脑控制需要 Root 工作模式" }
                check(usbMonitorTaskReadyProvider()) { "电脑控制只能在监听模式运行" }
                require(terminalManager.isContainerSystemInstalled()) { "容器系统尚未安装" }
                require(terminalManager.hasRootfsFile("wlantool/usb_monitor.py")) {
                    "容器缺少 usb_monitor.py，请更新容器系统"
                }
            }
            is TaskRequestPayload.ConnectWifi -> {
                val connect = payload.request
                when (val target = connect.input.target) {
                    is ConnectWifiTarget.SavedNetwork -> {
                        require(target.networkId >= 0) { "networkId 必须大于等于 0" }
                    }
                    is ConnectWifiTarget.TemporaryNetwork -> {
                        require(target.ssid.isNotBlank()) { "临时连接的 SSID 不能为空" }
                    }
                    is ConnectWifiTarget.NetworkCard -> {
                        validateNetworkCardEnvironment()
                        require(target.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "SSID 长度应为 1～32 字节" }
                        require(target.passwords.isNotEmpty() && target.passwords.all {
                            it.toByteArray(Charsets.UTF_8).size in 8..63
                        }) { "每行 WPA2 密码需为 8～63 字节" }
                        target.mac?.let { mac ->
                            require(MAC_ADDRESS.matches(mac)) { "MAC 格式非法" }
                            require((mac.substringBefore(':').toInt(16) and 1) == 0 &&
                                mac != "00:00:00:00:00:00") { "MAC 必须为有效单播地址" }
                        }
                    }
                }
                if (connect.input.type == ConnectWifiTaskType.USE_SAVED_NETWORK) {
                    require(connect.input.target is ConnectWifiTarget.SavedNetwork) {
                        "使用已保存的网络连接必须提供 networkId"
                    }
                }
                validateConnectionConfig(connect.config)
            }
            is TaskRequestPayload.WpsPbc -> {
                require(payload.input.interfaceName.matches(Regex("[A-Za-z0-9_.-]{1,15}"))) { "非法网卡名" }
                payload.input.localMac?.let { mac ->
                    require(MAC_ADDRESS.matches(mac)) { "本机MAC格式非法" }
                    require((mac.substringBefore(':').toInt(16) and 1) == 0 && mac != "00:00:00:00:00:00") {
                        "本机MAC必须为有效单播地址"
                    }
                }
                payload.input.targetMac?.let { mac ->
                    require(MAC_ADDRESS.matches(mac)) { "目标设备 MAC 格式非法：$mac" }
                }
                check(normalModeTaskReadyProvider()) {
                    "WPS-PBC 任务只能在普通模式且容器环境已配置时运行"
                }
            }
            is TaskRequestPayload.WpsPin -> {
                require(payload.input.interfaceName.matches(Regex("[A-Za-z0-9_.-]{1,15}"))) { "非法网卡名" }
                require(android.os.Process.myUid() == 0) { "WPS PIN 需要 Root 工作模式" }
                check(normalModeTaskReadyProvider()) { "WPS PIN 只能在普通模式运行" }
                require(payload.input.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "SSID 长度应为 1～32 字节" }
                require(Regex("(?:[0-9]{4}|[0-9]{8})").matches(payload.input.pin)) { "PIN 应为 4 位或 8 位数字" }
                payload.input.localMac?.trim()?.takeIf { it.isNotEmpty() }?.let { mac ->
                    require(MAC_ADDRESS.matches(mac)) { "本机 MAC 格式非法" }
                    require((mac.substringBefore(':').toInt(16) and 1) == 0 && mac != "00:00:00:00:00:00") {
                        "本机 MAC 必须为有效单播地址"
                    }
                }
                require(terminalManager.isContainerSystemInstalled()) { "容器系统尚未安装" }
                require(terminalManager.hasRootfsFile("wlantool/wps.py")) { "容器缺少 wps.py，请更新容器系统" }
            }
        }
    }

    private fun validateUpdate(snapshot: TaskSnapshot, update: TaskUpdateRequest) {
        val request = snapshot.request
        val requestPayload = request.payload
        if (requestPayload is TaskRequestPayload.SecurityAudit) {
            when (val payload = update.payload) {
                is TaskUpdatePayload.PskSecurityAuditConfigure -> {
                    val previous = (snapshot.progress as? TaskProgress.SecurityAudit)?.config ?: requestPayload.config
                    if (payload.config.copy(detailedLogging = previous.detailedLogging) != previous)
                        validateAuditConfig(payload.config)
                }
                is TaskUpdatePayload.WpsSecurityAuditConfigure -> {
                    val previous = (snapshot.progress as? TaskProgress.SecurityAudit)?.pinConfig ?: requestPayload.pinConfig
                    if (payload.config.copy(detailedLogging = previous.detailedLogging) != previous)
                        validateWpsAuditConfig(payload.config)
                }
                is TaskUpdatePayload.PskSecurityAuditStopRecord -> java.util.UUID.fromString(payload.recordId)
                is TaskUpdatePayload.PskSecurityAuditStopGroup -> java.util.UUID.fromString(payload.groupId)
                is TaskUpdatePayload.PskSecurityAuditRemove -> require(payload.ssid.toByteArray(Charsets.UTF_8).size in 1..32)
                else -> error("漏洞检测不支持此更新")
            }
            return
        }
        if (requestPayload is TaskRequestPayload.PskSecurityAudit) {
            when (val payload = update.payload) {
                is TaskUpdatePayload.PskSecurityAuditConfigure -> {
                    val previous = (snapshot.progress as? TaskProgress.PskSecurityAudit)?.config
                        ?: requestPayload.input.config
                    // 展示与日志开关不需要重新检查连接环境。
                    if (payload.config.copy(detailedLogging = previous.detailedLogging) != previous)
                        validateAuditConfig(payload.config)
                }
                is TaskUpdatePayload.PskSecurityAuditStopRecord -> java.util.UUID.fromString(payload.recordId)
                is TaskUpdatePayload.PskSecurityAuditStopGroup -> {
                    java.util.UUID.fromString(payload.groupId)
                    require(payload.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "网络名称长度应为1到32字节" }
                }
                is TaskUpdatePayload.PskSecurityAuditRemove -> {
                    require(payload.mac == null) { "弱密码检测按 SSID 停止" }
                    require(payload.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "SSID 长度应为 1～32 字节" }
                }
                else -> error("弱密码检测不支持此更新")
            }
            return
        }
        if (requestPayload is TaskRequestPayload.WpsSecurityAudit) {
            when (val payload = update.payload) {
                is TaskUpdatePayload.WpsSecurityAuditConfigure -> {
                    val previous = (snapshot.progress as? TaskProgress.WpsSecurityAudit)?.config
                        ?: requestPayload.input.config
                    if (payload.config.copy(detailedLogging = previous.detailedLogging) != previous)
                        validateWpsAuditConfig(payload.config)
                }
                is TaskUpdatePayload.PskSecurityAuditRemove -> validateWpsTarget(WpsSecurityAuditTarget(payload.ssid, payload.mac))
                is TaskUpdatePayload.WpsSecurityAuditAdd -> validateWpsAudit(WpsSecurityAuditTaskInput(
                    (request.payload as TaskRequestPayload.WpsSecurityAudit).input.config, payload.targets))
                else -> error("PIN漏洞检测不支持此更新")
            }
            return
        }
        require(request.payload is TaskRequestPayload.WpsPbc) { "当前任务不支持运行时更新" }
        when (update.payload) {
            is TaskUpdatePayload.WpsPbcContinuousCapture,
            is TaskUpdatePayload.WpsPbcAutoSaveToDevice,
            is TaskUpdatePayload.WpsPbcUseIncompleteProtocol,
            is TaskUpdatePayload.WpsPbcIgnoreRepeatedDevices,
            -> Unit
            else -> error("WPS-PBC 不支持此更新")
        }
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
        validateNetworkCardEnvironment()
        require(config.attemptTimeoutMillis in 1000L..10000L) { "PIN单次尝试时间超出范围" }
        require(android.os.Process.myUid() == 0) { "PIN检测需要Root工作模式" }
        check(normalModeTaskReadyProvider()) { "PIN漏洞检测只能在普通模式且容器环境已配置时运行" }
        require(config.retryCount in 0..6 && config.cooldownBaseMillis in 0..8000) { "重试/冷却配置非法" }
        require(config.macChangeThreshold in 1..5) { "异常时更换的连续重试次数应为 1～5" }
        require(config.maxAttemptsPerNetwork >= 0) { "单网络尝试上限不能为负" }
        require(terminalManager.isContainerSystemInstalled()) { "容器系统尚未安装" }
        require(terminalManager.hasRootfsFile("wlantool/wps.py")) { "容器缺少 wps.py，请更新容器系统" }
        require(terminalManager.rootfsFileContains("wlantool/managed_connect.py", "class WpsPinSession")) {
            "容器系统版本过旧，请更新以支持统一漏洞检测"
        }
        require(terminalManager.hasRootfsFile("bin/pixiewps")) { "容器缺少 pixiewps，请更新容器系统" }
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
        validateConnectionConfig(config.connection)
        if (config.connectionMethod == PskSecurityAuditConnectionMethod.NETWORK_CARD) validateNetworkCardEnvironment()
    }

    /** 可作为普通 Wi-Fi 客户端的网卡；多线程模式下由任务当作可分配的窗口。 */
    private fun managedInterfaces(): List<String> = managedInterfacesProvider()

    private fun validateConnectionConfig(config: ConnectWifiTaskConfig) {
        require(config.timeoutMillis > 0L) { "任务超时时间必须大于 0" }
        config.failureFlags.handshakeAttemptsExceeded?.let {
            require(it.maxHandshakeAttempts > 0) { "最大握手次数必须大于 0" }
        }
        config.failureFlags.handshakeTimeout?.let {
            require(it.handshakeStepTimeoutMillis > 0L) { "握手超时时间必须大于 0" }
        }
    }

    private fun validateNetworkCardEnvironment() {
        require(android.os.Process.myUid() == 0) { "网卡测试需要 Root 工作模式" }
        check(normalModeTaskReadyProvider()) { "网卡测试只能在普通模式且容器环境已配置时运行" }
        require(terminalManager.isContainerSystemInstalled()) { "容器系统尚未安装" }
        require(terminalManager.hasRootfsFile("wlantool/managed_connect.py")) {
            "容器缺少 managed_connect.py，请更新容器系统"
        }
        // 脚本靠 --interface 指定网卡；旧容器不认识这个参数，直接开跑会以参数错误退出。
        require(terminalManager.rootfsFileContains("wlantool/managed_connect.py", "'--interface'")) {
            "容器系统版本过旧，managed_connect.py 尚不支持指定网卡，请更新容器系统"
        }
    }

    private fun createConnectionTask(request: io.github.bszapp.wifitoolbox.contract.task.ConnectWifiTaskRequest,
        androidApi: AndroidApi): ServiceTask {
        val card = request.input.target as? ConnectWifiTarget.NetworkCard
        if (card != null) return NetworkCardConnectTask(card, request.config, terminalManager,
            card.name ?: androidApi.getDeviceName())
        val ssid = when (val target = request.input.target) {
            is ConnectWifiTarget.SavedNetwork -> androidApi.getSavedWifiList().firstOrNull { it.networkId == target.networkId }
                ?.SSID?.removeSurrounding("\"")?.let(::decodeHexSsid)
                ?: error("找不到 networkId=${target.networkId} 的已保存 Wi-Fi 配置")
            is ConnectWifiTarget.TemporaryNetwork -> target.ssid
            is ConnectWifiTarget.NetworkCard -> error("不可达")
        }
        return ConnectWifiTask(request, ssid, androidApi, wifiLogAnalyzer)
    }

    private fun TaskRecord.rangeLocked(): TaskLogRangeSnapshot = TaskLogRangeSnapshot(
        taskId = snapshot.taskId,
        generation = logGeneration,
        oldestAvailableId = logs.firstOrNull()?.taskLineId ?: nextLogId,
        latestId = logs.lastOrNull()?.taskLineId ?: nextLogId - 1L,
        lineCount = logs.size,
    )

    private fun globalRangeLocked(): TaskLogRangeSnapshot = TaskLogRangeSnapshot(
        taskId = NO_TASK_ID,
        generation = globalLogGeneration,
        oldestAvailableId = globalLogs.firstOrNull()?.globalLineId ?: nextGlobalLogId,
        latestId = globalLogs.lastOrNull()?.globalLineId ?: nextGlobalLogId - 1L,
        lineCount = globalLogs.size,
    )

    private fun broadcastManagerChanged(snapshot: TaskSnapshot) {
        synchronized(lock) { changedTasks.add(snapshot.taskId) }
        scheduleNotifications()
    }

    private fun scheduleNotifications() {
        synchronized(lock) {
            if (closed || notificationScheduled) return
            notificationScheduled = true
        }
        callbackExecutor.execute {
            try {
                while (true) {
                    val update = synchronized(lock) {
                        if (changedTasks.isEmpty() && changedLogRanges.isEmpty() && !globalRangeDirty) return@execute
                        Notification(
                            currentTaskId ?: NO_TASK_ID,
                            changedTasks.mapNotNull { records[it]?.snapshot },
                            changedLogRanges.mapNotNull { records[it]?.rangeLocked() },
                            if (globalRangeDirty) globalRangeLocked() else null,
                        ).also { changedTasks.clear(); changedLogRanges.clear(); globalRangeDirty = false }
                    }
                    forEachCallback { cb ->
                        update.snapshots.forEach { pushManagerChanged(cb, it, update.currentTaskId) }
                        update.ranges.forEach { pushTaskLogRange(cb, it) }
                        update.globalRange?.let { pushGlobalLogRange(cb, it) }
                    }
                }
            } finally {
                val pending = synchronized(lock) {
                    notificationScheduled = false
                    changedTasks.isNotEmpty() || changedLogRanges.isNotEmpty() || globalRangeDirty
                }
                if (pending) scheduleNotifications()
            }
        }
    }

    private data class Notification(
        val currentTaskId: Long,
        val snapshots: List<TaskSnapshot>,
        val ranges: List<TaskLogRangeSnapshot>,
        val globalRange: TaskLogRangeSnapshot?,
    )

    private fun pushManagerChanged(
        callback: ITaskManagerCallback,
        snapshot: TaskSnapshot?,
        currentTaskId: Long,
    ) {
        runCatching {
            callback.onTaskManagerChanged(
                currentTaskId,
                snapshot?.taskId ?: NO_TASK_ID,
            )
        }.onFailure { callbacks.unregister(callback) }
    }

    private fun broadcastTaskLogRange(range: TaskLogRangeSnapshot) {
        synchronized(lock) { changedLogRanges.add(range.taskId) }
        scheduleNotifications()
    }

    private fun pushTaskLogRange(
        callback: ITaskManagerCallback,
        range: TaskLogRangeSnapshot,
    ) {
        runCatching {
            callback.onTaskLogRangeChanged(
                range.taskId,
                range.generation,
                range.oldestAvailableId,
                range.latestId,
                range.lineCount,
            )
        }.onFailure { callbacks.unregister(callback) }
    }

    private fun broadcastGlobalLogRange(range: TaskLogRangeSnapshot) {
        synchronized(lock) { globalRangeDirty = true }
        scheduleNotifications()
    }

    private fun pushGlobalLogRange(
        callback: ITaskManagerCallback,
        range: TaskLogRangeSnapshot,
    ) {
        runCatching {
            callback.onGlobalTaskLogRangeChanged(
                range.generation,
                range.oldestAvailableId,
                range.latestId,
                range.lineCount,
            )
        }.onFailure { callbacks.unregister(callback) }
    }

    private inline fun forEachCallback(block: (ITaskManagerCallback) -> Unit) {
        val count = callbacks.beginBroadcast()
        try {
            for (index in 0 until count) block(callbacks.getBroadcastItem(index))
        } finally {
            callbacks.finishBroadcast()
        }
    }

    private data class TaskRecord(
        var snapshot: TaskSnapshot,
        val logs: ArrayList<TaskLogEntry> = ArrayList(),
        val capturedNetworks: ArrayList<WpsCapturedNetwork> = ArrayList(),
        val auditDispatcher: SecurityAuditDispatcher? = null,
        var auditNetworks: List<AuditRecord> = emptyList(),
        var auditRevision: Long = 0,
        var nextLogId: Long = 0L,
        var logGeneration: Long = 0L,
        var runnerThread: Thread? = null,
        var stopRequested: Boolean = false,
        var activeTask: ServiceTask? = null,
        val pendingUpdates: ArrayDeque<TaskUpdateRequest> = ArrayDeque(),
    )

    private data class ManagerCallbackState(
        val currentTaskId: Long,
        val changedSnapshot: TaskSnapshot?,
        val globalRange: TaskLogRangeSnapshot,
        val currentRange: TaskLogRangeSnapshot?,
    )

    companion object {
        const val NO_TASK_ID = 0L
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
