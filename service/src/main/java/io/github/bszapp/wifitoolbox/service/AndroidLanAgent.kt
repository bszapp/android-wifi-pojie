package io.github.bszapp.wifitoolbox.service

import android.content.Context
import android.net.IpPrefix
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.NetworkAgent
import android.net.NetworkAgentConfig
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Handler
import android.os.HandlerThread
import java.net.InetAddress
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal fun NetworkFlow.cidr(v6: Boolean): String {
    val subnet = if (v6) segment.ipv6 else segment.ipv4
    return requireNotNull(address(v6)?.hostAddress) + "/" + subnet.substringAfter('/')
}

/** 作为底层网络交给系统选择。上层VPN自行决定代理哪些应用和地址。 */
internal class AndroidLanAgent private constructor(
    private val flow: NetworkFlow,
    private val interfaceName: String,
    private val agent: NetworkAgent,
    private val handler: HandlerThread,
    private var dns: List<String>,
) : AutoCloseable {
    fun updateDns() {
        val servers = flow.router.dnsServers()
        if (servers == dns) return
        agent.sendLinkProperties(properties(flow, interfaceName, servers))
        dns = servers
    }

    override fun close() {
        try { agent.unregister() } finally { handler.quitSafely() }
    }

    companion object {
        private fun properties(flow: NetworkFlow, interfaceName: String, dns: List<String>): LinkProperties {
            val link = LinkProperties()
            val type = LinkProperties::class.java
            type.getMethod("setInterfaceName", String::class.java).invoke(link, interfaceName)
            type.getMethod("setMtu", Integer.TYPE).invoke(link, 1500)
            for (v6 in listOf(false, true)) {
                val address = LinkAddress::class.java.getConstructor(String::class.java).newInstance(flow.cidr(v6))
                type.getMethod("addLinkAddress", LinkAddress::class.java).invoke(link, address)
                val prefix = IpPrefix::class.java.getConstructor(String::class.java)
                    .newInstance(if (v6) "::/0" else "0.0.0.0/0")
                val route = RouteInfo::class.java.getConstructor(IpPrefix::class.java, InetAddress::class.java,
                    String::class.java).newInstance(prefix, null, interfaceName)
                type.getMethod("addRoute", RouteInfo::class.java).invoke(link, route)
            }
            for (server in dns) type.getMethod("addDnsServer", InetAddress::class.java)
                .invoke(link, InetAddress.getByName(server))
            return link
        }

        private fun capabilities(): NetworkCapabilities {
            val type = NetworkCapabilities::class.java
            val caps = type.getConstructor().newInstance()
            type.getMethod("addTransportType", Integer.TYPE).invoke(caps, NetworkCapabilities.TRANSPORT_ETHERNET)
            val add = type.getMethod("addCapability", Integer.TYPE)
            for (key in listOf("NOT_METERED", "INTERNET", "NOT_RESTRICTED", "TRUSTED", "NOT_VPN",
                "NOT_ROAMING", "NOT_CONGESTED", "NOT_SUSPENDED", "NOT_VCN_MANAGED", "NOT_BANDWIDTH_CONSTRAINED")) {
                val field = try { type.getField("NET_CAPABILITY_$key") } catch (_: NoSuchFieldException) { continue }
                add.invoke(caps, field.getInt(null))
            }
            return caps
        }

        private fun config(): NetworkAgentConfig {
            val type = Class.forName("android.net.NetworkAgentConfig\$Builder")
            val builder = type.getConstructor().newInstance()
            type.getMethod("setLegacyType", Integer.TYPE).invoke(builder, 9)
            type.getMethod("setLegacyTypeName", String::class.java).invoke(builder, "ETHERNET")
            type.getMethod("setExplicitlySelected", java.lang.Boolean.TYPE).invoke(builder, true)
            type.getMethod("setUnvalidatedConnectivityAcceptable", java.lang.Boolean.TYPE).invoke(builder, true)
            return type.getMethod("build").invoke(builder) as NetworkAgentConfig
        }

        private fun context(): Context {
            val type = Class.forName("android.app.ActivityThread")
            val thread = type.getMethod("currentActivityThread").invoke(null)
                ?: type.getMethod("systemMain").invoke(null)
            return type.getMethod("getSystemContext").invoke(thread) as Context
        }

        fun connect(flow: NetworkFlow, interfaceName: String): AndroidLanAgent {
            val thread = HandlerThread("world-android-lan").apply { start() }
            val dns = flow.router.dnsServers()
            val init = FutureTask {
                object : NetworkAgent(context(), thread.looper, "WorldLAN", capabilities(),
                    properties(flow, interfaceName, dns), 75, config(), null) {}
            }
            try {
                Handler(thread.looper).post(init)
                val agent = init.get(5, TimeUnit.SECONDS)
                agent.register()
                try {
                    agent.markConnected()
                    return AndroidLanAgent(flow, interfaceName, agent, thread, dns)
                } catch (e: Throwable) {
                    agent.unregister()
                    throw e
                }
            } catch (e: Throwable) {
                thread.quitSafely()
                val reason = generateSequence(e) { it.cause }.last()
                throw IllegalStateException("Android网络登记失败，" + (reason.message ?: reason.javaClass.simpleName), e)
            }
        }
    }
}
