package io.github.bszapp.wifitoolbox.world

import android.content.Context
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.settings.AuditLogPanelConfig
import io.github.bszapp.wifitoolbox.contract.settings.ISettingsManager
import io.github.bszapp.wifitoolbox.contract.task.*
import io.github.bszapp.wifitoolbox.service.IMainService
import io.github.bszapp.wifitoolbox.task.old.PskSecurityAuditHistoryStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.min

/** 世界漏洞检测模块的旧版任务页面镜像。服务端任务编号在单个模块内递增。 */
internal class WorldAuditTaskController(
    context: Context,
    private val settings: ISettingsManager,
    private val scope: CoroutineScope,
    private val world: String,
    private val module: Long,
    private val service: () -> IMainService?,
    private val reportError: (Throwable) -> Unit,
) : ITaskController, AutoCloseable {
    private val store = PskSecurityAuditHistoryStore(context)
    override val auditHistory = store.state
    private val auditSettings = settings.settings.pskSecurityAudit
    private val logPanelSetting = settings.settings.logPanel
    override val auditConfig = auditSettings.password.value
    override val wpsAuditConfig = auditSettings.wps.value
    override val logPanelConfig = logPanelSetting.value
    private val _state = MutableStateFlow(TaskControllerState())
    override val state = _state.asStateFlow()
    private val auditRevisions = ConcurrentHashMap<Long, Long>()
    private val auditHistoryRevisions = ConcurrentHashMap<Long, Long>()
    private val refresh = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val job: Job

    init {
        scope.launch(Dispatchers.IO) { store.load() }
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { reconcile() }.onFailure { error ->
                    if (error !is CancellationException && service() != null) reportError(error)
                }
                withTimeoutOrNull(500) { refresh.first() }
            }
        }
    }

    fun reset() {
        auditRevisions.clear()
        auditHistoryRevisions.clear()
        _state.value = TaskControllerState()
        refresh.tryEmit(Unit)
    }
    override fun close() { job.cancel() }

    override fun configurePskSecurityAudit(config: PskSecurityAuditConfig) {
        auditSettings.password.set(config)
        state.value.currentTaskId?.let {
            updateTask(it, TaskUpdateRequest(TaskUpdatePayload.PskSecurityAuditConfigure(config)))
        }
    }

    override fun configureWpsSecurityAudit(config: WpsSecurityAuditConfig) {
        auditSettings.wps.set(config)
        state.value.currentTaskId?.let {
            updateTask(it, TaskUpdateRequest(TaskUpdatePayload.WpsSecurityAuditConfigure(config)))
        }
    }

    override fun configureLogPanel(config: AuditLogPanelConfig) = logPanelSetting.set(config)

    override suspend fun runPskSecurityAudit(input: PskSecurityAuditTaskInput,
        dictionary: File, taskCount: Int): Long = withContext(Dispatchers.IO) {
        val remote = requireNotNull(service()) { "服务未连接" }
        var accepted = false
        try {
            store.saveDictionary(input.network.dictionaryId, dictionary)
            val request = TaskStartRequest(TaskRequestPayload.PskSecurityAudit(input))
            val id = PskSecurityAuditDictionaryTransport.open(dictionary).use { descriptor ->
                remote.runWorldAuditPasswords(world, module, request, descriptor, taskCount)
            }
            accepted = true
            refresh.tryEmit(Unit)
            id
        } catch (error: Throwable) {
            if (!accepted) store.discardDictionary(input.network.dictionaryId)
            throw error
        }
    }

    override suspend fun joinPskSecurityAuditPool(input: PskSecurityAuditTaskInput, taskCount: Int): Long =
        withContext(Dispatchers.IO) {
            val request = TaskStartRequest(TaskRequestPayload.PskSecurityAudit(input))
            requireNotNull(service()) { "服务未连接" }
                .joinWorldAuditPasswords(world, module, request, taskCount).also { refresh.tryEmit(Unit) }
        }

    override suspend fun runWpsSecurityAudit(input: WpsSecurityAuditTaskInput): Long =
        startTask(TaskStartRequest.wpsPskSecurityAudit(input.copy(schedulerConfig = auditConfig.value)))

    override suspend fun startTask(request: TaskStartRequest): Long = withContext(Dispatchers.IO) {
        require(request.payload is TaskRequestPayload.WpsSecurityAudit) { "漏洞检测模块只接受PIN检测任务" }
        requireNotNull(service()) { "服务未连接" }
            .runWorldAuditPins(world, module, request).also { refresh.tryEmit(Unit) }
    }

    override fun stopTask(taskId: Long) {
        scope.launch(Dispatchers.IO) {
            runCatching { service()?.stopWorldAuditTask(world, module, taskId) }
                .onFailure(reportError)
            refresh.tryEmit(Unit)
        }
    }

    override fun updateTask(taskId: Long, update: TaskUpdateRequest) {
        scope.launch(Dispatchers.IO) {
            runCatching { service()?.updateWorldAuditTask(world, module, taskId, update) }
                .onFailure(reportError)
            refresh.tryEmit(Unit)
        }
    }

    override fun trackTask(taskId: Long) { refresh.tryEmit(Unit) }
    override fun clearLogs() = Unit

    override fun clearLogPanel(taskId: Long) {
        _state.update { current ->
            val task = current.tasks[taskId] ?: return@update current
            current.copy(tasks = current.tasks + (taskId to task.copy(logPanelMinIndex = task.logs.latestId + 1)))
        }
    }

    override fun deleteAuditHistory(recordId: String) {
        scope.launch(Dispatchers.IO) { runCatching { store.delete(recordId) }.onFailure(reportError) }
    }

    private fun reconcile() {
        val remote = service() ?: run { reset(); return }
        val ids = buildList {
            var offset = 0
            while (true) {
                val page = remote.getWorldAuditTaskIds(world, module, offset)
                addAll(page.toList())
                if (page.isEmpty()) break
                offset += page.size
            }
        }
        val previous = _state.value
        val tasks = linkedMapOf<Long, TrackedTaskState>()
        val changedRecords = linkedSetOf<Long>()
        for (id in ids) {
            val snapshot = remote.getWorldAuditTaskSnapshot(world, module, id)
            val old = previous.tasks[id]
            val expectedRevision = snapshot.auditRevision()
            val records = if (old != null && expectedRevision != null && auditRevisions[id] == expectedRevision) {
                old.auditNetworks
            } else {
                val page = readRecords(remote, id)
                auditRevisions[id] = page.first
                changedRecords += id
                page.second
            }
            val logs = readLogs(remote, id, old?.logs)
            tasks[id] = TrackedTaskState(snapshot, logs, auditNetworks = records,
                logPanelMinIndex = old?.logPanelMinIndex ?: 0L)
        }
        auditRevisions.keys.retainAll(ids.toSet())
        auditHistoryRevisions.keys.retainAll(ids.toSet())
        val current = remote.getWorldAuditCurrentTaskId(world, module).takeIf { it > 0L }
        _state.value = TaskControllerState(currentTaskId = current, tasks = tasks)
        val activeDictionaryIds = tasks.values.asSequence()
            .filter { it.snapshot.state == TaskExecutionState.RUNNING }
            .flatMap { it.auditNetworks.asSequence() }
            .filterIsInstance<AuditRecord.Dictionary>().filter { it.active }
            .map { it.input.dictionaryId }.toSet()
        changedRecords.forEach { id ->
            auditHistoryRevisions[id] = store.merge(
                tasks.getValue(id).auditNetworks,
                auditHistoryRevisions[id] ?: 0L,
                activeDictionaryIds,
            )
        }
    }

    private fun readRecords(remote: IMainService, task: Long): Pair<Long, List<AuditRecord>> {
        val result = arrayListOf<AuditRecord>()
        var revision: Long? = null
        var total: Int
        do {
            val page = PagedDataTransport.decode(
                remote.getWorldAuditRecords(world, module, task, result.size), AuditRecordPage::class.java)
            if (revision != null && revision != page.revision) return readRecords(remote, task)
            revision = page.revision
            total = page.totalCount
            require(page.fromIndex == result.size) { "漏洞检测分页不连续" }
            result.addAll(page.records)
        } while (result.size < total)
        return revision to result
    }

    private fun TaskSnapshot.auditRevision(): Long? = when (val value = progress) {
        is TaskProgress.SecurityAudit -> value.revision
        is TaskProgress.PskSecurityAudit -> value.revision
        is TaskProgress.WpsSecurityAudit -> value.revision
        else -> null
    }

    private fun readLogs(remote: IMainService, task: Long, previous: TaskLogState?): TaskLogState {
        var values = remote.getWorldAuditLogRange(world, module, task)
        require(values.size == 4) { "任务日志范围字段数非法" }
        var oldest = values[1]
        var latest = values[2]
        val local = ArrayList(previous?.entries.orEmpty().filter { it.taskLineId in oldest..latest })
        if (local.firstOrNull()?.taskLineId != oldest) local.clear()
        var from = local.lastOrNull()?.taskLineId?.plus(1) ?: oldest
        while (from <= latest) {
            val batch = TaskLogTransport.decode(remote.getWorldAuditLogs(
                world, module, task, from, min(from + 499, latest)))
            oldest = batch.oldestAvailableId
            latest = batch.latestId
            if (local.firstOrNull()?.taskLineId?.let { it < oldest } == true) local.clear()
            if (batch.entries.isEmpty()) break
            local.addAll(batch.entries)
            from = batch.entries.last().taskLineId + 1
        }
        return TaskLogState(task, values[0], oldest, latest, values[3].toInt(), local)
    }
}
