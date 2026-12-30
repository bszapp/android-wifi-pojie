package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.service.ManagedFlowBackend
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedEventSink
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedRequest
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedResult
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedState

/** 单个网卡管理器模块的MANAGED后端。 */
internal class CardManagedBackend(
    private val module: Long,
    private val controller: CardManagerController,
    private val ipv6: (String) -> String?,
) : ManagedFlowBackend {
    override fun accepts(endpoint: Long): Boolean =
        endpoint == module && controller.acceptsManaged(endpoint)

    override fun state(endpoint: Long): ManagedState? {
        check(accepts(endpoint)) { "MANAGED输入已移除" }
        val state = controller.state(endpoint) ?: return null
        val address = state.network?.ip?.let(ipv6) ?: return state
        return state.copy(link = state.link?.copy(ipv6 = address))
    }

    override fun execute(
        endpoint: Long,
        request: ManagedRequest,
        sink: ManagedEventSink,
    ): ManagedResult {
        check(accepts(endpoint)) { "MANAGED输入已移除" }
        return controller.execute(endpoint, request, sink)
    }

    override fun cancelWps(endpoint: Long): Boolean =
        accepts(endpoint) && controller.cancelWps(endpoint)
}

