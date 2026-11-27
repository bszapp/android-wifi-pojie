package io.github.bszapp.wifitoolbox.service

/** 网卡管理器的MONITOR输出只暴露包源状态、调频和增量包体。 */
internal class WorldMonitorBackend(
    private val router: WorldRouter,
    private val managers: WorldSupplicantPool,
) {
    interface Sink {
        fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int)
    }

    private fun manager(endpoint: Long): Long {
        check(router.validMonitorEndpoint(endpoint)) { "MONITOR输入已移除" }
        return endpoint
    }

    fun subscribe(endpoint: Long, sink: Sink): AutoCloseable = managers.observeMonitor(
        manager(endpoint),
        object : WorldSupplicantPool.MonitorFrameSink {
            override fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int) {
                sink.frame(header, bytes, offset, length)
            }
        },
    )

    fun initialize(endpoint: Long) = managers.initializeMonitor(manager(endpoint))

    fun setFrequency(endpoint: Long, frequency: Int, layout: ChannelLayout) =
        managers.setMonitorFrequency(manager(endpoint), frequency, layout)

    fun state(endpoint: Long) = managers.monitorState(manager(endpoint))

}
