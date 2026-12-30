package io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*

import android.content.Context
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.settings.AuditLogPanelConfig
import io.github.bszapp.wifitoolbox.contract.settings.ISettingsManager
import io.github.bszapp.wifitoolbox.contract.task.*
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.WorldModuleConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldPatch
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.min

/** 世界安全测试模块的旧版任务页面镜像。服务端任务编号在单个模块内递增。 */
internal class SecurityAuditTaskController(
    context: Context,
    private val settings: ISettingsManager,
    private val scope: CoroutineScope,
    private val module: Long,
    private val controller: IWorldController,
    private val reportError: (Throwable) -> Unit,
) : ISecurityAuditTaskController, AutoCloseable {
    private val store = SecurityAuditHistoryStore(context)
    override val auditHistory = store.state
    private val logPanelSetting = settings.settings.logPanel
    private val pendingConfig = MutableStateFlow<PskSecurityAuditConfig?>(null)
    private val configRequests = MutableSharedFlow<PskSecurityAuditConfig>(extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    override val auditConfig: StateFlow<PskSecurityAuditConfig> = combine(
        controller.snapshot.map { snapshot ->
            snapshot?.modules?.firstOrNull { it.id == module }?.configuration as? PskSecurityAuditConfig
                ?: PskSecurityAuditConfig()
        }.distinctUntilChanged(),
        pendingConfig,
    ) { saved, pending -> pending ?: saved }
        .stateIn(scope, SharingStarted.Eagerly, currentModuleConfig())
    override val wpsAuditConfig: StateFlow<WpsSecurityAuditConfig> = auditConfig
        .map { WpsSecurityAuditConfig().withSharedAuditBehavior(it) }
        .stateIn(scope, SharingStarted.Eagerly, WpsSecurityAuditConfig().withSharedAuditBehavior(auditConfig.value))
    override val logPanelConfig = logPanelSetting.value
    private val _state = MutableStateFlow(SecurityAuditTaskControllerState())
    override val state = _state.asStateFlow()
    private val auditRevisions = ConcurrentHashMap<Long, Long>()
    private val auditHistoryRevisions = ConcurrentHashMap<Long, Long>()
    private val refresh = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val job: Job

    init {
        scope.launch(Dispatchers.IO) { store.load() }
        scope.launch(Dispatchers.IO) {
            configRequests.collect { next ->
                try {
                    val latest = controller.snapshot.value?.modules?.firstOrNull { it.id == module }
                        ?.configuration as? PskSecurityAuditConfig ?: PskSecurityAuditConfig()
                    if (latest != next) {
                        controller.patch(WorldPatch(
                            configureModules = listOf(WorldModuleConfiguration(module, next)),
                        ))
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Throwable) {
                    reportError(error)
                } finally {
                    pendingConfig.update { current -> if (current == next) null else current }
                }
            }
        }
        job = scope.launch(Dispatchers.IO) {
            merge(
                refresh,
                controller.moduleChanges.filter { it.moduleId == module }.map { Unit },
            ).onStart { emit(Unit) }.conflate().collect {
                runCatching { reconcile() }.onFailure { error ->
                    if (error !is CancellationException) reportError(error)
                }
            }
        }
    }

    fun reset() {
        auditRevisions.clear()
        auditHistoryRevisions.clear()
        _state.value = SecurityAuditTaskControllerState()
        refresh.tryEmit(Unit)
    }
    override fun close() { job.cancel() }

    private fun currentModuleConfig(): PskSecurityAuditConfig =
        controller.snapshot.value?.modules?.firstOrNull { it.id == module }
            ?.configuration as? PskSecurityAuditConfig ?: PskSecurityAuditConfig()

    override fun configurePskSecurityAudit(config: PskSecurityAuditConfig) {
        pendingConfig.value = config
        configRequests.tryEmit(config)
    }

    override fun configureWpsSecurityAudit(config: WpsSecurityAuditConfig) {
        // PIN与弱密码共享同一份模块运行配置，不再单独持久化。
        val base = auditConfig.value
        val merged = base.copy(
            macMode = config.macMode,
            macChangeThreshold = config.macChangeThreshold,
            cooldownBaseMillis = config.cooldownBaseMillis,
            connection = base.connection.copy(timeoutMillis = config.attemptTimeoutMillis),
            detailedLogging = config.detailedLogging,
        )
        if (merged != base) configurePskSecurityAudit(merged)
    }

    override fun configureLogPanel(config: AuditLogPanelConfig) = logPanelSetting.set(config)

    override suspend fun runPskSecurityAudit(input: PskSecurityAuditTaskInput,
        dictionary: File, taskCount: Int): Long = withContext(Dispatchers.IO) {
        var accepted = false
        try {
            store.saveDictionary(input.network.dictionaryId, dictionary)
            val request = TaskStartRequest(PskSecurityAuditRequest(input))
            val id = PskSecurityAuditDictionaryTransport.open(dictionary).use { descriptor ->
                PagedDataTransport.decode(
                    controller.transact(
                        module,
                        SecurityAuditRunPasswords(request, taskCount),
                        descriptor,
                    ),
                    SecurityAuditLong::class.java,
                ).value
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
            val request = TaskStartRequest(PskSecurityAuditRequest(input))
            PagedDataTransport.decode(
                controller.transact(module, SecurityAuditJoinPasswords(request, taskCount)),
                SecurityAuditLong::class.java,
            ).value.also { refresh.tryEmit(Unit) }
        }

    override suspend fun runWpsSecurityAudit(input: WpsSecurityAuditTaskInput): Long =
        startWpsSecurityAudit(wpsSecurityAuditStartRequest(input.copy(schedulerConfig = auditConfig.value)))

    private suspend fun startWpsSecurityAudit(request: TaskStartRequest): Long = withContext(Dispatchers.IO) {
        require(request.payload is WpsSecurityAuditRequest) { "安全测试模块只接受PIN检测任务" }
        PagedDataTransport.decode(
            controller.transact(module, SecurityAuditRunPins(request)),
            SecurityAuditLong::class.java,
        ).value.also { refresh.tryEmit(Unit) }
    }

    override fun stopTask(taskId: Long) {
        scope.launch(Dispatchers.IO) {
            Log.d(STOP_TEST_TAG, "ui.stop.send module=$module task=$taskId")
            runCatching {
                val accepted = PagedDataTransport.decode(
                    controller.transact(module, SecurityAuditStopTask(taskId)),
                    SecurityAuditBoolean::class.java,
                ).value
                Log.d(STOP_TEST_TAG, "ui.stop.result module=$module task=$taskId accepted=$accepted")
                check(accepted) { "停止任务失败：任务${taskId}不存在" }
            }
                .onFailure { error ->
                    Log.e(STOP_TEST_TAG, "ui.stop.failure module=$module task=$taskId", error)
                    reportError(error)
                }
            refresh.tryEmit(Unit)
        }
    }

    override fun updateTask(taskId: Long, update: TaskUpdateRequest) {
        scope.launch(Dispatchers.IO) {
            val updateType = update.payload.javaClass.simpleName
            Log.d(STOP_TEST_TAG, "ui.update.send module=$module task=$taskId type=$updateType")
            runCatching {
                val accepted = PagedDataTransport.decode(
                    controller.transact(module, SecurityAuditUpdateTask(taskId, update)),
                    SecurityAuditBoolean::class.java,
                ).value
                Log.d(STOP_TEST_TAG,
                    "ui.update.result module=$module task=$taskId type=$updateType accepted=$accepted")
                check(accepted) { "任务操作失败：任务${taskId}不存在或操作已经无法执行" }
            }
                .onFailure { error ->
                    Log.e(STOP_TEST_TAG,
                        "ui.update.failure module=$module task=$taskId type=$updateType", error)
                    reportError(error)
                }
            refresh.tryEmit(Unit)
        }
    }

    override fun trackTask(taskId: Long) { refresh.tryEmit(Unit) }

    override fun clearLogPanel(taskId: Long) {
        _state.update { current ->
            val task = current.tasks[taskId] ?: return@update current
            current.copy(tasks = current.tasks + (taskId to task.copy(logPanelMinIndex = task.logs.latestId + 1)))
        }
    }

    override fun deleteAuditHistory(recordId: String) {
        scope.launch(Dispatchers.IO) { runCatching { store.delete(recordId) }.onFailure(reportError) }
    }

    private suspend fun reconcile() {
        val ids = buildList {
            var offset = 0
            while (true) {
                val page = PagedDataTransport.decode(
                    controller.transact(module, SecurityAuditReadTaskIds(offset)),
                    SecurityAuditLongs::class.java,
                ).values
                addAll(page.toList())
                if (page.isEmpty()) break
                offset += page.size
            }
        }
        val previous = _state.value
        val tasks = linkedMapOf<Long, SecurityAuditTrackedTask>()
        val changedRecords = linkedSetOf<Long>()
        for (id in ids) {
            val snapshot = PagedDataTransport.decode(
                controller.transact(module, SecurityAuditReadTask(id)),
                TaskSnapshot::class.java,
            )
            val old = previous.tasks[id]
            val expectedRevision = snapshot.auditRevision()
            val records = if (old != null && expectedRevision != null && auditRevisions[id] == expectedRevision) {
                old.records
            } else {
                val page = readRecords(id)
                auditRevisions[id] = page.first
                changedRecords += id
                page.second
            }
            val logs = readLogs(id, old?.logs)
            tasks[id] = SecurityAuditTrackedTask(snapshot, logs, records = records,
                logPanelMinIndex = old?.logPanelMinIndex ?: 0L)
        }
        auditRevisions.keys.retainAll(ids.toSet())
        auditHistoryRevisions.keys.retainAll(ids.toSet())
        val current = PagedDataTransport.decode(
            controller.transact(module, SecurityAuditReadCurrentTask()),
            SecurityAuditLong::class.java,
        ).value.takeIf { it > 0L }
        _state.value = SecurityAuditTaskControllerState(currentTaskId = current, tasks = tasks)
        val activeDictionaryIds = tasks.values.asSequence()
            .filter { it.snapshot.state == TaskExecutionState.RUNNING }
            .flatMap { it.records.asSequence() }
            .filterIsInstance<AuditRecord.Dictionary>().filter { it.active }
            .map { it.input.dictionaryId }.toSet()
        changedRecords.forEach { id ->
            auditHistoryRevisions[id] = store.merge(
                tasks.getValue(id).records,
                auditHistoryRevisions[id] ?: 0L,
                activeDictionaryIds,
            )
        }
    }

    private suspend fun readRecords(task: Long): Pair<Long, List<AuditRecord>> {
        val result = arrayListOf<AuditRecord>()
        var revision: Long? = null
        var total: Int
        do {
            val page = PagedDataTransport.decode(
                controller.transact(module, SecurityAuditReadRecords(task, result.size)),
                AuditRecordPage::class.java,
            )
            if (revision != null && revision != page.revision) return readRecords(task)
            revision = page.revision
            total = page.totalCount
            require(page.fromIndex == result.size) { "安全测试分页不连续" }
            result.addAll(page.records)
        } while (result.size < total)
        return revision to result
    }

    private fun TaskSnapshot.auditRevision(): Long? = when (val value = progress) {
        is SecurityAuditProgress -> value.revision
        is PskSecurityAuditProgress -> value.revision
        is WpsSecurityAuditProgress -> value.revision
        else -> null
    }

    private suspend fun readLogs(task: Long, previous: TaskLogState?): TaskLogState {
        var values = PagedDataTransport.decode(
            controller.transact(module, SecurityAuditReadLogRange(task)),
            SecurityAuditLongs::class.java,
        ).values
        require(values.size == 4) { "任务日志范围字段数非法" }
        var oldest = values[1]
        var latest = values[2]
        val local = ArrayList(previous?.entries.orEmpty().filter { it.taskLineId in oldest..latest })
        if (local.firstOrNull()?.taskLineId != oldest) local.clear()
        var from = local.lastOrNull()?.taskLineId?.plus(1) ?: oldest
        while (from <= latest) {
            val batch = TaskLogTransport.decode(controller.transact(
                module,
                SecurityAuditReadLogs(task, from, min(from + 499, latest)),
            ))
            oldest = batch.oldestAvailableId
            latest = batch.latestId
            if (local.firstOrNull()?.taskLineId?.let { it < oldest } == true) local.clear()
            if (batch.entries.isEmpty()) break
            local.addAll(batch.entries)
            from = batch.entries.last().taskLineId + 1
        }
        return TaskLogState(task, values[0], oldest, latest, values[3].toInt(), local)
    }

    private companion object {
        const val STOP_TEST_TAG = "WorldAuditStopTest"
    }
}
