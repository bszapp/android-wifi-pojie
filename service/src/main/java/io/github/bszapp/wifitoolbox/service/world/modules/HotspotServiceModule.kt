package io.github.bszapp.wifitoolbox.service.world.modules

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.HotspotModule
import io.github.bszapp.wifitoolbox.service.*

internal object HotspotServiceModule : WorldServiceModuleFactory {
    override val contract = HotspotModule
    override fun create(host: WorldModuleHost): WorldServiceModule = HotspotRuntime(host)
}

private class HotspotRuntime(private val host: WorldModuleHost) : WorldServiceModule {
    override val contract = HotspotModule
    private val router = NetworkRouter()
    private val outlets = contract.outlets.map { NetworkOutlet(host, it, router) }
    private val edges = mutableMapOf<String, NetworkEdge>()
    private var current: HotspotConfig? = null
    private var available = false
    @Volatile private var state = WorldModuleRoutingState()

    override fun setContainerAvailable(available: Boolean) { this.available = available }
    override fun routingState(): WorldModuleRoutingState {
        val snapshot = state
        val fault = router.upstreamError() ?: return snapshot
        return snapshot.copy(status = ModuleStatus.ERROR, outputName = null,
            error = listOfNotNull(snapshot.error, "上游网络转发失败，$fault").joinToString("，"))
    }

    override fun refresh() {
        val config = host.configuration as HotspotConfig
        val errors = mutableListOf<String>()
        val inputs = host.flows.inputs("interface")
        if (inputs.any { it.type != FlowType.INTERFACE }) errors += "网卡入口只接收网卡接口流"
        val names = inputs.filter { it.type == FlowType.INTERFACE }.mapNotNull { input ->
            runCatching { host.flows.interfaceFlow("interface", input.id).interfaceName }.getOrNull()
        }.distinct().sorted()
        // 只给已交付的网卡开启接入点，蓝图中的输入名称本身不能取得网卡。
        val enabled = config.accessPoints.filter { it.segment.enabled && it.input in names }
        val active = if (available) enabled.associateBy { it.input } else emptyMap()
        for (id in edges.keys.toList()) {
            if (id !in active || current?.accessPoints?.firstOrNull { it.input == id } != active[id])
                edges.remove(id)?.close()
        }
        if (current?.forwards != config.forwards) router.manual(config.forwards)
        outlets.forEachIndexed { i, outlet -> if (current?.outputs?.get(i) != config.outputs[i]) outlet.close() }
        val rejected = router.reserveGateways(active.values.map { it.segment })
        current = config
        outlets.forEachIndexed { i, outlet -> outlet.update(config.outputs[i]) }
        val sources = host.flows.inputs("wan")
        val upstream = sources.singleOrNull()?.let { runCatching { host.flows.networkFlow("wan", it.id) }.getOrNull() }
        if (sources.size > 1) errors += "只能连接一个上游"
        runCatching {
            router.attach(upstream, if (config.fixed) config.requestedV4 else "", if (config.fixed) config.requestedV6 else "")
        }.onFailure {
            router.attach(null)
            errors += it.message ?: "上游地址申请失败"
        }
        if (!available && enabled.isNotEmpty()) errors += "实体热点需要终端环境"
        for ((name, ap) in active) {
            if (ap.segment in rejected) {
                edges.remove(name)?.close()
                errors += "${name}的网关地址已被占用"
                continue
            }
            val edge = edges.getOrPut(name) { NetworkEdge(host, router) }
            edge.hotspot(name, ap)
            edge.failure?.let { errors += "${name}，$it" }
        }
        state = WorldModuleRoutingState(interfaceInputs = names,
            outputName = if (errors.isEmpty()) upstream?.ipv4?.hostAddress else null,
            recipe = contract.recipes.single(), error = errors.takeIf { it.isNotEmpty() }?.joinToString("，"),
            status = when {
                errors.isNotEmpty() -> ModuleStatus.ERROR
                edges.isNotEmpty() || outlets.any { it.active } -> ModuleStatus.WORKING
                else -> ModuleStatus.IDLE
            })
    }

    override fun close() {
        edges.values.forEach { it.close() }
        edges.clear()
        outlets.forEach { it.close() }
        router.close()
    }
}
