package io.github.bszapp.wifitoolbox.contract

import io.github.bszapp.wifitoolbox.contract.error.AppError
import io.github.bszapp.wifitoolbox.contract.container.IContainerController
import io.github.bszapp.wifitoolbox.contract.log.IServiceLogController
import io.github.bszapp.wifitoolbox.contract.log.ILogController
import io.github.bszapp.wifitoolbox.contract.settings.ISettingsManager
import io.github.bszapp.wifitoolbox.contract.startup.IStartupController
import io.github.bszapp.wifitoolbox.contract.terminal.ITerminalController
import io.github.bszapp.wifitoolbox.contract.task.ITaskLogController
import kotlinx.coroutines.flow.SharedFlow

interface IAppController {
    val world: io.github.bszapp.wifitoolbox.contract.world.IWorldController
    val startup: IStartupController
    val runtimeUpdates: io.github.bszapp.wifitoolbox.contract.startup.IRuntimeUpdateController
    val serviceLogs: IServiceLogController
    val appLogs: ILogController
    val terminals: ITerminalController
    val tasks: ITaskLogController
    val hashcat: io.github.bszapp.wifitoolbox.contract.hashcat.IHashcatController
    val settings: ISettingsManager
    val containers: IContainerController
    val wifiQrCamera: io.github.bszapp.wifitoolbox.contract.camera.IWifiQrCameraController
    val errors: SharedFlow<AppError>
    val exitRequests: SharedFlow<Unit>//TODO:未免显得有些突兀的分类？
    @Suppress("DEPRECATION")
    suspend fun savedWifiConfigurations(): List<android.net.wifi.WifiConfiguration>
}
