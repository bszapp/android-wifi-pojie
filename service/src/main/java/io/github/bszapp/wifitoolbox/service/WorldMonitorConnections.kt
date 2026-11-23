package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.WorldAction

/** 网卡管理器的MONITOR输出只暴露控制请求、结构化状态和增量包体。 */
internal class WorldMonitorConnections(
    private val router: WorldRouter,
    private val managers: WorldSupplicantPool,
) {
    interface Sink {
        fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int)
    }

    private fun manager(route: MonitorRoute): Long {
        check(router.validMonitorRoute(route)) { "MONITOR输入已移除" }
        return route.endpoint
    }

    fun subscribe(route: MonitorRoute, sink: Sink): AutoCloseable = managers.observeMonitor(
        manager(route),
        object : WorldSupplicantPool.MonitorFrameSink {
            override fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int) {
                sink.frame(header, bytes, offset, length)
            }
        },
    )

    fun command(route: MonitorRoute, action: WorldAction, argument: String = "") {
        managers.monitorCommand(manager(route), action, argument)
    }

    fun state(route: MonitorRoute) = managers.monitorState(manager(route))
}
