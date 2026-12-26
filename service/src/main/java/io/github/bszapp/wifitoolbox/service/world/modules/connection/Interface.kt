package io.github.bszapp.wifitoolbox.service.world.modules.connection

import android.os.Parcelable
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskPhase
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskState
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.*
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.service.FlowCommandResult
import io.github.bszapp.wifitoolbox.service.WorldModuleTasks
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory
import io.github.bszapp.wifitoolbox.service.world.modules.inputState
import kotlinx.coroutines.runBlocking

internal object ConnectionServiceModule : WorldServiceModuleFactory {
    override val contract = ConnectionModule

    override fun create(host: WorldModuleHost): WorldServiceModule = ConnectionRuntime(host)
}

private class ConnectionRuntime(
    private val host: WorldModuleHost,
) : WorldServiceModule {
    override val contract = ConnectionModule

    override fun routingState() = contract.inputState(host.flows.inputs(ConnectionInputPort.id))

    private val module = host.moduleId
    private val tasks = WorldModuleTasks(host.taskLogs())
    private val connectionTasks = WorldConnectionTasks(host.flows, module, tasks)
    private val wpsTasks = WorldWpsTasks(
        androidApi = host::androidService,
        reportError = host::report,
        connectionValid = { _, inputSourceId ->
            runCatching { host.flows.managedFlow(ConnectionInputPort.id, inputSourceId) }.isSuccess
        },
        providers = listOf(WorldManagedWpsProvider(host.flows)),
    )

    override fun activitySummary(): String? = listOfNotNull(
        connectionTasks.activitySummary(),
        wpsTasks.activeModules().takeIf { it.isNotEmpty() }
            ?.joinToString("，") { "WPS任务（$it）执行中" },
    ).takeIf { it.isNotEmpty() }?.joinToString("，")

    override fun setContainerAvailable(available: Boolean) {
        if (!available) wpsTasks.stopAll()
    }

    override fun detachInvalid() {
        connectionTasks.detachInvalid()
    }

    override fun refresh() {
        connectionTasks.observe()
    }

    override fun close() {
        connectionTasks.close()
        wpsTasks.close()
    }

    override fun scanState(): WorldScan {
        val started = SystemClock.elapsedRealtime()
        val states = scanInputIds().map {
            host.flows.scanFlow(ConnectionInputPort.id, it).state.value
        }
        return WorldScan(
            results = states.flatMap { it.results }
                .groupBy { it.bssid to it.frequency }
                .values
                .map { rows -> rows.maxBy { it.level } },
            scanning = states.any { it.scanning },
        ).also { snapshot ->
            val inputs = states.mapIndexed { index, state ->
                "input=${index + 1} scanning=${state.scanning} rows=${state.results.size}"
            }
            Log.i("ConnectionRefresh", "module=$module service.snapshot inputs=$inputs " +
                "scanning=${snapshot.scanning} rows=${snapshot.results.size} " +
                "data=${snapshot.results.hashCode()} ms=${SystemClock.elapsedRealtime() - started}")
        }
    }

    override fun scan(): FlowCommandResult {
        val inputs = scanInputIds()
        Log.i("ConnectionRefresh", "module=$module service.request inputs=${inputs.size}")
        if (inputs.isEmpty()) return FlowCommandResult(false, "模块的SCAN输入为空")
        val failures = inputs.mapIndexedNotNull { index, inputSourceId ->
            val started = SystemClock.elapsedRealtime()
            Log.i("ConnectionRefresh", "module=$module service.begin input=${index + 1}")
            val result = runBlocking {
                host.flows.scanFlow(ConnectionInputPort.id, inputSourceId).scan()
            }
            Log.i("ConnectionRefresh", "module=$module service.return input=${index + 1} " +
                "ok=${result.success} ms=${SystemClock.elapsedRealtime() - started}")
            result.message?.takeUnless { result.success }?.let { "扫描输入${index + 1}:$it" }
                ?: if (result.success) null else "扫描输入${index + 1}:扫描失败"
        }
        return if (failures.isEmpty()) FlowCommandResult(true, null)
        else FlowCommandResult(false, failures.joinToString("\n"))
    }

    private fun scanInputIds(): List<String> = host.flows.inputs(ConnectionInputPort.id)
        .filter { it.type == FlowType.SCAN }
        .map { it.id }

    private fun managedInputIds(): List<String> = host.flows.inputs(ConnectionInputPort.id)
        .filter { it.type == FlowType.MANAGED }
        .map { it.id }

    private fun managedInputStates(): List<WorldManagedInputState> = managedInputIds().mapIndexed { index, id ->
        val flow = host.flows.managedFlow(ConnectionInputPort.id, id)
        val state = flow.state.value
        WorldManagedInputState(
            inputId = id,
            inputIndex = index,
            name = flow.upstreamName,
            available = state.available,
            link = state.link,
            supportsWps = state.supportsWps,
            localMacSupported = state.supportsLocalMac,
        )
    }

    override fun actionLabel(action: WorldAction): String? = when (action) {
        ConnectionScanAction -> "扫描"
        TestConnectionAction, ConnectAction, ConnectSavedAction -> "连接网络"
        DisconnectAction -> "断开连接"
        WpsPbcAction, WpsPinAction -> "WPS配对"
        WpsCancelAction -> "取消配对"
        WpsCaptureContinuousAction -> "更新持续捕获"
        WpsAutoSaveAction -> "更新自动保存"
        WpsIncompleteProtocolAction -> "更新完整协议设置"
        WpsIgnoreRepeatedAction -> "更新重复设备设置"
        else -> null
    }

    override fun logsAction(action: WorldAction): Boolean = action !in setOf(
        ConnectionScanAction,
        TestConnectionAction,
        ConnectAction,
        ConnectSavedAction,
        WpsPbcAction,
        WpsPinAction,
        WpsCancelAction,
        WpsCaptureContinuousAction,
        WpsAutoSaveAction,
        WpsIncompleteProtocolAction,
        WpsIgnoreRepeatedAction,
    )

    override fun action(action: WorldAction, argument: String, value: String): Boolean {
        if (action !in contract.actions) return false
        when (action) {
            TestConnectionAction, ConnectAction, ConnectSavedAction -> {
                connectionTasks.start(resolveConnection(WorldConnectionStart(
                        action,
                        ssid = if (action == ConnectSavedAction) "" else argument,
                        networkId = if (action == ConnectSavedAction) argument.toInt() else -1,
                        bssid = argument,
                        credential = value,
                    )))
            }
            WpsPinAction, WpsPbcAction -> error("WPS任务需要完整的独立启动参数")
            WpsCaptureContinuousAction, WpsAutoSaveAction,
            WpsIncompleteProtocolAction, WpsIgnoreRepeatedAction -> {
                val enabled = value.toBooleanStrictOrNull() ?: error("无效的开关值")
                check(wpsTasks.update(module, action, enabled)) { "当前没有运行中的WPS-PBC任务" }
            }
            WpsCancelAction -> {
                val task = tasks.snapshot().tasks.firstOrNull {
                    it.slot == WpsTaskSlot && it.phase == WorldTaskPhase.RUNNING
                } ?: error("当前没有运行中的WPS任务")
                check(wpsTasks.stop(module, task.id)) { "WPS任务已经结束" }
            }
            DisconnectAction -> connectionTasks.disconnect(argument, value.takeIf(String::isNotBlank))
            ConnectionScanAction -> {
                val result = scan()
                check(result.success) { result.message ?: "扫描失败" }
            }
            else -> return false
        }
        return true
    }

    private fun stopTask(module: Long, task: WorldTaskState): Boolean =
        when (task.slot) {
            ConnectionTaskSlot -> {
                connectionTasks.stopTask(task.id)
                true
            }
            WpsTaskSlot -> wpsTasks.stop(module, task.id)
            else -> false
        }

    override fun removed() {
        connectionTasks.removeModule()
        tasks.snapshot().tasks.firstOrNull { it.slot == WpsTaskSlot }?.let {
            wpsTasks.stop(module, it.id)
        }
    }

    override fun request(
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? = when (request) {
        is WorldConnectionStart -> {
            require(attachment == null) { "连接请求不接受附件" }
            connectionTasks.start(resolveConnection(request))
            PagedDataTransport.encode(request)
        }
        is WorldWpsStart -> {
            require(attachment == null) { "WPS请求不接受附件" }
            startWps(request)
            PagedDataTransport.encode(request)
        }
        is ConnectionReadTasks -> PagedDataTransport.encode(tasks.snapshot())
        is ConnectionReadTask -> PagedDataTransport.encode(
            requireNotNull(tasks.task(request.taskId)) { "任务不存在" },
        )
        is ConnectionStopTask -> {
            val task = requireNotNull(tasks.task(request.taskId)) { "任务不存在" }
            check(stopTask(module, task)) { "当前任务不能停止" }
            PagedDataTransport.encode(request)
        }
        is ConnectionReadScan -> PagedDataTransport.encode(scanState())
        is ConnectionReadManagedInputs -> PagedDataTransport.encode(
            ConnectionManagedInputs(managedInputStates()),
        )
        is ConnectionReadSavedNetworks -> PagedDataTransport.encode(
            SavedWifiList(host.savedWifiConfigurations()),
        )
        is ConnectionReadSystemWifi -> PagedDataTransport.encode(
            ConnectionSetSystemWifi(host.androidService().isWifiEnabled()),
        )
        is ConnectionSetSystemWifi -> {
            require(attachment == null) { "WiFi开关请求不接受附件" }
            host.androidService().setWifiEnabled(request.enabled)
            PagedDataTransport.encode(request)
        }
        is ConnectionRequestScan -> {
            val result = scan()
            PagedDataTransport.encode(ConnectionScanResult(result.message.takeUnless { result.success }))
        }
        else -> null
    }

    private fun resolveConnection(request: WorldConnectionStart): WorldConnectionStart {
        val configurations = host.savedWifiConfigurations()
        val stored = when (request.action) {
            ConnectSavedAction -> configurations.firstOrNull { it.networkId == request.networkId }
            ConnectAction -> configurations.firstOrNull {
                it.SSID.orEmpty().removeSurrounding("\"") == request.ssid.removeSurrounding("\"")
            }
            else -> return request
        }
        if (stored == null) {
            if (request.action == ConnectSavedAction) {
                Log.w("WorldSavedConnectTest", "savedConfigMissing module=$module networkId=${request.networkId}")
            }
            return request
        }
        val ssid = stored.SSID.orEmpty().removeSurrounding("\"")
        val credential = stored.preSharedKey
            ?.takeUnless { it == "*" || it == "\"*\"" }
            ?.removeSurrounding("\"")
            .orEmpty()
        Log.i(
            "WorldSavedConnectTest",
            "savedConfigResolved module=$module networkId=${stored.networkId} ssid=$ssid " +
                "credentialAvailable=${credential.isNotEmpty()}",
        )
        return request.copy(
            action = ConnectSavedAction,
            ssid = request.ssid.ifBlank { ssid },
            networkId = stored.networkId,
            credential = request.credential.ifBlank { credential },
        )
    }

    private fun startWps(input: WorldWpsStart) {
        Log.i("WorldWpsDiagnostic", "startRequested module=$module action=${input.action} ssid=${input.ssid}")
        val scanInputs = scanInputIds()
        Log.d("WorldWpsDiagnostic", "startScanInput module=$module scanInputs=$scanInputs")
        require(scanInputs.isNotEmpty()) { "网络连接模块的SCAN输入为空" }
        require(input.action == WpsPinAction || input.action == WpsPbcAction) { "无效的WPS任务类型" }
        require(!tasks.active()) { "当前模块已有运行中的任务" }
        val connectionUuid = input.managedInputId
        require(connectionUuid in managedInputIds()) {
            "所选MANAGED输入已移除"
        }
        val managed = host.flows.managedFlow(ConnectionInputPort.id, connectionUuid)
        check(managed.state.value.supportsWps) { "所选MANAGED输入未提供WPS控制" }
        val providerSupported = wpsTasks.supports(module, connectionUuid)
        Log.d("WorldWpsDiagnostic", "startManagedConnection module=$module connection=$connectionUuid " +
            "providerSupported=$providerSupported providers=${wpsTasks.diagnostic(module, connectionUuid)}")
        check(providerSupported) { "当前MANAGED控制后端未提供WPS能力" }
        wpsTasks.start(
            module,
            connectionUuid,
            input,
            scanState().results,
            tasks,
        )
    }
}
