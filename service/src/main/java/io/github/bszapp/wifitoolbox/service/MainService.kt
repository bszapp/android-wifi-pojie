package io.github.bszapp.wifitoolbox.service

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import androidx.annotation.Keep
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldPatch
import io.github.bszapp.wifitoolbox.contract.world.modules.worldActionAt
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiRequest
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiResponse
import io.github.bszapp.wifitoolbox.contract.container.ContainerOperationRequest
import io.github.bszapp.wifitoolbox.contract.container.ContainerState
import io.github.bszapp.wifitoolbox.contract.log.ServiceLogTransport
import io.github.bszapp.wifitoolbox.contract.startup.StartupInfo
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalLogTransport
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpConfiguration
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpStatus
import io.github.bszapp.wifitoolbox.contract.task.TaskLogTransport
import io.github.bszapp.wifitoolbox.service.container.ContainerSystemManager
import io.github.bszapp.wifitoolbox.service.container.ContainerMountManager
import io.github.bszapp.wifitoolbox.service.terminalmcp.TerminalMcpService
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

    private val terminalMcpService = TerminalMcpService(
        terminals = terminalManager,
        onStatusChanged = communication::broadcastTerminalMcpStatusChanged,
    )

    private val world = WorldRuntime(
        taskLogCollector = worldLogs,
        systemLogs = systemWifiLogRecorder,
        androidApi = { requireNotNull(initializer.androidApi) { "Android网络服务未就绪" } },
        terminals = terminalManager,
        reportError = { operation, error ->
            communication.broadcastServiceError("Service.World", operation, error)
        },
        onWorldChanged = communication::broadcastWorldChanged,
        onWorldModuleChanged = communication::broadcastWorldModuleChanged,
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
            val range = worldLogs.globalRange()
            var from = range.oldestAvailableId
            while (from <= range.latestId) {
                val batch = worldLogs.globalBatch(from, minOf(from + LOG_BATCH_SIZE - 1L, range.latestId))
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
        terminalMcpService.initialize(containerEnvironment.appDataPath)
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
        communication.pushTerminalMcpStatusChanged(cb, terminalMcpService.status())
    }

    override fun unregisterTerminalManagerCallback(cb: ITerminalManagerCallback) {
        communication.unregisterTerminalManagerCallback(cb)
    }

    override fun getTerminalMcpStatus(): TerminalMcpStatus = communication.callFromApp {
        terminalMcpService.status()
    }

    override fun configureTerminalMcp(
        configuration: TerminalMcpConfiguration,
    ): TerminalMcpStatus = communication.callFromApp {
        terminalMcpService.configure(configuration)
    }

    override fun getWorldSnapshot(revision: Long): ParcelFileDescriptor? =
        communication.callFromApp {
            val current = world.snapshot()
            if (current.revision == revision) null
            else io.github.bszapp.wifitoolbox.contract.world.WorldTransport.graph(current)
        }

    override fun patchWorld(patch: ParcelFileDescriptor): ParcelFileDescriptor = communication.callFromApp {
        Log.i("ToolboxMainService", "收到世界补丁")
        patch.use {
            val decoded = PagedDataTransport.decode(it, WorldPatch::class.java)
            Log.i("ToolboxMainService", "世界补丁解码完成 新增模块=${decoded.addModules.size} " +
                "移除模块=${decoded.removeModules.size} 新增传送带=${decoded.addBelts.size} 核心出口=${decoded.coreSources.size}")
            val result = world.patch(decoded)
            Log.i("ToolboxMainService", "世界补丁提交完成 修订=${result.snapshot.revision}")
            PagedDataTransport.encode(result).also {
                Log.i("ToolboxMainService", "世界补丁结果已编码")
            }
        }
    }

    override fun worldAction(module: Long, action: Int, argument: String, value: String) =
        communication.callFromApp {
            val command = worldActionAt(action)
            world.action(module, command, argument, value)
        }

    override fun transactWorldModule(
        module: Long,
        request: ParcelFileDescriptor,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor = communication.callFromApp {
        try {
            request.use { descriptor ->
                world.request(module, PagedDataTransport.decode(descriptor), attachment)
            }
        } finally {
            attachment?.close()
        }
    }

    override fun getTaskLogRange(): LongArray = communication.callFromApp {
        worldLogs.globalRange().let { range ->
            longArrayOf(
                range.generation,
                range.oldestAvailableId,
                range.latestId,
                range.lineCount.toLong(),
            )
        }
    }

    override fun getTaskLogs(
        fromIdInclusive: Long,
        toIdInclusive: Long,
    ): ParcelFileDescriptor = communication.callFromApp {
        require(fromIdInclusive >= 0L) { "任务日志起始ID必须大于等于0" }
        require(toIdInclusive >= fromIdInclusive) { "任务日志结束ID不能小于起始ID" }
        TaskLogTransport.encode(
            worldLogs.globalBatch(fromIdInclusive, toIdInclusive),
        )
    }

    override fun clearTaskLogs() = communication.callFromApp {
        worldLogs.clear()
    }

    override fun registerTaskLogCallback(cb: ITaskLogCallback) =
        communication.callFromApp {
            worldLogs.register(cb)
        }

    override fun unregisterTaskLogCallback(cb: ITaskLogCallback) =
        communication.callFromApp {
            worldLogs.unregister(cb)
        }

    override fun startHashcat(request: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatLaunch, inputs: ParcelFileDescriptor) = communication.callFromApp {
        inputs.use { hashcatManager.start(request.id, it, false, request.revision, request.createdAt, request.mode) }
    }
    override fun startHashcatSpeedTest(program: ParcelFileDescriptor, mode: String, protocol: String, credential: String): String = communication.callFromApp {
        program.use { hashcatManager.startSpeedTest(it, io.github.bszapp.wifitoolbox.contract.hashcat.HashcatMode.valueOf(mode),
            io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestProtocol.valueOf(protocol),
            io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestCredential.valueOf(credential)) }
    }
    override fun resumeHashcat(request: io.github.bszapp.wifitoolbox.contract.hashcat.HashcatLaunch, inputs: ParcelFileDescriptor) = communication.callFromApp {
        inputs.use { hashcatManager.start(request.id, it, true, request.revision, request.createdAt, request.mode) }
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
    override fun clearHashcatKernels() = communication.callFromApp { hashcatManager.clearKernels() }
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
        terminalMcpService.close()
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
