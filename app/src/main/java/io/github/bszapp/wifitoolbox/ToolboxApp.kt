package io.github.bszapp.wifitoolbox

import android.app.Application
import android.app.ActivityManager
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.bszapp.wifitoolbox.hashcat.HashcatStartupCheck
import io.github.bszapp.wifitoolbox.contract.AppControllerProvider
import io.github.bszapp.wifitoolbox.contract.IAppController
import io.github.bszapp.wifitoolbox.error.AppErrorFormatter
import io.github.bszapp.wifitoolbox.error.ErrorReportManager
import io.github.bszapp.wifitoolbox.error.ServiceCrashException
import io.github.bszapp.wifitoolbox.error.ServiceCrashReport
import io.github.bszapp.wifitoolbox.container.ContainerController
import io.github.bszapp.wifitoolbox.contract.container.IContainerController
import io.github.bszapp.wifitoolbox.contract.error.AppError
import io.github.bszapp.wifitoolbox.contract.startup.IStartupController
import io.github.bszapp.wifitoolbox.contract.startup.StartupMode
import io.github.bszapp.wifitoolbox.launcher.ProcessLauncher
import io.github.bszapp.wifitoolbox.launcher.ShellStartupScript
import io.github.bszapp.wifitoolbox.launcher.RuntimeUpdateController
import io.github.bszapp.wifitoolbox.logs.ServiceLogController
import io.github.bszapp.wifitoolbox.logs.AppLogController
import io.github.bszapp.wifitoolbox.terminal.TerminalController
import io.github.bszapp.wifitoolbox.task.TaskLogController
import io.github.bszapp.wifitoolbox.navigation.PredictiveBackController
import io.github.bszapp.wifitoolbox.settings.SettingsManager
import io.github.bszapp.wifitoolbox.ui.world.modules.capture.PcapToolSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import java.io.BufferedOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ToolboxApp : Application(), IAppController {

    lateinit var errorReports: ErrorReportManager
        private set
    private var normalStartupStarted = false
    internal val hasStartedRuntime: Boolean
        get() = normalStartupStarted

    private lateinit var processLauncher: ProcessLauncher
    @Volatile private var androidApiClient: io.github.bszapp.wifitoolbox.tools.AndroidApiClient? = null
    private var shellStartupScript: ShellStartupScript? = null
    private lateinit var worldController: io.github.bszapp.wifitoolbox.world.WorldController
    override val world: io.github.bszapp.wifitoolbox.contract.world.IWorldController
        get() = worldController
    private lateinit var serviceLogController: ServiceLogController
    private lateinit var appLogController: AppLogController
    private lateinit var terminalController: TerminalController
    private lateinit var taskController: TaskLogController
    private lateinit var hashcatController: io.github.bszapp.wifitoolbox.hashcat.HashcatTaskController
    private lateinit var containerController: ContainerController
    private lateinit var wifiQrCameraController: io.github.bszapp.wifitoolbox.camera.WifiQrCameraController
    override val wifiQrCamera: io.github.bszapp.wifitoolbox.contract.camera.IWifiQrCameraController
        get() = wifiQrCameraController

    @Suppress("DEPRECATION")
    override suspend fun savedWifiConfigurations(): List<android.net.wifi.WifiConfiguration> =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            val bytes = androidApiClient?.getSavedWifiList() ?: return@withContext emptyList()
            val parcel = android.os.Parcel.obtain()
            try {
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                @Suppress("UNCHECKED_CAST")
                val creator = android.net.wifi.WifiConfiguration::class.java
                    .getField("CREATOR")
                    .get(null) as android.os.Parcelable.Creator<android.net.wifi.WifiConfiguration>
                parcel.createTypedArrayList(creator).orEmpty()
            } finally {
                parcel.recycle()
            }
        }
    override lateinit var runtimeUpdates: io.github.bszapp.wifitoolbox.contract.startup.IRuntimeUpdateController
        private set
    override lateinit var settings: SettingsManager
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var predictiveBackController: PredictiveBackController
    private val _exitRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    override val exitRequests: SharedFlow<Unit> = _exitRequests.asSharedFlow()
    private val _errors = MutableSharedFlow<AppError>(
        replay = 0,
        extraBufferCapacity = 64,
    )
    override val errors: SharedFlow<AppError> = _errors.asSharedFlow()

    override val startup = object : IStartupController {
        override val state get() = processLauncher.state
        override fun launch(mode: StartupMode) = processLauncher.launch(mode)
        override fun buildShellStartupCommand(): String =
            requireNotNull(shellStartupScript) { "启动脚本尚未准备好" }.command
        override fun prepareForManualStartup() = processLauncher.prepareForManualStartup()
        override fun cancel() = processLauncher.cancel()
        override suspend fun stop(exit: Boolean) {
            // 服务断连会清理界面会话；停止服务任务由 App 持有，不随调用方 ViewModel 取消。
            appScope.async {
                processLauncher.stop(resetStartupState = !exit)
                if (exit) requestAppExit()
            }.await()
        }
        override fun disconnect(exit: Boolean) {
            appScope.launch {
                processLauncher.disconnect(resetStartupState = !exit)
                if (exit) requestAppExit()
            }
        }
    }

    private fun requestAppExit() {
        _exitRequests.tryEmit(Unit)
        appScope.launch {
            delay(200.milliseconds)
            Process.killProcess(Process.myPid())
        }
    }

    override val serviceLogs: ServiceLogController
        get() = serviceLogController

    override val appLogs: AppLogController
        get() = appLogController

    override val terminals: TerminalController
        get() = terminalController

    override val tasks: TaskLogController
        get() = taskController

    override val hashcat: io.github.bszapp.wifitoolbox.contract.hashcat.IHashcatController
        get() = hashcatController

    override val containers: IContainerController
        get() = containerController

    override fun onCreate() {
        super.onCreate()
        errorReports = ErrorReportManager(this)
        if (isMainAppProcess()) {
            PcapToolSession.start(this)
            appScope.launch(Dispatchers.IO) {
                runCatching {
                    ShellStartupScript(this@ToolboxApp).also { it.recreate() }
                }.onSuccess { script ->
                    kotlinx.coroutines.withContext(Dispatchers.Main) {
                        shellStartupScript = script
                    }
                }.onFailure { error ->
                    Log.e(TAG, "准备服务启动脚本失败", error)
                }
            }
            errorReports.install(
                captureLogs = { file ->
                    if (::appLogController.isInitialized) appLogController.saveCapturedLogs(file)
                },
                onFatalError = {
                    // Only App-owned work is cancelled. No service shutdown request is sent.
                    appScope.cancel()
                },
            )
        }
        // MainActivity selects report-only or normal startup from its launch Intent.
        // Cached reports alone never put a newly opened App into report mode.
    }

    internal fun startNormalRuntime() {
        // 部分旧系统在Application启动时还查不到当前进程名，主界面启动时补一次初始化。
        PcapToolSession.start(this)
        errorReports.cancelScheduledRestart()
        initializeRuntime()
    }

    /** Start a fresh App process through normal onCreate; leave the service untouched. */
    fun restartFromErrorReport() = errorReports.restartApplication()

    private fun isMainAppProcess(): Boolean {
        val processName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            getSystemService(ActivityManager::class.java)
                ?.runningAppProcesses
                ?.firstOrNull { it.pid == Process.myPid() }
                ?.processName
        }
        return processName == packageName
    }

    private fun initializeRuntime() {
        if (normalStartupStarted) return
        normalStartupStarted = true
        appLogController = AppLogController(scope = appScope)
        appLogController.start()
        settings = SettingsManager(this)
        predictiveBackController = PredictiveBackController(
            application = this,
        ).also { it.start() }
        worldController = io.github.bszapp.wifitoolbox.world.WorldController(appScope, settings.settings.worldLayout) { source, operation, error, details ->
            publishError(source, operation, error, details)
        }
        serviceLogController = ServiceLogController(scope = appScope)
        terminalController = TerminalController(
            context = this,
            scope = appScope,
            reportError = ::publishError,
        )
        taskController = TaskLogController(
            scope = appScope,
        )
        hashcatController = io.github.bszapp.wifitoolbox.hashcat.HashcatTaskController(this, appScope, ::publishError)
        containerController = ContainerController(
            context = this,
            scope = appScope,
            reportError = ::publishError,
        )
        wifiQrCameraController = io.github.bszapp.wifitoolbox.camera.WifiQrCameraController(appScope, ::publishError)
        processLauncher = ProcessLauncher(
            context = this,
            onBeforeServiceStop = hashcatController::prepareServiceShutdown,
            onAndroidApiError = { operation, error ->
                publishError(
                    source = "App.AndroidApiClient",
                    operation = operation,
                    error = error,
                    remoteDetails = null,
                )
            },
            onServiceConnected = { service, client ->
                androidApiClient = client
                worldController.connect(service)
                wifiQrCameraController.connect(service)
                serviceLogController.connect(service)
                terminalController.connect(service)
                taskController.connect(service)
                containerController.connect(service)
                hashcatController.connect(service)
            },
            onServiceDisconnected = {
                androidApiClient = null
                worldController.disconnect()
                wifiQrCameraController.disconnect()
                serviceLogController.disconnect()
                terminalController.disconnect()
                taskController.disconnect()
                containerController.disconnect()
                hashcatController.disconnect()
            },
            onServiceCrash = ::captureServiceCrash,
        )
        AppControllerProvider.register(this)
        runtimeUpdates = RuntimeUpdateController(
            scope = appScope,
            startup = processLauncher.state,
            containers = containerController,
            restartService = processLauncher::restart,
            reportError = ::publishError,
        )
        processLauncher.tryAutoReconnect()
        appScope.launch(Dispatchers.IO) {
            HashcatStartupCheck.run(this@ToolboxApp)
        }
    }

    /** Merge the service-created crash ZIP with the App log before disconnect clears service state. */
    private fun captureServiceCrash(): Exception? {
        val reportBase = File(cacheDir, SERVICE_CRASH_REPORT_BASE_NAME)
        val report = runCatching { ServiceCrashReport.read(reportBase) }
            .onFailure { Log.e(TAG, "读取服务未捕获异常报告失败", it) }
            .getOrNull() ?: return null

        val reportDirectory = File(cacheDir, "error_reports")
        if (!reportDirectory.isDirectory && !reportDirectory.mkdirs()) {
            return ServiceCrashException(report)
        }
        val timestamp = System.currentTimeMillis()
        val archive = File(reportDirectory, "service_crash_$timestamp.zip")
        val temporary = File(archive.path + ".tmp")
        val appLogSnapshot = File(cacheDir, "service-crash-app.log")
        appLogSnapshot.delete()
        val hasAppLogSnapshot = if (::appLogController.isInitialized) {
            runCatching {
                appLogController.saveCapturedLogs(appLogSnapshot)
                appLogSnapshot.isFile
            }.onFailure { error -> Log.w(TAG, "保存崩溃时的应用日志快照失败", error) }
                .getOrDefault(false)
        } else false
        val appEntries = if (hasAppLogSnapshot) emptyList() else {
            if (::appLogController.isInitialized) appLogController.entries.value else emptyList()
        }
        runCatching {
            temporary.delete()
            ZipOutputStream(BufferedOutputStream(temporary.outputStream())).use { output ->
                ZipInputStream(report.archiveFile.inputStream().buffered()).use { input ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        output.putNextEntry(ZipEntry(entry.name))
                        input.copyTo(output)
                        output.closeEntry()
                        input.closeEntry()
                    }
                }
                output.putNextEntry(ZipEntry("应用日志.log"))
                if (hasAppLogSnapshot) {
                    appLogSnapshot.inputStream().buffered().use { it.copyTo(output) }
                } else {
                    appEntries.forEach { entry ->
                        output.write(entry.rawLine.toByteArray(Charsets.UTF_8))
                        output.write('\n'.code)
                    }
                }
                output.closeEntry()
            }
            check(!archive.exists() || archive.delete()) { "无法替换旧的服务崩溃 ZIP" }
            check(temporary.renameTo(archive)) { "无法保存完整服务崩溃 ZIP" }
        }.onFailure { error ->
            Log.e(TAG, "补入应用日志失败，保留服务进程生成的日志 ZIP", error)
            temporary.delete()
        }.also {
            appLogSnapshot.delete()
        }
        return ServiceCrashException(report.copy(archiveFile = archive.takeIf { it.isFile } ?: report.archiveFile))
    }

    /** App 内唯一错误发布入口。UI 只监听 [errors]。 */
    private fun publishError(
        source: String,
        operation: String,
        error: Throwable,
        remoteDetails: String?,
    ) {
        val now = System.currentTimeMillis()
        val conciseMessage = error.message
            ?.substringBefore("\n\nService ")
            ?.takeIf { it.isNotBlank() }
            ?: error.javaClass.name

        val details = AppErrorFormatter.format(
            source = source,
            operation = operation,
            error = error,
            remoteDetails = remoteDetails,
            timestampMillis = now,
        ).fullText

        val appError = AppError(
            source = source,
            operation = operation,
            message = "$operation：$conciseMessage",
            details = details,
            timestampMillis = now,
        )

        Log.e(TAG, "发布统一错误：${appError.message}\n${appError.details}")
        if (!_errors.tryEmit(appError)) {
            appScope.launch { _errors.emit(appError) }
        }
    }

    override fun onTerminate() {
        super.onTerminate()
        if (::predictiveBackController.isInitialized) predictiveBackController.stop()
        if (::terminalController.isInitialized) terminalController.close()
        if (::appLogController.isInitialized) appLogController.close()
        appScope.cancel()
    }

    private companion object {
        const val TAG = "ToolboxApp"
        const val SERVICE_CRASH_REPORT_BASE_NAME = "service-crash-report"
    }
}
