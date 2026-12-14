package io.github.bszapp.wifitoolbox.service.world.modules.capture

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskPhase
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskState
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.service.WorldModuleTasks
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModuleFactory
import io.github.bszapp.wifitoolbox.service.world.modules.inputState

internal object CaptureServiceModule : WorldServiceModuleFactory {
    override val contract = CaptureModule

    override fun create(host: WorldModuleHost): WorldServiceModule = CaptureRuntime(host)
}

internal interface CaptureService : WorldServiceModule {
    fun capturePool(): WorldCapturePool
}

private class CaptureRuntime(
    private val host: WorldModuleHost,
) : CaptureService {
    override val contract = CaptureModule

    override fun routingState() = contract.inputState(host.flows.inputs(CaptureInputPort.id))

    private val module = host.moduleId
    private val tasks = WorldModuleTasks(host.taskLogs())
    private val captures = WorldCapturePool(
        host.flows,
        host.terminalManager(),
        host::savedWifiConfigurations,
        host::report,
        module,
    )

    override fun capturePool(): WorldCapturePool = captures
    override fun start() = captures.start()
    override fun refresh() {
        captures.refresh()
        if (tasks.active(RecordingTaskSlot) && !captures.recording(module)) {
                val error = captures.recordingError(module)
                tasks.update(RecordingTaskSlot, error ?: "录制已结束",
                    if (error == null) WorldTaskPhase.STOPPED else WorldTaskPhase.FAILED)
        }
        if (tasks.active(ClearTaskSlot) && captures.clearProgress(module)?.isRunning != true) {
                val error = captures.recordingError(module)
                tasks.update(ClearTaskSlot, error ?: "清理已结束",
                    if (error == null) WorldTaskPhase.SUCCEEDED else WorldTaskPhase.FAILED)
        }
    }
    override fun detachInvalid() = captures.refresh()
    override fun setContainerAvailable(available: Boolean) = captures.setContainerAvailable(available)
    override fun activitySummary(): String? = captures.activitySummary()
    override fun close() {
        captures.close()
    }

    override fun removed() = Unit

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

    override fun action(action: WorldAction, argument: String, value: String): Boolean {
        if (action !in contract.actions) return false
        val operation = requireNotNull(actionLabel(action))
        val slot = when (action) {
            RecordAction -> RecordingTaskSlot
            ClearCaptureAction, ClearNonHandshakeAction -> ClearTaskSlot
            else -> null
        }
        if (slot != null && tasks.active()) return true
        if (slot != null) tasks.begin(slot, action, operation)
        val actionTaskId = tasks.currentId()
        try {
            when (action) {
                MonitorChannelsAction -> captures.initializeChannels(value)
                MonitorScanAction -> captures.scan()
                MonitorHopAction -> captures.setHopping(value, argument != "false")
                MonitorFrequencyAction -> captures.setFrequency(value, argument.toInt())
                ClearCaptureAction, ClearNonHandshakeAction, InterruptClearAction ->
                    captures.clear(action, argument)
                RecordAction -> captures.setRecording(true)
                StopRecordingAction -> captures.setRecording(false)
                else -> return false
            }
            when (action) {
                StopRecordingAction -> tasks.update(
                    RecordingTaskSlot, "已停止录制", WorldTaskPhase.STOPPED)
                InterruptClearAction -> tasks.update(
                    ClearTaskSlot, "手动中断清理", WorldTaskPhase.STOPPED)
                RecordAction -> tasks.update(RecordingTaskSlot, "录制中")
                else -> Unit
            }
            if (action != MonitorScanAction) {
                host.record(actionTaskId, "${host.moduleName}：$operation")
            }
        } catch (error: Exception) {
            if (slot != null) tasks.update(
                slot, error.message ?: "操作失败", WorldTaskPhase.FAILED)
            if (action != MonitorScanAction) {
                host.record(actionTaskId,
                    "${host.moduleName}：$operation 失败：${error.message ?: error.javaClass.simpleName}")
            }
            throw error
        }
        return true
    }

    private fun stopTask(task: WorldTaskState): Boolean =
        when (task.slot) {
            RecordingTaskSlot -> {
                captures.setRecording(false)
                tasks.update(task.slot, "已停止录制", WorldTaskPhase.STOPPED)
                true
            }
            ClearTaskSlot -> {
                val progress = captures.clearProgress(module)?.takeIf { it.isRunning }
                    ?: return false
                captures.clear(InterruptClearAction, progress.operationId.toString())
                tasks.update(task.slot, "手动中断清理", WorldTaskPhase.STOPPED)
                true
            }
            else -> false
        }

    override fun request(
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? {
        require(attachment == null) { "监听模块请求不接受附件" }
        return when (request) {
            is CaptureReadState -> PagedDataTransport.encode(captures.state())
            is CaptureReadNonHandshakeBytes -> PagedDataTransport.encode(
                CaptureLong(captures.nonHandshakeBytes()),
            )
            is CaptureReadSavedNetworks -> PagedDataTransport.encode(
                SavedWifiList(host.savedWifiConfigurations()),
            )
            is CaptureReadChanges -> PagedDataTransport.encode(
                captures.changes(request.session, request.revision),
            )
            is CaptureReadRecords -> PagedDataTransport.encode(
                captures.records(request.session, request.ranges, request.filter),
            )
            is CaptureReadUpdates -> PagedDataTransport.encode(
                captures.updates(request.after),
            )
            is CaptureSearchRecords -> PagedDataTransport.encode(
                captures.search(request.session, request.keyword, request.after, request.through),
            )
            is CaptureReadDetail -> PagedDataTransport.encode(
                captures.detail(
                    request.session,
                    request.bssid,
                    request.mac,
                    request.record,
                    request.cursor,
                    request.channel,
                ),
            )
            is CaptureExport -> captures.export()
            is CaptureExportRecord -> captures.exportRecord(
                request.bssid,
                request.device,
                request.handshake,
                request.disconnection,
                request.subtypes.toTypedArray(),
            )
            is CaptureReadTasks -> PagedDataTransport.encode(tasks.snapshot())
            is CaptureReadTask -> PagedDataTransport.encode(
                requireNotNull(tasks.task(request.taskId)) { "任务不存在" },
            )
            is CaptureStopTask -> {
                val task = requireNotNull(tasks.task(request.taskId)) { "任务不存在" }
                check(stopTask(task)) { "当前任务不能停止" }
                PagedDataTransport.encode(request)
            }
            else -> null
        }
    }
}
