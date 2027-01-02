package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.flow.MonitorChannel
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import kotlinx.parcelize.Parcelize

@Parcelize
data class CaptureParserOptions(
    val showProbeOnly: Boolean = false,
    val frameTypes: Set<String> = CaptureFrameTypes.all,
) : Parcelable {
    val includesNonManagement: Boolean get() = frameTypes.any { it !in CaptureFrameTypes.management }
    val includesData: Boolean get() = frameTypes.any { it.startsWith("data.") }

    // 已分类队列只传入当前启用的字节。还没读到的原始字节仅在全选时可以确定属于当前范围。
    fun backlogBytes(active: Long, history: Long, unread: Long): Long =
        active + (if (includesData) history else 0L) + (if (frameTypes == CaptureFrameTypes.all) unread else 0L)

    companion object {
        const val WARNING_BYTES = 1024L * 1024L
    }
}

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
    val parserOptions: CaptureParserOptions = CaptureParserOptions(),
    val backlogBytes: Long = 0L,
    val frameBytes: Map<String, Long> = emptyMap(),
    val skippedBytes: Long = 0L,
    val pointsVersion: Long = 0,
    val devicesVersion: Long = 0,
    val handshakesVersion: Long = 0,
    val recordsVersion: Long = 0,
    val disconnectionsVersion: Long = 0,
) : Parcelable

@Parcelize
data class WorldRecordUpdates(
    val range: MonitorCommunicationRange,
    val cursor: Long,
    val reset: Boolean,
    val ids: LongArray,
) : Parcelable
