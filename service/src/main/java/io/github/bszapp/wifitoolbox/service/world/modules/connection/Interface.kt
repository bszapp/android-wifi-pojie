package io.github.bszapp.wifitoolbox.service.world.modules.connection

import android.os.Parcelable
import android.os.ParcelFileDescriptor
import android.os.Bundle
import android.os.Parcel
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiAction
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiKeys
import io.github.bszapp.wifitoolbox.contract.androidapi.AndroidApiRequest
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskPhase
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskState
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.*
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.service.FlowCommandResult
import io.github.bszapp.wifitoolbox.service.WorldRuntime
import io.github.bszapp.wifitoolbox.service.WorldModuleTasks
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import java.util.concurrent.ConcurrentHashMap

internal object ConnectionServiceModule : WorldServiceModule {
    override val contract = ConnectionModule

    override fun instance(runtime: WorldRuntime): WorldServiceModule = ConnectionRuntime(runtime)
}

private class ConnectionRuntime(private val runtime: WorldRuntime) : WorldServiceModule {
    override val contract = ConnectionModule
    private val taskStores = ConcurrentHashMap<Long, WorldModuleTasks>()
    private fun taskStore(module: Long) = taskStores.computeIfAbsent(module) {
        WorldModuleTasks(runtime.taskLogs(module))
    }
    private val connectionTasks = WorldConnectionTasks(runtime.router, runtime.flows, ::taskStore)
    private val wpsTasks = WorldWpsTasks(
        androidApi = runtime::androidService,
        reportError = runtime::report,
        connectionValid = { module, connectionUuid ->
            runCatching { runtime.flows.managedFlow(runtime.router.id, module, connectionUuid) }.isSuccess
        },
        providers = listOf(WorldManagedWpsProvider(runtime.flows) { runtime.router.id }),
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
        taskStores.clear()
    }

    override fun scanState(runtime: WorldRuntime, world: String, module: Long): WorldScan =
        runtime.consumerScanState(world, module)

    override fun scan(runtime: WorldRuntime, world: String, module: Long): FlowCommandResult =
        runtime.scanConsumer(world, module)

    override fun actionLabel(action: WorldAction): String? = when (action) {
        ConnectionScanAction -> "扫描"
        TestConnectionAction, ConnectAction, ConnectReplaceAction, ConnectSavedAction -> "连接网络"
        DisconnectAction -> "断开连接"
        WpsPbcAction, WpsPinAction -> "WPS配对"
        WpsCancelAction -> "取消配对"
        ForgetNetworkAction -> "移除系统配置"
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
        ConnectReplaceAction,
        ConnectSavedAction,
        WpsPbcAction,
        WpsPinAction,
        WpsCancelAction,
        WpsCaptureContinuousAction,
        WpsAutoSaveAction,
        WpsIncompleteProtocolAction,
        WpsIgnoreRepeatedAction,
    )

    override fun action(runtime: WorldRuntime, world: String, module: Long, action: WorldAction,
        argument: String, value: String): Boolean {
        if (action !in contract.actions) return false
        when (action) {
            TestConnectionAction, ConnectAction, ConnectReplaceAction, ConnectSavedAction -> {
                connectionTasks.start(
                    world,
                    module,
                    WorldConnectionStart(
                        action,
                        ssid = if (action == ConnectSavedAction) "" else argument,
                        networkId = if (action == ConnectSavedAction) argument.toInt() else -1,
                        bssid = argument,
                        credential = value,
                    ),
                )
            }
            WpsPinAction, WpsPbcAction -> error("WPS任务需要完整的独立启动参数")
            WpsCaptureContinuousAction, WpsAutoSaveAction,
            WpsIncompleteProtocolAction, WpsIgnoreRepeatedAction -> {
                val enabled = value.toBooleanStrictOrNull() ?: error("无效的开关值")
                check(wpsTasks.update(module, action, enabled)) { "当前没有运行中的WPS-PBC任务" }
            }
            WpsCancelAction -> {
                val task = taskStore(module).snapshot().tasks.firstOrNull {
                    it.slot == WpsTaskSlot && it.phase == WorldTaskPhase.RUNNING
                } ?: error("当前没有运行中的WPS任务")
                check(wpsTasks.stop(module, task.id)) { "WPS任务已经结束" }
            }
            DisconnectAction -> connectionTasks.disconnect(world, module, argument, value.toLongOrNull())
            ForgetNetworkAction -> error("已保存网络由系统配置接口管理")
            ConnectionScanAction -> {
                val result = scan(runtime, world, module)
                check(result.success) { result.message ?: "扫描失败" }
            }
            else -> return false
        }
        return true
    }

    private fun stopTask(module: Long, task: WorldTaskState): Boolean =
        when (task.slot) {
            ConnectionTaskSlot -> {
                connectionTasks.stopTask(module, task.id)
                true
            }
            WpsTaskSlot -> wpsTasks.stop(module, task.id)
            else -> false
        }

    override fun removed(runtime: WorldRuntime, module: Long) {
        connectionTasks.removeModule(module)
        taskStores[module]?.snapshot()?.tasks?.firstOrNull { it.slot == WpsTaskSlot }?.let {
            wpsTasks.stop(module, it.id)
        }
        taskStores.remove(module)
    }

