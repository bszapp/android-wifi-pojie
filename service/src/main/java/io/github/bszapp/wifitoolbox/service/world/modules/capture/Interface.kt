package io.github.bszapp.wifitoolbox.service.world.modules.capture

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskPhase
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskState
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.service.WorldRuntime
import io.github.bszapp.wifitoolbox.service.WorldModuleTasks
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import java.util.concurrent.ConcurrentHashMap

internal object CaptureServiceModule : WorldServiceModule {
    override val contract = CaptureModule

    override fun instance(runtime: WorldRuntime): WorldServiceModule = CaptureRuntime(runtime)
}

internal interface CaptureService : WorldServiceModule {
    fun capturePool(): WorldCapturePool
}

private class CaptureRuntime(private val runtime: WorldRuntime) : CaptureService {
    override val contract = CaptureModule
    private val taskStores = ConcurrentHashMap<Long, WorldModuleTasks>()
    private fun taskStore(module: Long) = taskStores.computeIfAbsent(module) {
        WorldModuleTasks(runtime.taskLogs(module))
    }
    private val captures = WorldCapturePool(
        runtime.router,
        runtime.flows,
        runtime.terminalManager(),
        runtime::savedWifiConfigurations,
        runtime::report,
    )

    override fun capturePool(): WorldCapturePool = captures
    override fun start() = captures.start()
    override fun refresh() {
        captures.refresh()
        for ((module, store) in taskStores) {
            if (store.active(RecordingTaskSlot) && !captures.recording(module)) {
                val error = captures.recordingError(module)
                store.update(RecordingTaskSlot, error ?: "录制已结束",
                    if (error == null) WorldTaskPhase.STOPPED else WorldTaskPhase.FAILED)
            }
            if (store.active(ClearTaskSlot) && captures.clearProgress(module)?.isRunning != true) {
                val error = captures.recordingError(module)
                store.update(ClearTaskSlot, error ?: "清理已结束",
                    if (error == null) WorldTaskPhase.SUCCEEDED else WorldTaskPhase.FAILED)
            }
        }
    }
    override fun detachInvalid() = captures.refresh()
    override fun setContainerAvailable(available: Boolean) = captures.setContainerAvailable(available)
    override fun activitySummary(): String? = captures.activitySummary()
    override fun close() {
        captures.close()
        taskStores.clear()
    }

    override fun removed(runtime: WorldRuntime, module: Long) {
        taskStores.remove(module)
    }

    override fun actionLabel(action: WorldAction): String? = when (action) {
        RecordAction -> "开始录制"
        StopRecordingAction -> "停止录制"
        MonitorChannelsAction -> "读取监听信道"
        MonitorScanAction -> "监听扫描"
        MonitorHopAction -> "设置自动跳频"
        MonitorFrequencyAction -> "设置监听频率"
        ClearCaptureAction -> "清空录制"
        ClearNonHandshakeAction -> "清空非握手数据"
        InterruptClearAction -> "中断清理"
        else -> null
    }

    override fun logsAction(action: WorldAction): Boolean = false

