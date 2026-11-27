package io.github.bszapp.wifitoolbox.service

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiRequest
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiResponse
import io.github.bszapp.wifitoolbox.contract.container.ContainerOperationRequest
import io.github.bszapp.wifitoolbox.contract.container.ContainerState
import io.github.bszapp.wifitoolbox.contract.log.ServiceLogTransport
import io.github.bszapp.wifitoolbox.contract.startup.StartupInfo
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalLogTransport
import io.github.bszapp.wifitoolbox.contract.task.TaskLogTransport
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdateRequest
import io.github.bszapp.wifitoolbox.service.container.ContainerSystemManager
import io.github.bszapp.wifitoolbox.service.container.ContainerMountManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@Keep
open class MainService(
    private val serviceContext: Context? = null,
) : IMainService.Stub() {

    private val serviceLogRecorder = ServiceLogRecorders.service
    private val systemWifiLogRecorder = ServiceLogRecorders.systemWifi

    init {
        installCrashReporter(serviceContext?.let {
            File(it.cacheDir, SERVICE_CRASH_REPORT_BASE_NAME).absolutePath
        }) { zip ->
            writeLogcatEntry(zip, "日志.log", serviceLogRecorder)
            writeLogcatEntry(zip, "系统wifi日志.log", systemWifiLogRecorder)
        }
        ServiceLogRecorders.start()
    }

    constructor(startupInfo: StartupInfo) : this(serviceContext = null) {
        installCrashReporter(startupInfo.serviceCrashReportPath)
        Log.d(TAG, "使用启动参数初始化服务")
        initializeFromStartupInfo(startupInfo)
    }

    private val initializer = ServiceInitializer(serviceContext)

    private val wifiQrCameraDelegate = lazy { io.github.bszapp.wifitoolbox.service.camera.WifiQrCameraManager() }
    private val wifiQrCamera by wifiQrCameraDelegate

    private val worldLogs = WorldActivityLog()

    private val communication = ServiceCommunication(
        startupInfoProvider = { initializer.requireStartupInfo() },
        serviceBinderProvider = { this.asBinder() },
    )

    init {
        serviceLogRecorder.setOnVisibleRangeChanged(
            communication::broadcastServiceLogRangeChanged,
        )
        systemWifiLogRecorder.setOnVisibleRangeChanged(
            communication::broadcastSystemWifiLogRangeChanged,
        )
    }

    private val containerMounts: ContainerMountManager = ContainerMountManager(
        isContainerInstalled = { terminalManager.isContainerSystemInstalled() },
        startMountProcess = { terminalManager.startContainerMountProcess() },
        beforeUnmount = { mountPid -> terminalManager.stopChrootTerminals(mountPid) },
        onError = { error -> communication.broadcastServiceError(
            source = "Service.ContainerMountManager", operation = "容器挂载", error = error,
        ) },
    )

    private val terminalManager: TerminalManager = TerminalManager(
        containerMounts = containerMounts,
        trustedUidProvider = { initializer.requireStartupInfo().trustedUid },
        androidApiProvider = { initializer.androidApi },
        onAliveTerminalsChanged = communication::broadcastAliveTerminalsChanged,
        onTerminalLogRangeChanged = communication::broadcastTerminalLogRangeChanged,
    )

    private val hybridWifiScanner = HybridWifiScanner(
        terminalManager = terminalManager,
    )

    private val world = WorldRuntime(
        log = worldLogs::append,
        systemLogs = systemWifiLogRecorder,
        androidApi = { requireNotNull(initializer.androidApi) { "Android网络服务未就绪" } },
        hybridScanner = hybridWifiScanner,
        terminals = terminalManager,
        reportError = { operation, error ->
            communication.broadcastServiceError("Service.World", operation, error)
        },
    )

    private val wifiModeCommands = WifiModeCommandManager(
        terminals = terminalManager,
        publish = communication::broadcastWifiModeState,
        reportError = { operation, error ->
            communication.broadcastServiceError("Service.WifiMode", operation, error)
        },
    )

    private val containerSystemManager: ContainerSystemManager = ContainerSystemManager(
        trustedUid = { initializer.requireStartupInfo().trustedUid },
        terminalBinaryProvider = terminalManager::resolveTerminalBinaryForContainerManager,
        mounts = containerMounts,
        beforeDelete = { world.setContainerAvailable(false) },
        afterOperation = { world.setContainerAvailable(true) },
        onError = { operation, error ->
            communication.broadcastServiceError(
                source = "Service.ContainerSystemManager",
                operation = operation,
                error = error,
            )
        },
    )

    private val serviceNotifications: ServiceNotificationManager = ServiceNotificationManager(
        hashcatTaskCountProvider = { hashcatManager.activeCount() },
        worldActivity = world::activitySummary,
        appUserIdProvider = { initializer.requireStartupInfo().trustedUid / 100_000 },
        onError = { operation, error ->
            communication.broadcastServiceError(
                source = "Service.Notification",
                operation = operation,
                error = error,
            )
        },
    )

    private val hashcatManager: io.github.bszapp.wifitoolbox.service.hashcat.HashcatManager = io.github.bszapp.wifitoolbox.service.hashcat.HashcatManager(
        onError = { operation, error -> communication.broadcastServiceError("Service.Hashcat", operation, error) },
        onActivityChanged = { serviceNotifications.refresh() },
    )

    init {
        installCrashReporter(serviceContext?.let {
            File(it.cacheDir, SERVICE_CRASH_REPORT_BASE_NAME).absolutePath
        })
    }

    private fun installCrashReporter(
        path: String?,
        logsWriter: (ZipOutputStream) -> Unit = ::writeCrashLogs,
    ) {
        ServiceCrashReporter.install(path, logsWriter)
    }

    private fun writeCrashLogs(zip: ZipOutputStream) {
        writeLogcatEntry(zip, "日志.log", serviceLogRecorder)
        writeLogcatEntry(zip, "系统wifi日志.log", systemWifiLogRecorder)

        zip.writeEntry("任务日志.log") {
            val range = worldLogs.range(0)
            var from = range.oldestAvailableId
            while (from <= range.latestId) {
                val batch = worldLogs.batch(0, from, minOf(from + LOG_BATCH_SIZE - 1L, range.latestId))
                if (batch.entries.isEmpty()) break
                batch.entries.forEach { entry ->
                    val timestamp = TASK_LOG_TIME_FORMAT.get().format(Date(entry.timestampMillis))
                    emit("$timestamp [任务 #${entry.taskId}] ${entry.text}")
                }
                from = batch.entries.last().globalLineId + 1L
            }
        }

        terminalManager.terminalSnapshots().forEach { range ->
            zip.writeEntry("终端${range.terminalId}.log") {
                var from = range.oldestAvailableId
                while (from <= range.latestId) {
                    val batch = terminalManager.getLogs(
                        range.terminalId,
                        from,
                        minOf(from + LOG_BATCH_SIZE - 1L, range.latestId),
                    )
                    if (batch.entries.isEmpty()) break
                    batch.entries.forEach { entry -> emit(entry.text) }
                    from = batch.entries.last().id + 1L
                }
            }
        }
    }

    private fun writeLogcatEntry(zip: ZipOutputStream, name: String, recorder: LogcatRecorder) {
        val (oldest, latest) = recorder.visibleRange()
        zip.writeEntry(name) {
            var from = oldest
            while (from <= latest) {
                val batch = recorder.getRange(from, minOf(from + LOG_BATCH_SIZE - 1L, latest))
                if (batch.entries.isEmpty()) break
                batch.entries.forEach { entry -> emit(entry.rawLine) }
                from = batch.entries.last().id + 1L
            }
        }
    }

    private fun ZipOutputStream.writeEntry(name: String, content: CrashZipEntryWriter.() -> Unit) {
        putNextEntry(ZipEntry(name))
        try {
            CrashZipEntryWriter(this).content()
        } finally {
            closeEntry()
        }
    }

    private class CrashZipEntryWriter(private val zip: ZipOutputStream) {
        fun emit(line: String) {
            zip.write(line.toByteArray(Charsets.UTF_8))
            zip.write('\n'.code)
        }
    }

    override fun initializeStartupInfo(startupInfo: StartupInfo) {
        communication.enforceStartupInitializer(startupInfo)
        installCrashReporter(startupInfo.serviceCrashReportPath)
        Log.d(TAG, "应用补充启动参数")
        initializeFromStartupInfo(startupInfo)
    }

    private fun initializeFromStartupInfo(startupInfo: StartupInfo): StartupInfo {
        val completed = initializer.initialize(startupInfo)
        val containerEnvironment = initializer.requireContainerEnvironment()
        terminalManager.initialize(containerEnvironment.appDataPath)
        containerSystemManager.initialize(containerEnvironment)
        serviceNotifications.start()
        world.start()
        communication.startBinderPublisher()
        return completed
    }

    override fun connect(): Boolean = communication.connect()

    override fun isAlive(): Boolean = communication.isAlive()

    override fun getRearCameraConfiguration(): IntArray = communication.callFromApp { wifiQrCamera.configuration() }

    override fun startCameraPreview(id: String, preview: android.view.Surface, analysis: android.view.Surface, callback: ICameraPreviewCallback) =
        communication.callFromApp { wifiQrCamera.start(id, preview, analysis, callback) }

    override fun stopCameraPreview(id: String) = communication.callFromApp { wifiQrCamera.stop(id) }

    override fun getStartupInfo(): StartupInfo = communication.callFromApp {
        initializer.requireStartupInfo()
    }

    override fun getContainerState(): ContainerState = communication.callFromApp { containerSystemManager.state() }

    override fun getContainerVersionCode(): Long = communication.callFromApp { containerSystemManager.versionCode() }

    override fun interruptContainerOperation(operationId: Long) = communication.callFromApp {
        containerSystemManager.interrupt(operationId)
    }

    override fun executeContainerOperation(
        request: ContainerOperationRequest,
        archive: ParcelFileDescriptor?,
    ): Boolean = communication.callFromApp {
        try { containerSystemManager.start(request, archive) }
        finally { archive?.close() }
    }

    override fun registerContainerSystemCallback(cb: IContainerSystemCallback) = communication.callFromApp {
        containerSystemManager.register(cb)
    }

    override fun unregisterContainerSystemCallback(cb: IContainerSystemCallback) = communication.callFromApp {
        containerSystemManager.unregister(cb)
    }

    override fun executeAndroidApi(request: AndroidApiRequest): AndroidApiResponse =
        communication.callFromApp {
            runCatching {
                initializer.androidApi
                    ?.execute(request)
                    ?: AndroidApiResponse.failure(
                        IllegalStateException("AndroidApi 尚未初始化"),
                    )
            }.getOrElse(AndroidApiResponse::failure)
        }

    override fun getServiceLogRange(): LongArray = communication.callFromApp {
        serviceLogRecorder.visibleRange().let { longArrayOf(it.first, it.second) }
    }

    override fun getSystemWifiLogRange(): LongArray = communication.callFromApp {
        systemWifiLogRecorder.visibleRange().let { longArrayOf(it.first, it.second) }
    }

    override fun getServiceLogs(
        fromIdInclusive: Long,
        toIdInclusive: Long,
    ): ParcelFileDescriptor = communication.callFromApp {
        require(fromIdInclusive >= 0L) { "日志起始 ID 必须大于等于 0" }
        require(toIdInclusive >= fromIdInclusive) { "日志结束 ID 不能小于起始 ID" }
        ServiceLogTransport.encode(
            serviceLogRecorder.getRange(fromIdInclusive, toIdInclusive),
        )
    }

    override fun clearServiceLogs() = communication.callFromApp {
        serviceLogRecorder.clear()
    }

    override fun getSystemWifiLogs(
        fromIdInclusive: Long,
        toIdInclusive: Long,
    ): ParcelFileDescriptor = communication.callFromApp {
        require(fromIdInclusive >= 0L) { "系统wifi日志起始 ID 必须大于等于 0" }
        require(toIdInclusive >= fromIdInclusive) { "系统wifi日志结束 ID 不能小于起始 ID" }
        ServiceLogTransport.encode(
            systemWifiLogRecorder.getRange(fromIdInclusive, toIdInclusive),
        )
    }

    override fun clearSystemWifiLogs() = communication.callFromApp {
        systemWifiLogRecorder.clear()
    }

    override fun registerServiceLogCallback(cb: IServiceLogCallback) {
        communication.registerServiceLogCallback(cb)
        serviceLogRecorder.visibleRange().let { range ->
            communication.pushServiceLogRangeChanged(cb, range.first, range.second)
        }
        systemWifiLogRecorder.visibleRange().let { range ->
            communication.pushSystemWifiLogRangeChanged(cb, range.first, range.second)
        }
    }

    override fun unregisterServiceLogCallback(cb: IServiceLogCallback) {
        communication.unregisterServiceLogCallback(cb)
    }

    private fun archived(): Nothing = communication.callFromApp { error("旧版功能已归档") }

    override fun refreshSavedWifiNetworks(): Unit = archived()
    override fun saveWifiNetwork(ssid: String, password: String): Int = communication.callFromApp {
        requireNotNull(initializer.androidApi).saveWifiNetwork(ssid, password)
    }
    override fun startWifiScan(): Boolean = archived()
    override fun setWifiMode(source: Int): Unit = communication.callFromApp {
        wifiModeCommands.setMode(
            io.github.bszapp.wifitoolbox.contract.wifilist.WifiMode.fromWireValue(source),
        )
    }
    override fun setWifiListDataSource(source: Int): Unit = archived()
    override fun toggleSmartInterfaces(): Unit = archived()
    override fun setMonitorCapture(enabled: Boolean, frequencyMhz: Int, hopping: Boolean): Unit = archived()
    override fun setMonitorFrequency(frequencyMhz: Int, hopping: Boolean): Unit = archived()
    override fun clearMonitorCapture(handshakesOnly: Boolean): Unit = archived()
    override fun interruptWifiModeSwitch(operationId: Long): Unit = communication.callFromApp {
        wifiModeCommands.interrupt(operationId)
    }
    override fun interruptMonitorClear(operationId: Long): Unit = archived()
    override fun enterMonitorMode(command: String): Unit = communication.callFromApp {
        wifiModeCommands.enterMonitor(command)
    }
    override fun getMonitorChanges(sessionGeneration: Long, afterRevision: Long): ParcelFileDescriptor = archived()
    override fun getMonitorCommunicationRange(): ParcelFileDescriptor = archived()
    override fun getMonitorCommunicationRecords(sessionGeneration: Long, ranges: LongArray, keyword: String): ParcelFileDescriptor = archived()
    override fun searchMonitorCommunications(sessionGeneration: Long, keyword: String, afterId: Long, throughId: Long): ParcelFileDescriptor = archived()
    override fun getMonitorCommunicationDetail(sessionGeneration: Long, bssid: String, deviceMac: String, recordId: String, cursor: Long, channel: String): ParcelFileDescriptor = archived()
    override fun exportMonitorPcap(
        requestId: String,
        mode: String,
        bssid: String,
        deviceMac: String,
        subtypeIds: Array<out String>,
    ): Unit = archived()
    override fun releaseMonitorPcapExport(path: String): Unit = archived()
    override fun exportMonitorHandshakePcap(
        requestId: String,
        bssid: String,
        deviceMac: String,
        handshakeId: String,
    ): Unit = archived()
    override fun exportMonitorDisconnectionPcap(
        requestId: String,
        bssid: String,
        deviceMac: String,
        disconnectionId: String,
    ): Unit = archived()

    override fun getAliveTerminalIds(): LongArray = communication.callFromApp {
        terminalManager.aliveSnapshot().terminalIds
    }

    override fun getAliveTerminalGeneration(): Long = communication.callFromApp {
        terminalManager.aliveSnapshot().generation
    }

    override fun getTerminalLogRange(terminalId: Long): LongArray = communication.callFromApp {
        terminalManager.getLogRange(terminalId).let { range ->
            longArrayOf(
                range.generation,
                range.oldestAvailableId,
                range.latestId,
                range.lineCount.toLong(),
            )
        }
    }

    override fun getTerminalInputPrompt(terminalId: Long): String? = communication.callFromApp {
        terminalManager.getInputPrompt(terminalId)
    }

    override fun getTerminalLogs(
        terminalId: Long,
        fromIdInclusive: Long,
        toIdInclusive: Long,
    ): ParcelFileDescriptor = communication.callFromApp {
        require(fromIdInclusive >= 0L) { "终端日志起始 ID 必须大于等于 0" }
        require(toIdInclusive >= fromIdInclusive) { "终端日志结束 ID 不能小于起始 ID" }
        TerminalLogTransport.encode(
            terminalManager.getLogs(terminalId, fromIdInclusive, toIdInclusive),
        )
    }

    override fun createServiceTerminal() = communication.callFromApp {
        terminalManager.createChrootTerminal()
        Unit
    }

    override fun clearTerminalLogs(terminalId: Long) = communication.callFromApp {
        terminalManager.clearLogs(terminalId)
    }

    override fun sendTerminalInput(
        terminalId: Long,
        text: String,
    ) = communication.callFromApp {
        terminalManager.writeInput(terminalId, text)
    }

    override fun stopTerminal(terminalId: Long) = communication.callFromApp {
        terminalManager.stopTerminal(terminalId)
    }

    override fun registerTerminalManagerCallback(cb: ITerminalManagerCallback) {
        communication.registerTerminalManagerCallback(cb)
        communication.pushAliveTerminalsChanged(cb, terminalManager.aliveSnapshot())
        terminalManager.terminalSnapshots().forEach { range ->
            communication.pushTerminalLogRangeChanged(cb, range)
        }
    }

    override fun unregisterTerminalManagerCallback(cb: ITerminalManagerCallback) {
        communication.unregisterTerminalManagerCallback(cb)
    }

    override fun getWorldSnapshot(knownWorld: String, revision: Long): ParcelFileDescriptor? =
        communication.callFromApp {
            val current = world.snapshot()
            if (current.worldId == knownWorld && current.revision == revision) null
            else io.github.bszapp.wifitoolbox.contract.world.WorldTransport.graph(current)
        }

    override fun editWorld(world: String, operation: Int, first: Long, firstPort: Int, second: Long, secondPort: Int) =
        communication.callFromApp { this.world.edit(world, operation, first, firstPort, second, secondPort) }

    override fun worldAction(world: String, module: Long, action: Int, argument: String, value: String) =
        communication.callFromApp {
            val command = requireNotNull(WorldAction.entries.getOrNull(action)) { "未知的模块操作" }
            this.world.action(world, module, command, argument, value)
        }

    override fun startWorldConnection(world: String, module: Long, request: io.github.bszapp.wifitoolbox.contract.world.WorldConnectionStart) =
        communication.callFromApp { this.world.startConnection(world, module, request) }

    override fun startWorldWps(world: String, module: Long, request: io.github.bszapp.wifitoolbox.contract.world.WorldWpsStart) =
        communication.callFromApp { this.world.startWps(world, module, request) }

    override fun runWorldAuditPasswords(world: String, module: Long, request: TaskStartRequest,
        dictionary: ParcelFileDescriptor, taskCount: Int): Long = communication.callFromApp {
        dictionary.use { this.world.runAuditPasswords(world, module, request, it, taskCount) }
    }

    override fun joinWorldAuditPasswords(world: String, module: Long, request: TaskStartRequest,
        taskCount: Int): Long = communication.callFromApp {
        this.world.joinAuditPasswords(world, module, request, taskCount)
    }

    override fun runWorldAuditPins(world: String, module: Long, request: TaskStartRequest): Long =
        communication.callFromApp { this.world.runAuditPins(world, module, request) }

    override fun getWorldAuditCurrentTaskId(world: String, module: Long): Long =
        communication.callFromApp { this.world.auditCurrent(world, module) }

    override fun getWorldAuditTaskIds(world: String, module: Long, offset: Int): LongArray =
        communication.callFromApp { this.world.auditTaskIds(world, module, offset) }

    override fun getWorldAuditTaskSnapshot(world: String, module: Long, task: Long): TaskSnapshot =
        communication.callFromApp { this.world.auditSnapshot(world, module, task) }

    override fun getWorldAuditRecords(world: String, module: Long, task: Long, fromIndex: Int): ParcelFileDescriptor =
        communication.callFromApp { PagedDataTransport.encode(this.world.auditRecords(world, module, task, fromIndex)) }

    override fun getWorldAuditLogRange(world: String, module: Long, task: Long): LongArray =
        communication.callFromApp { this.world.auditRange(world, module, task).let {
            longArrayOf(it.generation, it.oldestAvailableId, it.latestId, it.lineCount.toLong())
        } }

    override fun getWorldAuditLogs(world: String, module: Long, task: Long,
        fromIdInclusive: Long, toIdInclusive: Long): ParcelFileDescriptor = communication.callFromApp {
        TaskLogTransport.encode(this.world.auditLogs(world, module, task, fromIdInclusive, toIdInclusive))
    }

    override fun stopWorldAuditTask(world: String, module: Long, task: Long): Boolean =
        communication.callFromApp { this.world.stopAudit(world, module, task) }

    override fun updateWorldAuditTask(world: String, module: Long, task: Long,
        update: TaskUpdateRequest): Boolean = communication.callFromApp {
        this.world.updateAudit(world, module, task, update)
    }

    override fun getWorldTasks(world: String, module: Long): ParcelFileDescriptor =
        communication.callFromApp { PagedDataTransport.encode(this.world.moduleTasks(world, module)) }

    override fun getWorldTask(world: String, module: Long, task: Long): ParcelFileDescriptor =
        communication.callFromApp { PagedDataTransport.encode(this.world.moduleTask(world, module, task)) }

    override fun stopWorldTask(world: String, module: Long, task: Long) =
        communication.callFromApp { this.world.stopTask(world, module, task) }

    override fun getWorldScan(world: String, module: Long): ParcelFileDescriptor =
        communication.callFromApp { PagedDataTransport.encode(this.world.scanState(world, module)) }

    override fun getWorldManagedInputs(world: String, module: Long): ParcelFileDescriptor =
        communication.callFromApp { PagedDataTransport.encodeList(this.world.managedInputStates(world, module)) }

    override fun requestWorldScan(world: String, module: Long): String? =
        communication.callFromApp { this.world.requestScan(world, module) }

    override fun getWorldCapture(world: String, module: Long): ParcelFileDescriptor =
        communication.callFromApp { PagedDataTransport.encode(this.world.captureState(world, module)) }

    override fun getWorldCaptureNonHandshakeBytes(world: String, module: Long): Long =
        communication.callFromApp { this.world.captureNonHandshakeBytes(world, module) }

    override fun getWorldCaptureChanges(world: String, module: Long, session: Long, revision: Long) =
        communication.callFromApp { PagedDataTransport.encode(this.world.captureChanges(world, module, session, revision)) }

    override fun getWorldCaptureRecords(world: String, module: Long, session: Long, ranges: LongArray, filter: String) =
        communication.callFromApp { PagedDataTransport.encode(this.world.captureRecords(world, module, session, ranges, filter)) }

    override fun getWorldRecordUpdates(world: String, module: Long, after: Long) =
        communication.callFromApp { PagedDataTransport.encode(this.world.updates(world, module, after)) }

    override fun searchWorldRecords(world: String, module: Long, session: Long, keyword: String, after: Long, through: Long) =
        communication.callFromApp { PagedDataTransport.encode(this.world.search(world, module, session, keyword, after, through)) }

    override fun getWorldCaptureDetail(
        world: String, module: Long, session: Long, bssid: String, mac: String, record: String, cursor: Long, channel: String,
    ) = communication.callFromApp {
        PagedDataTransport.encode(this.world.captureDetail(world, module, session, bssid, mac, record, cursor, channel))
    }

    override fun exportWorldCaptureRecord(world: String, module: Long, bssid: String, device: String, handshake: String, disconnection: String, subtypes: Array<String>) =
        communication.callFromApp { this.world.exportCaptureRecord(world, module, bssid, device, handshake, disconnection, subtypes) }

    override fun exportWorldCapture(world: String, module: Long): ParcelFileDescriptor =
        communication.callFromApp { this.world.exportCapture(world, module) }

    override fun startTask(request: TaskStartRequest): Long =
        archived()

    override fun runPskSecurityAudit(request: TaskStartRequest, dictionary: ParcelFileDescriptor): Long =
        communication.callFromApp { dictionary.use { error("旧版功能已归档") } }

    override fun joinPskSecurityAuditPool(request: TaskStartRequest): Long =
        archived()

    override fun runPskSecurityAuditGroup(request: TaskStartRequest, dictionary: ParcelFileDescriptor, taskCount: Int): LongArray =
        communication.callFromApp { dictionary.use { error("旧版功能已归档") } }

    override fun joinPskSecurityAuditPoolGroup(request: TaskStartRequest, taskCount: Int): LongArray =
        archived()

    override fun runPskSecurityAuditRecords(request: TaskStartRequest, dictionary: ParcelFileDescriptor, taskCount: Int): Long =
        communication.callFromApp { dictionary.use { error("旧版功能已归档") } }

    override fun joinPskSecurityAuditRecords(request: TaskStartRequest, taskCount: Int): Long =
        archived()

    override fun getPskSecurityAuditNetworks(taskId: Long, fromIndex: Int): ParcelFileDescriptor =
        archived()

    override fun getPskSecurityAuditTaskIds(offset: Int): LongArray =
        communication.callFromApp { longArrayOf() }

    override fun stopTask(taskId: Long): Boolean =
        archived()

    override fun updateTask(taskId: Long, update: TaskUpdateRequest): Boolean =
        archived()

    override fun getCurrentTaskId(): Long =
        communication.callFromApp { 0L }

    override fun getTaskSnapshot(taskId: Long): TaskSnapshot =
        archived()

    override fun getWpsCapturedNetworks(taskId: Long, fromIndex: Int): ParcelFileDescriptor =
        archived()

    override fun getTaskLogRange(taskId: Long): LongArray = communication.callFromApp {
        worldLogs.range(taskId).let { range ->
            longArrayOf(
                range.generation,
                range.oldestAvailableId,
                range.latestId,
                range.lineCount.toLong(),
            )
        }
    }

    override fun getTaskLogs(
        taskId: Long,
        fromIdInclusive: Long,
        toIdInclusive: Long,
    ): ParcelFileDescriptor = communication.callFromApp {
        require(fromIdInclusive >= 0L) { "任务日志起始 ID 必须大于等于 0" }
        require(toIdInclusive >= fromIdInclusive) { "任务日志结束 ID 不能小于起始 ID" }
        TaskLogTransport.encode(
            worldLogs.batch(taskId, fromIdInclusive, toIdInclusive),
        )
    }

    override fun getGlobalTaskLogRange(): LongArray = communication.callFromApp {
        worldLogs.range(0).let { range ->
            longArrayOf(
                range.generation,
                range.oldestAvailableId,
                range.latestId,
                range.lineCount.toLong(),
            )
        }
    }

    override fun getGlobalTaskLogs(
        fromIdInclusive: Long,
        toIdInclusive: Long,
    ): ParcelFileDescriptor = communication.callFromApp {
        require(fromIdInclusive >= 0L) { "全局任务日志起始 ID 必须大于等于 0" }
        require(toIdInclusive >= fromIdInclusive) { "全局任务日志结束 ID 不能小于起始 ID" }
        TaskLogTransport.encode(
            worldLogs.batch(0, fromIdInclusive, toIdInclusive),
        )
    }

    override fun clearTaskLogs() = communication.callFromApp {
        worldLogs.clear()
    }

    override fun registerTaskManagerCallback(cb: ITaskManagerCallback) =
        communication.callFromApp {
            worldLogs.register(cb)
        }

    override fun unregisterTaskManagerCallback(cb: ITaskManagerCallback) =
        communication.callFromApp {
            worldLogs.unregister(cb)
        }

    override fun getWifiStateChunk(
        cb: IMainServiceCallback,
        generation: Long,
        chunkIndex: Int,
    ): ParcelFileDescriptor = communication.getWifiStateChunk(cb, generation, chunkIndex)

    override fun getSavedWifiListChunk(
        cb: IMainServiceCallback,
        generation: Long,
        chunkIndex: Int,
    ): ParcelFileDescriptor = communication.getSavedWifiListChunk(cb, generation, chunkIndex)

    override fun getWifiModeStateChunk(
        cb: IMainServiceCallback,
        generation: Long,
        chunkIndex: Int,
    ): ParcelFileDescriptor = communication.getWifiModeStateChunk(
        cb,
        generation,
        chunkIndex,
    )

    override fun acknowledgeWifiState(cb: IMainServiceCallback, generation: Long) {
        communication.acknowledgeWifiState(cb, generation)
    }

    override fun acknowledgeSavedWifiList(cb: IMainServiceCallback, generation: Long) {
        communication.acknowledgeSavedWifiList(cb, generation)
    }

    override fun acknowledgeWifiModeState(
        cb: IMainServiceCallback,
        generation: Long,
    ) {
        communication.acknowledgeWifiModeState(cb, generation)
    }

    override fun startHashcat(request: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatLaunch, inputs: ParcelFileDescriptor) = communication.callFromApp {
        inputs.use { hashcatManager.start(request.id, it, false, request.revision, request.createdAt) }
    }
    override fun startHashcatSpeedTest(program: ParcelFileDescriptor): String = communication.callFromApp {
        program.use { hashcatManager.startSpeedTest(it) }
    }
    override fun resumeHashcat(request: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatLaunch, inputs: ParcelFileDescriptor) = communication.callFromApp {
        inputs.use { hashcatManager.start(request.id, it, true, request.revision, request.createdAt) }
    }
    override fun pauseHashcat(taskId: String): Boolean = communication.callFromApp { hashcatManager.pause(taskId) }
    override fun deleteHashcat(taskId: String): Long = communication.callFromApp { hashcatManager.delete(taskId) }
    override fun prepareHashcatShutdown(): Boolean = communication.callFromApp { hashcatManager.prepareShutdown() }
    override fun getHashcatKernelStatus(programHash: String): ParcelFileDescriptor = communication.callFromApp {
        val snapshot = hashcatManager.kernelStatus(programHash)
        io.github.bszapp.wifitoolbox.contract.hashcat.HashcatFiles.pipe { out ->
            out.writer(Charsets.UTF_8).use { it.write(snapshot.toJson().toString()) }
        }
    }
    override fun compileHashcatKernels(programHash: String, program: ParcelFileDescriptor) = communication.callFromApp {
        program.use { hashcatManager.compileKernels(programHash, it) }
    }
    override fun getHashcatTask(taskId: String): ParcelFileDescriptor = communication.callFromApp {
        val snapshot = hashcatManager.snapshot(taskId)
        io.github.bszapp.wifitoolbox.contract.hashcat.HashcatFiles.pipe { out ->
            out.writer(Charsets.UTF_8).use { it.write(snapshot.toJson().toString()) }
        }
    }
    override fun getHashcatTaskIds(offset: Int): Array<String> = communication.callFromApp { hashcatManager.ids(offset) }
    override fun getHashcatMemory(): ParcelFileDescriptor = communication.callFromApp {
        val memory = hashcatManager.memory()
        io.github.bszapp.wifitoolbox.contract.hashcat.HashcatFiles.pipe { out ->
            out.writer(Charsets.UTF_8).use { it.write(memory.toJson().toString()) }
        }
    }
    override fun registerHashcatCallback(cb: IHashcatCallback) = communication.callFromApp { hashcatManager.register(cb) }
    override fun unregisterHashcatCallback(cb: IHashcatCallback) = communication.callFromApp { hashcatManager.unregister(cb) }

    override fun shutdown() = communication.callFromApp {
        check(hashcatManager.prepareShutdown()) { "Hashcat 任务备份尚未完成，服务保持运行" }
        Log.d(TAG, "收到 shutdown，服务退出")
        if (wifiQrCameraDelegate.isInitialized()) wifiQrCamera.close()
        world.close()
        worldLogs.close()
        serviceNotifications.close()
        wifiModeCommands.close()
        terminalManager.close()
        containerSystemManager.close()
        initializer.close()
        serviceLogRecorder.setOnVisibleRangeChanged(null)
        systemWifiLogRecorder.setOnVisibleRangeChanged(null)
        serviceLogRecorder.stop()
        systemWifiLogRecorder.stop()
        Process.killProcess(Process.myPid())
    }

    override fun registerCallback(cb: IMainServiceCallback) {
        communication.registerCallback(cb)
        communication.pushWifiModeState(cb, wifiModeCommands.getState())
    }

    override fun unregisterCallback(cb: IMainServiceCallback) {
        communication.unregisterCallback(cb)
    }

    companion object {
        private const val TAG = "ToolboxMainService"
        private const val SERVICE_CRASH_REPORT_BASE_NAME = "service-crash-report"
        private const val LOG_BATCH_SIZE = 500L
        private val TASK_LOG_TIME_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue() = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
        }
    }
}
