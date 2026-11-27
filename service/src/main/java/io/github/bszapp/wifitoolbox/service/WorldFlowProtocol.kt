package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.task.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorChannel
import io.github.bszapp.wifitoolbox.contract.world.WorldLinkInfo
import io.github.bszapp.wifitoolbox.contract.world.WorldNetwork
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal sealed interface WorldFlow

internal data class InterfaceFlow(
    val interfaceName: String,
) : WorldFlow

internal data class ManagedState(
    val available: Boolean,
    val scanning: Boolean,
    val scanResults: List<WorldNetwork>,
    val link: WorldLinkInfo?,
    val supportsWps: Boolean,
    val supportsLocalMac: Boolean,
)

internal sealed interface ManagedCommand<out Result> {
    data object Scan : ManagedCommand<Unit>
    data class Connect(val request: ManagedConnectRequest) : ManagedCommand<ManagedResult.Connection>
    data class Disconnect(val connectionId: Int?) : ManagedCommand<Unit>
    data class Wps(val request: ManagedWpsRequest) : ManagedCommand<ManagedResult.Wps>
}

internal sealed interface ManagedEvent {
    data class Log(val timeMillis: Long, val text: String) : ManagedEvent
    data class ConnectionProgress(val value: ManagedConnectionState) : ManagedEvent
    data class WpsProgress(val value: WpsHandshakeProgress) : ManagedEvent
}

internal interface ManagedOperation<Result> {
    val events: Flow<ManagedEvent>
    suspend fun await(): Result
    fun cancel()
}

internal suspend fun <Result> ManagedOperation<Result>.awaitEvents(
    receive: (ManagedEvent) -> Unit,
): Result = coroutineScope {
    val collector = launch { events.collect(receive) }
    try {
        await()
    } catch (error: Throwable) {
        cancel()
        throw error
    } finally {
        collector.join()
    }
}

internal interface ManagedFlow : WorldFlow {
    val state: StateFlow<ManagedState>
    fun <Result> execute(command: ManagedCommand<Result>): ManagedOperation<Result>
}

internal data class MonitorChannelSetting(
    val primaryMhz: Int,
    val width: Int,
    val center0Mhz: Int,
    val center1Mhz: Int,
)

internal data class MonitorState(
    val channels: List<MonitorChannel>,
    val channel: MonitorChannelSetting?,
)

internal data class PcapRecord(
    val header: ByteArray,
    val bytes: ByteArray,
)

internal data class FlowCommandResult(
    val success: Boolean,
    val message: String?,
)

internal interface MonitorInput : AutoCloseable {
    val state: StateFlow<MonitorState>
    val packets: Flow<PcapRecord>
    suspend fun setReceiving(enabled: Boolean): FlowCommandResult
    suspend fun setChannel(value: MonitorChannelSetting): FlowCommandResult
}

internal interface MonitorFlow : WorldFlow {
    fun open(): MonitorInput
}

internal data class ScanState(
    val scanning: Boolean,
    val results: List<WorldNetwork>,
)

internal interface ScanFlow : WorldFlow {
    val state: StateFlow<ScanState>
    suspend fun scan(): FlowCommandResult
}
