package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.flow.MonitorChannel
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import kotlinx.parcelize.Parcelize

@Parcelize
data class WorldCaptureState(
    val recording: Boolean,
    val clearProgress: MonitorCaptureClearProgress? = null,
    val bytes: Long,
    val sources: List<String>,
    val activeSources: List<String>,
    val errors: Map<String, String>,
    val accessPointCount: Int,
    val disconnectionCount: Int,
    val metadataRevision: Long,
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
