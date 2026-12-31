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

private object SharingNotification {
    private val users = mutableSetOf<Any>()

    private fun command(start: Boolean, user: Int) {
        val pkg = "io.github.bszapp.wifitoolbox"
        val operation = if (start) "start-foreground-service" else "stopservice"
        val process = ProcessBuilder("/system/bin/am", operation, "--user", user.toString(),
            "-n", "$pkg/.NetworkSharingService").redirectErrorStream(true).start()
        if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroy()
            error("网络共享服务超时")
        }
        val output = process.inputStream.bufferedReader().use { it.readText() }
        check(process.exitValue() == 0 && "Error:" !in output && "Exception" !in output) {
            "网络共享服务启动失败，$output"
        }
    }

    private var userId = 0
    @Synchronized fun acquire(owner: Any, uid: Int) {
        if (users.isEmpty()) {
            userId = uid / 100000
            command(true, userId)
        }
        users.add(owner)
    }

    @Synchronized fun release(owner: Any) {
        if (users.remove(owner) && users.isEmpty()) runCatching { command(false, userId) }
    }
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
    private var segment: NetworkSegment? = null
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
        val config = host.configuration as? NetworkSegment
        if (lease !== control || upstream !== input || segment != config) {
            stop()
            lease = control
            upstream = input
            segment = config
            error = null
        }
        if (control == null || (if (contract.converter) config?.enabled != true else input == null)) {
            state = WorldModuleRoutingState()
            return
        }
        try {
            if (edge == null && error == null) {
                check(android.os.Process.myUid() == 0) { "Android网络控制需要root服务" }
                val app = host.terminalManager().trustedApplication()
                val binary = File(requireNotNull(app.nativeLibraryDir), "libandroidedge.so")
                input?.router?.claimAndroidAccess(input)
                fun createSession(): AndroidNetworkEdge {
                    lateinit var channel: AndroidNetworkEdge
                    channel = AndroidNetworkEdge(binary, app.uid, input, router) { message ->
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
                if (contract.converter) SharingNotification.acquire(this, app.uid)
                control.open(session)
                edge = session
                if (contract.converter) {
                    // 内部地址只用于匹配回包。实际外连由应用UID的套接字选择源地址。
                    val v4 = numericAddress("192.0.2.10")
                    val v6 = numericAddress("2001:db8::10")
                    fun bind(dns: List<String>) = router.bind(v4, v6, session::offer, dns)
                    val initial = applicationLink(app.uid)
                    bind(initial.dns)
                    dnsWorker = kotlin.concurrent.thread(name = "android-network-dns", isDaemon = true) {
                        var current = initial
                        var active = session
                        while (!Thread.currentThread().isInterrupted) {
                            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                            val link = runCatching { applicationLink(app.uid) }.getOrNull() ?: continue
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
            if (edge != null) downstream?.update(config)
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
        if (contract.converter) SharingNotification.release(this)
        downstream?.close()
        router.close()
    }

    override fun close() = stop()
}
