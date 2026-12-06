package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract

object CaptureModule : WorldModuleContract {
    override val kind = CaptureKind
    override val recipes = listOf(CaptureRecipe)
    override val inputCount = Int.MAX_VALUE
    override val outputCount = 0
    override val actions = setOf(
        RecordAction,
        StopRecordingAction,
        MonitorFrequencyAction,
        MonitorScanAction,
        MonitorHopAction,
        MonitorChannelsAction,
        ClearCaptureAction,
        ClearNonHandshakeAction,
        InterruptClearAction,
    )
}

val CaptureKind = ModuleKind("capture", "监听模式", panel = true)
val CaptureRecipe = WorldRecipe(
    "capture.capture", CaptureKind, FlowType.MONITOR, maximum = Int.MAX_VALUE,
)
val RecordAction = WorldAction("capture.record")
val StopRecordingAction = WorldAction("capture.stopRecording")
val MonitorFrequencyAction = WorldAction("capture.monitorFrequency")
val MonitorScanAction = WorldAction("capture.monitorScan")
val MonitorHopAction = WorldAction("capture.monitorHop")
val MonitorChannelsAction = WorldAction("capture.monitorChannels")
val ClearCaptureAction = WorldAction("capture.clear")
val ClearNonHandshakeAction = WorldAction("capture.clearNonHandshake")
val InterruptClearAction = WorldAction("capture.interruptClear")
