package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.service.world.flow.managed.*

import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.world.flow.MonitorChannel
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldLinkInfo
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

internal sealed interface WorldFlow

internal class InterfaceFlow(private val read: () -> String) : WorldFlow {
    constructor(interfaceName: String) : this({ interfaceName })
    val interfaceName: String get() = read()
}

internal data object LogicFlow : WorldFlow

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
    val result = await()
    collector.join()
    result
}

internal interface ManagedFlow : WorldFlow {
    val upstreamName: String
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
    val interfaceName: String? = null,
)

internal data class PcapRecord(
    val header: ByteArray,
    val bytes: ByteArray,
    // 仅在当前记录交付期间有效。需要延后读取的消费者自行复制描述符。
    val file: java.io.FileDescriptor? = null,
    val payloadOffset: Long = -1L,
)

internal data class FlowCommandResult(
    val success: Boolean,
    val message: String?,
)

internal interface MonitorInput : AutoCloseable {
    val state: StateFlow<MonitorState>
    val packets: Flow<PcapRecord>
    val unreadBytes: Long get() = 0L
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
