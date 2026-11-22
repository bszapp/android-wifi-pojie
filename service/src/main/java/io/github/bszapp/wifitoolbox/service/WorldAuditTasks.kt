package io.github.bszapp.wifitoolbox.service

import android.net.wifi.ScanResult
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.task.*
import io.github.bszapp.wifitoolbox.contract.wifilist.createScanResultCompat
import io.github.bszapp.wifitoolbox.contract.world.WorldNetwork
import io.github.bszapp.wifitoolbox.service.task.old.TaskLogRangeSnapshot
import io.github.bszapp.wifitoolbox.service.task.old.TaskManager
import io.github.bszapp.wifitoolbox.service.wifilog.WifiLogAnalyzer

/** 旧版漏洞检测调度器的世界模块宿主；每个漏洞检测模块持有独立任务计数器。 */
internal class WorldAuditTasks(
    private val router: WorldRouter,
    private val managers: WorldSupplicantPool,
    private val terminals: TerminalManager,
    private val androidApi: () -> AndroidApi,
    private val analyzer: WifiLogAnalyzer,
    private val scanResults: (Long) -> List<WorldNetwork>,
    private val log: (Long, Long, String) -> Unit,
    private val reportError: (String, Throwable) -> Unit,
) : AutoCloseable {
    private val lock = Any()
    private val holders = mutableMapOf<Long, Holder>()

    private inner class Holder(val module: Long) {
        val callback = object : ITaskManagerCallback.Stub() {
            override fun onTaskManagerChanged(currentTaskId: Long, changedTaskId: Long) {
                runCatching { router.setLock(router.id, module, currentTaskId > 0L) }
            }
            override fun onTaskLogRangeChanged(taskId: Long, generation: Long,
                oldestAvailableId: Long, latestId: Long, lineCount: Int) = Unit
            override fun onGlobalTaskLogRangeChanged(generation: Long, oldestAvailableId: Long,
                latestId: Long, lineCount: Int) = Unit
        }
        val manager = TaskManager(
            androidApiProvider = { runCatching(androidApi).getOrNull() },
            wifiLogAnalyzer = analyzer,
            terminalManager = terminals,
            normalModeTaskReadyProvider = { routeValid(module) },
            scanResultsProvider = { scanResults(module).map { it.toScanResult() } },
            usbMonitorTaskReadyProvider = { false },
            acquireUsbMonitor = { AutoCloseable {} },
            onSavedWifiNetworksChanged = {},
            onError = { operation, error -> reportError(operation, error) },
            managedInterfacesProvider = { managedInterfaces(module) },
            managedLeaseProvider = { interfaceName -> acquireManaged(module, interfaceName) },
            executionAvailable = { routeValid(module) },
            onLogEntry = { entry -> log(module, entry.taskId, entry.text) },
        ).also { it.registerCallback(callback) }

        fun close() {
            runCatching { manager.unregisterCallback(callback) }
            try { manager.close() } finally {
                runCatching { router.setLock(router.id, module, false) }
            }
        }
    }

    private fun holder(world: String, module: Long): Holder {
        requireNotNull(router.auditRoute(world, module)) { "漏洞检测模块未进入AUDIT配方" }
        return synchronized(lock) { holders.getOrPut(module) { Holder(module) } }
    }

    private fun routeValid(module: Long): Boolean = runCatching {
        router.auditRoute(router.id, module) != null
    }.getOrDefault(false)

    private fun route(module: Long): ManagedRoute =
        requireNotNull(router.auditRoute(router.id, module)) { "漏洞检测模块已退出AUDIT配方" }

    private fun managedInterfaces(module: Long): List<String> {
        val route = runCatching { route(module) }.getOrNull() ?: return emptyList()
        if (route.isSystem) return emptyList()
        return listOfNotNull(route.sourceName)
    }

    private fun acquireManaged(module: Long, interfaceName: String): AutoCloseable {
        val route = route(module)
        check(!route.isSystem) { "系统MANAGED输入不提供独立网卡终端" }
        require(route.sourceName == interfaceName) { "漏洞检测模块的MANAGED线路来源已变更" }
        val lease = managers.acquireManaged(route)
        if (lease.interfaceName != interfaceName) {
            lease.close()
            error("漏洞检测模块的MANAGED输入已变更")
        }
        return lease
    }

    private fun normalize(module: Long, config: PskSecurityAuditConfig): PskSecurityAuditConfig {
        val route = route(module)
        return if (route.isSystem) {
            config.copy(connectionMethod = PskSecurityAuditConnectionMethod.SYSTEM, selectedInterfaces = emptyList())
        } else {
            config.copy(connectionMethod = PskSecurityAuditConnectionMethod.NETWORK_CARD,
                selectedInterfaces = listOf(requireNotNull(route.sourceName) { "MANAGED线路没有声明来源名称" }))
        }
    }

    private fun normalize(module: Long, request: TaskStartRequest): TaskStartRequest = when (val payload = request.payload) {
        is TaskRequestPayload.PskSecurityAudit -> request.copy(payload = TaskRequestPayload.PskSecurityAudit(
            payload.input.copy(config = normalize(module, payload.input.config))))
        is TaskRequestPayload.WpsSecurityAudit -> {
            check(!route(module).isSystem) { "当前MANAGED输入不提供PIN漏洞检测" }
            request.copy(payload = TaskRequestPayload.WpsSecurityAudit(
                payload.input.copy(schedulerConfig = normalize(module, payload.input.schedulerConfig))))
        }
        else -> error("漏洞检测模块只接受弱密码或PIN检测任务")
    }

    private fun normalize(module: Long, update: TaskUpdateRequest): TaskUpdateRequest = when (val payload = update.payload) {
        is TaskUpdatePayload.PskSecurityAuditConfigure ->
            update.copy(payload = TaskUpdatePayload.PskSecurityAuditConfigure(normalize(module, payload.config)))
        else -> update
    }

    private inline fun <T> start(world: String, module: Long, block: (TaskManager) -> T): T {
        val holder = holder(world, module)
        router.setLock(world, module, true)
        return try { block(holder.manager) } catch (error: Throwable) {
            if (holder.manager.currentTaskId() == TaskManager.NO_TASK_ID) {
                runCatching { router.setLock(world, module, false) }
            }
            throw error
        }
    }

    fun runPasswords(world: String, module: Long, request: TaskStartRequest,
        dictionary: ParcelFileDescriptor, count: Int): Long =
        start(world, module) { it.runPskSecurityAuditRecords(normalize(module, request), dictionary, count) }

    fun joinPasswords(world: String, module: Long, request: TaskStartRequest, count: Int): Long {
        val holder = holder(world, module)
        return holder.manager.joinPskSecurityAuditRecords(normalize(module, request), count)
    }

    fun runPins(world: String, module: Long, request: TaskStartRequest): Long =
        start(world, module) { it.start(normalize(module, request)) }

    fun current(world: String, module: Long): Long = holder(world, module).manager.currentTaskId()
    fun taskIds(world: String, module: Long, offset: Int): LongArray = holder(world, module).manager.auditTaskIds(offset)
    fun snapshot(world: String, module: Long, task: Long): TaskSnapshot = holder(world, module).manager.snapshot(task)
    fun records(world: String, module: Long, task: Long, from: Int): AuditRecordPage =
        holder(world, module).manager.auditNetworkPage(task, from)
    fun range(world: String, module: Long, task: Long): TaskLogRangeSnapshot =
        holder(world, module).manager.taskLogRange(task)
    fun logs(world: String, module: Long, task: Long, from: Long, to: Long): TaskLogBatch =
        holder(world, module).manager.taskLogs(task, from, to)
    fun stop(world: String, module: Long, task: Long): Boolean = holder(world, module).manager.stop(task)
    fun update(world: String, module: Long, task: Long, update: TaskUpdateRequest): Boolean =
        holder(world, module).manager.update(task, normalize(module, update))

    fun active(module: Long): Boolean = synchronized(lock) {
        holders[module]?.manager?.currentTaskId() != null &&
            holders[module]?.manager?.currentTaskId() != TaskManager.NO_TASK_ID
    }

    fun stopAll() {
        val active = synchronized(lock) { holders.values.mapNotNull { holder ->
            holder.manager.currentTaskId().takeIf { it != TaskManager.NO_TASK_ID }
                ?.let { holder.manager to it }
        } }
        active.forEach { (manager, task) -> manager.stop(task) }
    }

    fun remove(module: Long) = synchronized(lock) { holders.remove(module) }?.close()

    fun detachInvalid() {
        val closing = synchronized(lock) {
            holders.keys.filterNot(::routeValid).mapNotNull { holders.remove(it) }
        }
        closing.forEach(Holder::close)
    }

    fun activitySummary(): String? = synchronized(lock) {
        holders.entries.filter { it.value.manager.currentTaskId() != TaskManager.NO_TASK_ID }
            .takeIf { it.isNotEmpty() }?.map { it.key }?.sorted()
            ?.joinToString("，") { "漏洞检测（$it）执行中" }
    }

    override fun close() {
        val closing = synchronized(lock) { holders.values.toList().also { holders.clear() } }
        closing.forEach(Holder::close)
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
}
