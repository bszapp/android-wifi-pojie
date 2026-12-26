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
    /** 读取进度属于本订阅。stop冻结末尾，剩余完整记录仍可读到finished。 */
    interface Subscription : AutoCloseable {
        val finished: Boolean
        val unreadBytes: Long
        fun read(): PcapRecord?
        fun stop()
    }

    fun accepts(endpoint: Long): Boolean
    fun subscribe(endpoint: Long): Subscription
    fun initialize(endpoint: Long)
    fun setFrequency(
        endpoint: Long,
        frequency: Int,
        layout: MonitorChannelSetting,
    ): MonitorChannelSetting
    fun state(endpoint: Long): MonitorState
}
