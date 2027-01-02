package io.github.bszapp.wifitoolbox.service.world.modules.capture

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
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
    private val captures = WorldCapturePool(
        host.flows,
        host.terminalManager(),
        host::savedWifiConfigurations,
        host::report,
        module,
        host::notifyChanged,
    )

    private val deauth = WorldCaptureDeauth(
        flows = host.flows,
        executable = {
            val nativeDirectory = requireNotNull(host.terminalManager().trustedApplication().nativeLibraryDir) {
                "系统安装记录缺少原生库目录"
            }
            java.io.File(nativeDirectory, "libaireplay.so")
        },
        portId = CaptureInputPort.id,
        onPrepareChannel = captures::disableHopping,
        onChanged = host::notifyChanged,
    )

    override fun capturePool(): WorldCapturePool = captures
    override fun start() = captures.start()
    override fun refresh() = captures.refresh()
    override fun detachInvalid() = captures.refresh()
    override fun setContainerAvailable(available: Boolean) {
        if (!available) deauth.stop()
        captures.setContainerAvailable(available)
    }
    override fun activitySummary(): String? = listOfNotNull(
        captures.activitySummary(),
        deauth.state().takeIf { it.running }?.let { "监听模式（$module）无线注入执行中" },
    ).joinToString("，").ifEmpty { null }
    override fun close() {
        deauth.close()
        captures.close()
    }

    override fun removed() {
        deauth.stop()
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

    override fun action(action: WorldAction, argument: String, value: String): Boolean {
        if (action !in contract.actions) return false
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
        host.notifyChanged()
        return true
    }

    override fun request(
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? {
        require(attachment == null) { "监听模块请求不接受附件" }
        return when (request) {
            is CaptureParserOptions -> {
                captures.configure(request)
                PagedDataTransport.encode(captures.state())
            }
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
            is CaptureReadAccessPoints -> PagedDataTransport.encode(
                captures.accessPoints(request.session, request.after),
            )
            is CaptureReadDevices -> PagedDataTransport.encode(
                captures.devices(request.session, request.bssid, request.after),
            )
            is CaptureReadHandshakes -> PagedDataTransport.encode(
                captures.handshakes(request.session, request.bssid, request.mac, request.after),
            )
            is CaptureReadDisconnections -> PagedDataTransport.encode(
                captures.disconnections(request.session, request.after),
            )
            is CaptureReadWindow -> PagedDataTransport.encode(captures.window(request))
            is CaptureReadOptions -> PagedDataTransport.encode(captures.options(request))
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
            is CaptureReadDeauthState -> PagedDataTransport.encode(deauth.state())
            is CaptureReadMonitorInputs -> PagedDataTransport.encode(
                CaptureMonitorInputs(deauth.monitorInputs()),
            )
            is CaptureStartDeauth -> PagedDataTransport.encode(
                CaptureBoolean(deauth.start(request.request)),
            )
            is CaptureStopDeauth -> PagedDataTransport.encode(
                CaptureBoolean(deauth.stop()),
            )
            else -> null
        }
    }
}