    override fun request(
        runtime: WorldRuntime,
        world: String,
        module: Long,
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? = when (request) {
        is WorldConnectionStart -> {
            require(attachment == null) { "连接请求不接受附件" }
            connectionTasks.start(world, module, request)
            PagedDataTransport.encode(request)
        }
        is WorldWpsStart -> {
            require(attachment == null) { "WPS请求不接受附件" }
            startWps(runtime, world, module, request)
            PagedDataTransport.encode(request)
        }
        is ConnectionReadTasks -> PagedDataTransport.encode(taskStore(module).snapshot())
        is ConnectionReadTask -> PagedDataTransport.encode(
            requireNotNull(taskStore(module).task(request.taskId)) { "任务不存在" },
        )
        is ConnectionStopTask -> {
            val task = requireNotNull(taskStore(module).task(request.taskId)) { "任务不存在" }
            check(stopTask(module, task)) { "当前任务不能停止" }
            PagedDataTransport.encode(request)
        }
        is ConnectionReadScan -> PagedDataTransport.encode(scanState(runtime, world, module))
        is ConnectionReadManagedInputs -> PagedDataTransport.encode(
            ConnectionManagedInputs(runtime.managedInputStates(world, module)),
        )
        is ConnectionReadSavedNetworks -> PagedDataTransport.encode(
            SavedWifiList(runtime.savedWifiConfigurations()),
        )
        is ConnectionSaveNetwork -> {
            require(attachment == null) { "保存网络请求不接受附件" }
            val result = runtime.androidService().execute(AndroidApiRequest(
                AndroidApiAction.WIFI_SAVE_CONFIG,
                Bundle().apply {
                    putString(AndroidApiKeys.SSID, request.name)
                    putString(AndroidApiKeys.PASSWORD, request.password)
                    putInt(AndroidApiKeys.NETWORK_ID, request.expectedId)
                },
            )).requireSuccess().getBoolean(AndroidApiKeys.RESULT)
            check(result) { "系统未保存网络配置" }
            PagedDataTransport.encode(request)
        }
        is ConnectionChangeSavedNetwork -> {
            require(attachment == null) { "修改网络请求不接受附件" }
            val result = runtime.androidService().execute(AndroidApiRequest(
                AndroidApiAction.WIFI_UPDATE_CONFIG,
                Bundle().apply {
                    putInt(AndroidApiKeys.NETWORK_ID, request.id)
                    putByteArray(AndroidApiKeys.PATCH_BYTES, encodePatch(request.patch))
                },
            )).requireSuccess().getBoolean(AndroidApiKeys.RESULT)
            check(result) { "系统拒绝更新 networkId=${request.id}" }
            PagedDataTransport.encode(request)
        }
        is ConnectionForgetSavedNetwork -> {
            require(attachment == null) { "遗忘网络请求不接受附件" }
            val result = runtime.androidService().execute(AndroidApiRequest(
                AndroidApiAction.WIFI_REMOVE_CONFIG,
                Bundle().apply { putInt(AndroidApiKeys.NETWORK_ID, request.id) },
            )).requireSuccess().getBoolean(AndroidApiKeys.RESULT)
            check(result) { "系统未删除网络配置" }
            PagedDataTransport.encode(request)
        }
        is ConnectionReadSystemWifi -> PagedDataTransport.encode(
            ConnectionSetSystemWifi(runtime.androidService().isWifiEnabled()),
        )
        is ConnectionSetSystemWifi -> {
            require(attachment == null) { "WiFi开关请求不接受附件" }
            runtime.androidService().setWifiEnabled(request.enabled)
            PagedDataTransport.encode(request)
        }
        is ConnectionRequestScan -> {
            val result = scan(runtime, world, module)
            PagedDataTransport.encode(ConnectionScanResult(result.message.takeUnless { result.success }))
        }
        else -> null
    }

    private fun encodePatch(patch: io.github.bszapp.wifitoolbox.contract.wifilist.WifiConfigPatch): ByteArray {
        val parcel = Parcel.obtain()
        return try {
            parcel.writeParcelable(patch, 0)
            parcel.marshall()
        } finally {
            parcel.recycle()
        }
    }

    private fun startWps(runtime: WorldRuntime, world: String, module: Long, input: WorldWpsStart) {
        Log.i("WorldWpsDiagnostic", "startRequested world=$world module=$module action=${input.action} ssid=${input.ssid}")
        val current = runtime.router.snapshot()
        Log.d("WorldWpsDiagnostic", "startSnapshot currentWorld=${current.worldId} requestedWorld=$world module=$module")
        require(world == current.worldId) { "世界已重新启动" }
        requireNotNull(current.modules.find { it.id == module }) { "网络连接模块已移除" }
        val scanInputs = runtime.flows.inputUuids(world, module, FlowType.SCAN)
        Log.d("WorldWpsDiagnostic", "startScanInput module=$module scanInputs=$scanInputs")
        require(scanInputs.isNotEmpty()) { "网络连接模块的SCAN输入为空" }
        require(input.action == WpsPinAction || input.action == WpsPbcAction) { "无效的WPS任务类型" }
        require(!taskStore(module).active()) { "当前模块已有运行中的任务" }
        val connectionUuid = runtime.flows.connectionUuid(
            world, module, input.managedInputId, FlowType.MANAGED)
        val managed = runtime.flows.managedFlow(world, module, connectionUuid)
        check(managed.state.value.supportsWps) { "所选MANAGED输入未提供WPS控制" }
        val providerSupported = wpsTasks.supports(module, connectionUuid)
        Log.d("WorldWpsDiagnostic", "startManagedConnection module=$module connection=$connectionUuid " +
            "providerSupported=$providerSupported providers=${wpsTasks.diagnostic(module, connectionUuid)}")
        check(providerSupported) { "当前MANAGED控制后端未提供WPS能力" }
        wpsTasks.start(
            module,
            connectionUuid,
            input,
            runtime.consumerScanState(world, module).results,
            taskStore(module),
        )
    }
}