    override fun action(runtime: WorldRuntime, world: String, module: Long, action: WorldAction,
        argument: String, value: String): Boolean {
        if (action !in contract.actions) return false
        val operation = requireNotNull(actionLabel(action))
        val slot = when (action) {
            RecordAction -> RecordingTaskSlot
            ClearCaptureAction, ClearNonHandshakeAction -> ClearTaskSlot
            else -> null
        }
        if (slot != null && taskStore(module).active()) return true
        if (slot != null) taskStore(module).begin(slot, action, operation)
        val actionTaskId = taskStore(module).currentId()
        try {
            when (action) {
                MonitorChannelsAction -> captures.initializeChannels(world, module, value)
                MonitorScanAction -> captures.scan(world, module)
                MonitorHopAction -> captures.setHopping(world, module, value, argument != "false")
                MonitorFrequencyAction -> captures.setFrequency(world, module, value, argument.toInt())
                ClearCaptureAction, ClearNonHandshakeAction, InterruptClearAction ->
                    captures.clear(world, module, action, argument)
                RecordAction -> captures.setRecording(world, module, true)
                StopRecordingAction -> captures.setRecording(world, module, false)
                else -> return false
            }
            when (action) {
                StopRecordingAction -> taskStore(module).update(
                    RecordingTaskSlot, "已停止录制", WorldTaskPhase.STOPPED)
                InterruptClearAction -> taskStore(module).update(
                    ClearTaskSlot, "手动中断清理", WorldTaskPhase.STOPPED)
                RecordAction -> taskStore(module).update(RecordingTaskSlot, "录制中")
                else -> Unit
            }
            if (action != MonitorScanAction) {
                runtime.record(module, actionTaskId,
                    "${runtime.router.snapshot().modules.first { it.id == module }.name}：$operation")
            }
        } catch (error: Exception) {
            if (slot != null) taskStore(module).update(
                slot, error.message ?: "操作失败", WorldTaskPhase.FAILED)
            if (action != MonitorScanAction) {
                val name = runtime.router.snapshot().modules.firstOrNull { it.id == module }?.name ?: "监听模式"
                runtime.record(module, actionTaskId,
                    "$name：$operation 失败：${error.message ?: error.javaClass.simpleName}")
            }
            throw error
        }
        return true
    }

    private fun stopTask(world: String, module: Long, task: WorldTaskState): Boolean =
        when (task.slot) {
            RecordingTaskSlot -> {
                captures.setRecording(world, module, false)
                taskStore(module).update(task.slot, "已停止录制", WorldTaskPhase.STOPPED)
                true
            }
            ClearTaskSlot -> {
                val progress = captures.clearProgress(module)?.takeIf { it.isRunning }
                    ?: return false
                captures.clear(world, module, InterruptClearAction, progress.operationId.toString())
                taskStore(module).update(task.slot, "手动中断清理", WorldTaskPhase.STOPPED)
                true
            }
            else -> false
        }

    override fun request(
        runtime: WorldRuntime,
        world: String,
        module: Long,
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? {
        require(attachment == null) { "监听模块请求不接受附件" }
        return when (request) {
            is CaptureReadState -> PagedDataTransport.encode(captures.state(world, module))
            is CaptureReadNonHandshakeBytes -> PagedDataTransport.encode(
                CaptureLong(captures.nonHandshakeBytes(world, module)),
            )
            is CaptureReadSavedNetworks -> PagedDataTransport.encode(
                SavedWifiList(runtime.savedWifiConfigurations()),
            )
            is CaptureReadChanges -> PagedDataTransport.encode(
                captures.changes(world, module, request.session, request.revision),
            )
            is CaptureReadRecords -> PagedDataTransport.encode(
                captures.records(world, module, request.session, request.ranges, request.filter),
            )
            is CaptureReadUpdates -> PagedDataTransport.encode(
                captures.updates(world, module, request.after),
            )
            is CaptureSearchRecords -> PagedDataTransport.encode(
                captures.search(world, module, request.session, request.keyword, request.after, request.through),
            )
            is CaptureReadDetail -> PagedDataTransport.encode(
                captures.detail(
                    world,
                    module,
                    request.session,
                    request.bssid,
                    request.mac,
                    request.record,
                    request.cursor,
                    request.channel,
                ),
            )
            is CaptureExport -> captures.export(world, module)
            is CaptureExportRecord -> captures.exportRecord(
                world,
                module,
                request.bssid,
                request.device,
                request.handshake,
                request.disconnection,
                request.subtypes.toTypedArray(),
            )
            is CaptureReadTasks -> PagedDataTransport.encode(taskStore(module).snapshot())
            is CaptureReadTask -> PagedDataTransport.encode(
                requireNotNull(taskStore(module).task(request.taskId)) { "任务不存在" },
            )
            is CaptureStopTask -> {
                val task = requireNotNull(taskStore(module).task(request.taskId)) { "任务不存在" }
                check(stopTask(world, module, task)) { "当前任务不能停止" }
                PagedDataTransport.encode(request)
            }
            else -> null
        }
    }
}
