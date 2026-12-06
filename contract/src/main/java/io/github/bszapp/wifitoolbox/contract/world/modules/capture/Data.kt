package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorAccessPoint
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCaptureClearProgress
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorChannel
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationRange
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorDisconnectionRecord
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import kotlinx.parcelize.Parcelize

const val RecordingTaskSlot = "recording"
const val ClearTaskSlot = "clear"

@Parcelize
data class WorldCaptureState(
    val recording: Boolean,
    val clearProgress: MonitorCaptureClearProgress? = null,
    val bytes: Long,
    val sources: List<String>,
    val activeSources: List<String>,
    val errors: Map<String, String>,
    val accessPoints: List<MonitorAccessPoint>,
    val disconnections: List<MonitorDisconnectionRecord> = emptyList(),
    val channels: Map<String, List<MonitorChannel>>,
    val frequencies: Map<String, Int>,
    val hopping: List<String>,
    val scanning: Boolean,
    val networks: List<WorldNetwork>,
    val communicationSession: Long,
    val latestCommunicationId: Long,
) : Parcelable

@Parcelize
data class WorldRecordUpdates(
    val range: MonitorCommunicationRange,
    val cursor: Long,
    val reset: Boolean,
    val ids: LongArray,
) : Parcelable
