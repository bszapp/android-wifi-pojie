package io.github.bszapp.wifitoolbox.service.world.modules

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import io.github.bszapp.wifitoolbox.service.*
import java.io.File

internal object AndroidControlService : WorldServiceModuleFactory {
    override val contract = AndroidControlModule
    override fun create(host: WorldModuleHost) = object : WorldServiceModule {
        override val contract = AndroidControlModule
        private var output: WorldPublishedFlow? = null
        override fun start() {
            output = host.flows.publish("control", FlowType.ANDROID_CONTROL, FlowType.ANDROID_CONTROL.label)
        }
        override fun refresh() {
            val flow = output ?: return
            val requested = flow.demands.value
            val supplied = flow.suppliedDemandIds
            (supplied - requested).forEach(flow::withdraw)
            (requested - supplied).forEach { flow.supply(it, AndroidControlFlow()) }
        }
        override fun routingState() = WorldModuleRoutingState(
            status = ModuleStatus.WORKING, recipe = contract.recipes.single())
        override fun close() { output?.close() }
    }
}

internal object AndroidAccessService : WorldServiceModuleFactory {
    override val contract = NetworkAccessModule
    override fun create(host: WorldModuleHost): WorldServiceModule = DeviceRuntime(host, contract)
}

internal object AndroidConverterService : WorldServiceModuleFactory {
    override val contract = NetworkConverterModule
    override fun create(host: WorldModuleHost): WorldServiceModule = DeviceRuntime(host, contract)
}

private class DeviceRuntime(
    private val host: WorldModuleHost,
    override val contract: AndroidNetworkDevice,
) : WorldServiceModule {
    private val router = NetworkRouter(contract.kind.label, androidOrigin = contract.converter)
    private val downstream = if (contract.converter) NetworkOutlet(host, "network", router) else null
    private var lease: AndroidControlFlow? = null
    private var upstream: NetworkFlow? = null
    private var edge: AndroidNetworkEdge? = null
    private var configuration: WorldConfiguration? = null
    private var error: String? = null
    private var dnsWorker: Thread? = null
    @Volatile private var state = WorldModuleRoutingState()
    override fun routingState() = state

    override fun refresh() {
        val control = host.flows.inputs("control").singleOrNull()?.takeIf { it.type == FlowType.ANDROID_CONTROL }
            ?.let { runCatching { host.flows.androidControl("control", it.id) }.getOrNull() }
        val input = if (contract.converter) null else host.flows.inputs("network").singleOrNull()
            ?.takeIf { it.type == FlowType.NETWORK }
            ?.let { runCatching { host.flows.networkFlow("network", it.id) }.getOrNull() }
        val config = host.configuration
        if (lease !== control || upstream !== input || configuration != config) {
            stop()
            lease = control
            upstream = input
            configuration = config
            error = null
        }
        val converterConfig = config as? NetworkConverterConfig
        if (control == null || (if (contract.converter) converterConfig?.enabled != true else input == null)) {
            state = WorldModuleRoutingState()
            return
        }
        try {
            if (edge == null && error == null) {
                check(android.os.Process.myUid() == 0) { "Android网络控制需要root服务" }
                val app = host.terminalManager().trustedApplication()
                val serviceApk = File(requireNotNull(app.sourceDir))
                val targetUid = if (contract.converter) {
                    requireExistingUid(requireNotNull(converterConfig).uid)
                } else app.uid
                val interfaceName = if (contract.converter) {
                    DEFAULT_NETWORK_ACCESS_INTERFACE
                } else {
                    (config as? NetworkAccessConfig)?.interfaceName ?: DEFAULT_NETWORK_ACCESS_INTERFACE
                }
                input?.router?.claimAndroidAccess(input)
                fun createSession(): AndroidNetworkEdge {
                    lateinit var channel: AndroidNetworkEdge
                    channel = AndroidNetworkEdge(serviceApk, targetUid, input, router, interfaceName) { message ->
                        host.dispatch {
                            if (edge === channel) {
                                stop()
                                error = message
                            }
                        }
                    }
                    return channel
                }
                var session = createSession()
                control.open(session)
                edge = session
                if (contract.converter) {
                    // 内部地址只用于匹配回包。实际外连由目标UID降权后的套接字选择源地址。
                    val v4 = numericAddress("192.0.2.10")
                    val v6 = numericAddress("2001:db8::10")
                    fun bind(dns: List<String>) = router.bind(v4, v6, session::offer, dns)
                    val initial = applicationLink(targetUid)
                    bind(initial.dns)
                    dnsWorker = kotlin.concurrent.thread(name = "android-network-dns", isDaemon = true) {
                        var current = initial
                        var active = session
                        while (!Thread.currentThread().isInterrupted) {
                            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                            val link = runCatching { applicationLink(targetUid) }.getOrNull() ?: continue
                            if (link == current) continue
                            val changed = link.network != current.network
                            current = link
                            host.dispatch {
                                if (edge !== active) return@dispatch
                                try {
                                    if (changed) {
                                        // VPN切换后，已连接的TCP和UDP套接字仍关联原网络。
                                        control.release(active)
                                        router.bind(null, null, null)
                                        session = createSession()
                                        control.open(session)
                                        edge = session
                                        active = session
                                    }
                                    bind(link.dns)
                                } catch (e: Exception) {
                                    stop()
                                    error = e.message ?: "切换应用网络失败"
                                }
                            }
                        }
                    }
                }
            }
            edge?.refreshNetwork()
            if (edge != null) downstream?.update(
                converterConfig?.let { NetworkSegment(it.ipv4, it.ipv6, it.enabled) })
        } catch (e: Exception) {
            stop()
            error = e.message ?: "Android网络启动失败"
        }
        state = WorldModuleRoutingState(available = edge != null, error = error,
            recipe = contract.recipes.single(), status = if (error != null) ModuleStatus.ERROR else ModuleStatus.WORKING)
    }

    private fun stop() {
        dnsWorker?.interrupt()
        dnsWorker = null
        edge?.let { lease?.release(it) }
        edge = null
        upstream?.let { it.router.releaseAndroidAccess(it) }
        downstream?.close()
        router.close()
    }

    override fun close() = stop()
}
