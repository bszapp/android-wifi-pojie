package io.github.bszapp.wifitoolbox.service.world.modules

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.HotspotModule
import io.github.bszapp.wifitoolbox.service.*

internal object HotspotServiceModule : WorldServiceModuleFactory {
    override val contract = HotspotModule
    override fun create(host: WorldModuleHost): WorldServiceModule = HotspotRuntime(host)
}

private class HotspotRuntime(private val host: WorldModuleHost) : WorldServiceModule {
    override val contract = HotspotModule
    private val router = NetworkRouter("路由器（${host.moduleId}）")
    private data class AccessPoint(val name: String, val edge: NetworkEdge?, val error: String?) {
        fun status(now: Long): RouterRadio {
            val sample = edge?.radioStatus() ?: return RouterRadio(name, "", "", null, null, emptyList(), error = error)
            // 即使通道完全停止上报，也要在过期时产生一次快照变化。
            val stateExpired = sample.stateStale(now)
            val clientsExpired = sample.clientsStale(now)
            return if (stateExpired == sample.stateFailed && clientsExpired == sample.clientsFailed) sample
                else sample.copy(stateFailed = stateExpired, clientsFailed = clientsExpired)
        }
    }
    @Volatile private var publishedEdges = emptyList<AccessPoint>()
    private var interfaceSources = emptySet<Pair<String, String>>()
    private val failures = mutableMapOf<String, String>()
    private val outlets = contract.outlets.map { NetworkOutlet(host, it, router) }
    private val edges = mutableMapOf<String, NetworkEdge>()
    private val pending = java.util.concurrent.ConcurrentSkipListSet<String>()

    private fun admission(mac: String, deviceName: String?) {
        if (deviceName == null) {
            if (current?.access?.whitelist == true) pending.add(mac)
            return
        }
        host.updateConfiguration { config ->
            val router = config as HotspotConfig
            val policy = router.access
            if (policy.whitelist || deviceName !in policy.names || policy.blocked.any { it.equals(mac, true) }) router
            else router.copy(access = policy.copy(blocked = policy.blocked + mac))
        }
    }

    @Volatile private var current: HotspotConfig? = null
    private var available = false
    @Volatile private var state = WorldModuleRoutingState()

    // 冷启动时没有容器操作回调。维护结束也可能是卸载或安装失败。
    override fun start() = setContainerAvailable(true)
    override fun setContainerAvailable(available: Boolean) {
        this.available = available && host.terminalManager().isContainerSystemInstalled()
    }

    override fun request(request: Parcelable, attachment: ParcelFileDescriptor?): ParcelFileDescriptor? {
        require(attachment == null)
        if (request is RetryRouterAp) {
            host.dispatch { failures.remove(request.input) }
            return PagedDataTransport.encode(request)
        }
        if (request is StartRouterPbc) {
            require(current?.accessPoints?.any { it.input == request.input && it.wps && it.segment.enabled } == true)
            val edge = publishedEdges.find { it.name == request.input }?.edge ?: error("接入点未就绪")
            val radio = edge.radioStatus()
            check(radio?.state == "ENABLED" && !radio.stateStale(System.currentTimeMillis())) { "接入点未就绪" }
            edge.startPbc()
            return PagedDataTransport.encode(request)
        }
        if (request !is ReadRouterStatus) return null
        val policy = current?.access ?: RouterAccess()
        val known = policy.allowed.mapTo(hashSetOf()) { it.lowercase() }
        val waiting = if (policy.whitelist) pending.filterNot { it in known } else emptyList()
        val now = System.currentTimeMillis()
        return RouterStatusTransport.encode(router.status(publishedEdges.map { it.status(now) }).copy(pending = waiting))
    }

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
        val sourcesByName = inputs.filter { it.type == FlowType.INTERFACE }.mapNotNull { input ->
            runCatching { input.id to host.flows.interfaceFlow("interface", input.id).interfaceName }.getOrNull()
        }.toSet()
        // 同名接口重新接入也可能来自新的供给。只解锁失败项，正常AP保持运行。
        if (interfaceSources != sourcesByName) failures.clear()
        interfaceSources = sourcesByName
        val names = sourcesByName.map { it.second }.distinct().sorted()
        // 只给已交付的网卡开启接入点，蓝图中的输入名称本身不能取得网卡。
        val connected = names.toHashSet()
        val enabled = config.accessPoints.filter { it.segment.enabled && it.input in connected }
        val active = if (available) enabled.associateBy { it.input } else emptyMap()
        val previous = current?.accessPoints?.associateBy { it.input }
        failures.keys.removeAll { it !in active || previous?.get(it) != active[it] }
        for (id in edges.keys.toList()) {
            if (id !in active || previous?.get(id) != active[id]) stopEdge(id)
        }
        if (current?.forwards != config.forwards) router.manual(config.forwards)
        outlets.forEachIndexed { i, outlet -> if (current?.outputs?.get(i) != config.outputs[i]) outlet.close() }
        val candidates = active.values.filterNot { it.input in failures }
        val rejected = router.reserveGateways(candidates.map { it.segment })
        if (!config.access.whitelist) pending.clear()
        pending.removeAll(config.access.allowed.map { it.lowercase() }.toSet())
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
        val access = config.access
        val policy = if (access.whitelist) RouterAccess(true, access.allowed) else access.copy(allowed = emptyList())
        publishedEdges = enabled.map { ap ->
            val name = ap.input
            val problem = when {
                !available -> "实体热点需要终端环境"
                ap.segment in rejected -> "网关地址已被占用"
                else -> failures[name]
            }
            if (problem != null) {
                stopEdge(name)
                return@map AccessPoint(name, null, problem)
            }
            try {
                val edge = edges.getOrPut(name) { NetworkEdge(host, router, ::admission) }
                edge.failure?.let { error(it) }
                edge.hotspot(name, ap, policy)
                edge.failure?.let { error(it) }
                AccessPoint(name, edge, null)
            } catch (e: Exception) {
                val message = e.message?.takeIf { it.isNotBlank() } ?: "接入点启动失败"
                failures[name] = message
                stopEdge(name)
                AccessPoint(name, null, message)
            }
        }
        if (edges.size != candidates.size) {
            // 启动失败的接入点无需为它的网关保留地址。其他AP可以共用同一网段。
            router.reserveGateways(edges.keys.map { active.getValue(it).segment })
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

    private fun stopEdge(name: String) {
        val edge = edges.remove(name) ?: return
        try {
            edge.close()
        } catch (e: Exception) {
            host.report("关闭接入点$name", e)
        }
    }

    override fun close() {
        edges.keys.toList().forEach(::stopEdge)
        failures.clear()
        publishedEdges = emptyList()
        outlets.forEach { it.close() }
        router.close()
    }
}
