package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.service.*

/** 网卡管理器的MONITOR输出只暴露包源状态、调频和增量包体。 */
internal class CardMonitorBackend(
    private val module: Long,
    private val managers: CardManagerController,
) : MonitorFlowBackend {

    override fun accepts(endpoint: Long): Boolean =
        endpoint == module && managers.acceptsMonitor(endpoint)

    private fun manager(endpoint: Long): Long {
        check(accepts(endpoint)) { "MONITOR输入已移除" }
        return endpoint
    }

    override fun subscribe(endpoint: Long): MonitorFlowBackend.Subscription =
        managers.observeMonitor(manager(endpoint))

    override fun initialize(endpoint: Long) {
        managers.initializeMonitor(manager(endpoint))
    }

    override fun setFrequency(endpoint: Long, frequency: Int, layout: MonitorChannelSetting) =
        managers.setMonitorFrequency(manager(endpoint), frequency, layout)

    override fun state(endpoint: Long): MonitorState = managers.monitorState(manager(endpoint)).let {
        MonitorState(it.channels, it.channel, it.interfaceName)
    }

}
