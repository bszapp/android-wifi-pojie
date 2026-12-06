package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedEventSink
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedRequest
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedResult
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedState

/** MANAGED提供端只实现标准化状态、命令、事件和取消。 */
internal interface ManagedFlowBackend {
    fun accepts(endpoint: Long): Boolean
    fun state(endpoint: Long): ManagedState?
    fun execute(endpoint: Long, request: ManagedRequest, sink: ManagedEventSink): ManagedResult
    fun cancelWps(endpoint: Long): Boolean
}

/** MONITOR提供端只实现标准化状态、调频和包体订阅。 */
internal interface MonitorFlowBackend {
    interface Sink {
        fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int)
    }

    fun accepts(endpoint: Long): Boolean
    fun subscribe(endpoint: Long, sink: Sink): AutoCloseable
    fun initialize(endpoint: Long)
    fun setFrequency(
        endpoint: Long,
        frequency: Int,
        layout: MonitorChannelSetting,
    ): MonitorChannelSetting
    fun state(endpoint: Long): MonitorState
}
