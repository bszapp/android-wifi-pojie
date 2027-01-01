package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import java.net.InetAddress

internal data class ListenerKey(val v6: Boolean, val transport: TransportPort)
internal data class PortLease(
    val key: ListenerKey, val target: IpSocket, val owner: Any, val order: Long,
    val manual: Boolean, var expires: Long
)

/** 供给随需求销毁。地址申请和虚拟端口登记均不需要终端。 */
internal class NetworkFlow(val router: NetworkRouter, val segment: NetworkSegment, val port: String? = null) : WorldFlow, AutoCloseable {
    var assignedAt = 0L
    var ipv4: InetAddress? = null
    var ipv6: InetAddress? = null
    var child: NetworkRouter? = null
    var radio: Any? = null
    private val mask = -1 ushr segment.ipv4.substringAfter('/').toInt()
    private val broadcast = segment.ipv4.substringBefore('/').split('.').fold(0) { n, b ->
        (n shl 8) or b.toInt()
    } or mask
    fun isGroup(target: InetAddress): Boolean {
        if (target.isMulticastAddress) return true
        if (target !is java.net.Inet4Address) return false
        val ip = target.address.fold(0) { n, b -> (n shl 8) or (b.toInt() and 255) }
        return ip == -1 || ip == broadcast
    }
    var closed = false
    @Volatile var receive: ((ByteArray) -> Boolean)? = null
    fun address(v6: Boolean) = if (v6) ipv6 else ipv4
    fun request(v4: String = "", v6: String = "") = router.request(this, v4, v6)
    fun send(bytes: ByteArray) = router.send(this, bytes)
    fun listen(protocol: Int, port: Int, v6: Boolean = false) =
        router.claim(this, ListenerKey(v6, TransportPort(protocol, port)), port, 0)
    fun unlisten(protocol: Int, port: Int, v6: Boolean = false) =
        router.release(this, ListenerKey(v6, TransportPort(protocol, port)))
    override fun close() = router.remove(this)
}

internal class NetworkOutlet(private val host: WorldModuleHost, private val port: String, private val router: NetworkRouter) {
    private var output: WorldPublishedFlow? = null
    private val clients = mutableMapOf<String, NetworkFlow>()
    private var current: NetworkSegment? = null
    val active get() = clients.isNotEmpty()
    fun update(segment: NetworkSegment?) {
        if (current != segment) {
            close()
            current = segment
        }
        if (segment?.enabled != true) return
        val pub = output ?: host.flows.publish(port, FlowType.NETWORK, host.moduleName + "/" + port).also { output = it }
        val demands = pub.demands.value
        for (id in clients.keys - demands) {
            pub.withdraw(id)
            clients.remove(id)?.close()
        }
        for (id in demands) pub.supply(id, clients.getOrPut(id) { NetworkFlow(router, segment, port) })
    }
    fun close() {
        output?.close()
        output = null
        clients.values.forEach { it.close() }
        clients.clear()
        current = null
    }
}

internal class NetworkRouter(
    private val name: String = "路由器",
    private val androidOrigin: Boolean = false,
) : AutoCloseable {
    companion object {
        // 只在内存中查表及修改包头，实际收发在锁外。
        private val lock = Any()
        private var sequence = 0L
        private fun now() = System.nanoTime() / 1_000_000
    }
    private var parent: NetworkFlow? = null
    private val androidInputs = mutableSetOf<NetworkFlow>()

    fun claimAndroidAccess(client: NetworkFlow) = synchronized(lock) {
        require(!root().androidOrigin) { "转换器输出不能回接Android网络接入器" }
        client.request()
        androidInputs.add(client)
    }

    fun releaseAndroidAccess(client: NetworkFlow) = synchronized(lock) { androidInputs.remove(client) }

    private fun hasAndroidAccess(): Boolean =
        androidInputs.isNotEmpty() || addresses.values.toSet().any { it.child?.hasAndroidAccess() == true }
    // 只有直接使用此出口的热点需要报告链路故障，局域网仍可独立运转。
    @Volatile var forwardingError: String? = null
    fun upstreamError(): String? = synchronized(lock) { parent?.router?.forwardingError }
    private val addresses = mutableMapOf<InetAddress, NetworkFlow>()
    private data class Route(val from: InetAddress, val to: InetAddress)
    private val replies = LinkedHashMap<Route, NetworkFlow>(32, .75f, true)
    private val reserved = mutableSetOf<InetAddress>()
    private val local = mutableListOf<PortLease>()
    private val table = mutableMapOf<ListenerKey, PortLease>()
    private var nextExpiry = Long.MAX_VALUE
    private data class Fragment(val inbound: Boolean, val src: InetAddress, val dst: InetAddress, val proto: Int, val id: Int)
    private data class FragmentRoute(val address: IpSocket, val expires: Long)
    private val fragments = LinkedHashMap<Fragment, FragmentRoute>()
    private fun fragment(packet: NetworkPacket, inbound: Boolean): Fragment? =
        packet.fragmentId?.let { Fragment(inbound, packet.source.ip, packet.target.ip, packet.protocol, it) }
    private fun follow(packet: NetworkPacket, key: Fragment?): Boolean {
        val route = fragments[key]?.takeIf { it.expires > now() } ?: return false
        packet.translate(requireNotNull(key).inbound, route.address)
        return true
    }
    private fun track(key: Fragment?, socket: IpSocket) {
        if (key == null) return
        if (fragments.size >= 4096) fragments.remove(fragments.keys.first())
        fragments[key] = FragmentRoute(socket, now() + 30000)
    }
    private var dns = emptyList<String>()
    fun dnsServers() = synchronized(lock) { root().dns }
    private val external = arrayOfNulls<InetAddress>(2)
    private var output: ((ByteArray) -> Boolean)? = null
    private data class ReturnKey(val key: ListenerKey, val peer: IpSocket)
    private data class Session(val inside: IpSocket, var until: Long)
    private data class ForwardReply(val inside: IpSocket, val peer: IpSocket, val protocol: Int)
    private data class Alias(val number: Int, val until: Long)
    private val forwarded = LinkedHashMap<ForwardReply, Alias>(32, .75f, true)
    private val sessions = LinkedHashMap<ReturnKey, Session>(64, 0.75f, true)
    private var sweep = 0L

    fun bind(v4: InetAddress?, v6: InetAddress?, send: ((ByteArray) -> Boolean)?, nameservers: List<String> = emptyList()) = synchronized(lock) {
        dns = nameservers
        // IPv6路由通告晚于DHCP到达，不能因此中断已建立的IPv4会话。
        if (v4 != external[0] || send == null) {
            fragments.clear()
            sessions.clear()
            forwarded.clear()
        } else if (v6 != external[1]) {
            fragments.keys.removeAll { it.src.address.size == 16 }
            sessions.keys.removeAll { it.key.v6 }
            forwarded.keys.removeAll { it.inside.ip.address.size == 16 }
        }
        external[0] = v4
        external[1] = v6
        output = send
    }

    fun status(radios: List<RouterRadio>): RouterStatus = synchronized(lock) {
        val top = root()
        val time = now()
        val wired = addresses.values.toSet().mapNotNull { flow ->
            val port = flow.port ?: return@mapNotNull null
            RouterClient(port, flow.child?.name ?: "管线设备",
                listOfNotNull(flow.ipv4?.hostAddress, flow.ipv6?.hostAddress),
                (time - flow.assignedAt) / 1000)
        }
        // Android转换器绑定的是包头转换用的内部地址，不能用来判断系统出口。
        val exit = top.external.takeUnless { top.androidOrigin }
        RouterStatus(parent?.ipv4?.hostAddress, parent?.ipv6?.hostAddress,
            exit?.get(0)?.hostAddress, exit?.get(1)?.hostAddress, top.dns.toList(), wired, radios)
    }

    fun publicIp(v6: Boolean): String? = synchronized(lock) {
        val root = root()
        (root.external[if (v6) 1 else 0] ?: parent?.address(v6))?.hostAddress
    }

    fun reserveGateways(segments: List<NetworkSegment>): Set<NetworkSegment> = synchronized(lock) {
        reserved.clear()
        val rejected = mutableSetOf<NetworkSegment>()
        for (segment in segments) {
            if (!segment.enabled) continue
            val gateways = listOf(NetworkPrefix(segment.ipv4, 32).last(), NetworkPrefix(segment.ipv6, 128).last())
            if (gateways.any { it in addresses }) rejected += segment else reserved.addAll(gateways)
        }
        rejected
    }

    private fun choose(client: NetworkFlow, v6: Boolean, requested: String): InetAddress {
        val prefix = if (v6) NetworkPrefix(client.segment.ipv6, 128) else NetworkPrefix(client.segment.ipv4, 32)
        fun free(ip: InetAddress) = ip !in reserved && (addresses[ip] == null || addresses[ip] === client)
        if (requested.isNotEmpty()) {
            val ip = numericAddress(requested)
            require(prefix.accepts(ip)) { "请求的IP不在网段内" }
            require(free(ip)) { "请求的IP已占用" }
            return ip
        }
        client.address(v6)?.takeIf { free(it) }?.let { return it }
        for (index in 1..prefix.capacity) {
            val candidate = numericAddress(prefix.address(index))
            if (free(candidate)) return candidate
        }
        error("网段地址已分配完")
    }

    fun request(client: NetworkFlow, v4: String, v6: String) = synchronized(lock) {
        check(!client.closed && client.router === this && client.segment.enabled) { "网络供给已关闭" }
        val a = choose(client, false, v4)
        val b = choose(client, true, v6)
        assign(client, a, b)
    }

    fun wireless(client: NetworkFlow, v6: Boolean, requested: String): String = synchronized(lock) {
        check(!client.closed && client.router === this && client.segment.enabled)
        val ip = choose(client, v6, requested)
        if (v6) assign(client, client.ipv4, ip) else assign(client, ip, client.ipv6)
        requireNotNull(ip.hostAddress)
    }

    fun lookup(ip: InetAddress) = synchronized(lock) { addresses[ip] }
    private fun assign(client: NetworkFlow, a: InetAddress?, b: InetAddress?) {
        if (client.ipv4 == a && client.ipv6 == b) return
        for (old in listOfNotNull(client.ipv4, client.ipv6)) if (old != a && old != b) {
            addresses.remove(old)
            local.removeAll { it.owner === client && it.target.ip == old }
            forwarded.keys.removeAll { it.inside.ip == old }
            sessions.values.removeAll { it.inside.ip == old }
            fragments.clear()
        }
        if (client.ipv4 == null && client.ipv6 == null) client.assignedAt = now()
        client.ipv4 = a
        client.ipv6 = b
        if (a != null) addresses[a] = client
        if (b != null) addresses[b] = client
        rebuild()
    }

    fun remove(client: NetworkFlow) = synchronized(lock) {
        client.child?.attach(null)
        androidInputs.remove(client)
        client.closed = true
        client.receive = null
        assign(client, null, null)
    }

    private fun root(): NetworkRouter {
        var node = this
        while (true) node = node.parent?.router ?: return node
    }

    fun attach(upstream: NetworkFlow?, v4: String = "", v6: String = ""): Unit = synchronized(lock) {
        val old = parent
        if (upstream != null) {
            var check: NetworkRouter? = upstream.router
            while (check != null) {
                require(check !== this) { "网络上游形成环路" }
                check = check.parent?.router
            }
            require(!upstream.router.root().androidOrigin || !hasAndroidAccess()) {
                "转换器输出经路由器回接Android网络接入器"
            }
            require(upstream.child == null || upstream.child === this) { "供给已连接其他热点" }
            upstream.request(v4, v6)
        }
        if (old === upstream) return@synchronized
        parent = upstream
        old?.child = null
        upstream?.child = this
        sessions.clear()
        forwarded.clear()
        fragments.clear()
        old?.router?.rebuild()
        rebuild()
    }

    fun manual(rules: List<PortForward>) = synchronized(lock) {
        val previous = local.filter { it.manual }.associateBy { it.key }
        local.removeAll { it.manual }
        for (rule in rules) {
            val ip = numericAddress(rule.destination)
            val protocol = if (rule.protocol == "TCP") 6 else 17
            val key = ListenerKey(ip.address.size == 16, TransportPort(protocol, rule.external))
            val target = IpSocket(ip, rule.internalPort)
            val order = previous[key]?.takeIf { it.target == target }?.order ?: ++sequence
            local += PortLease(key, target, this, order, true, Long.MAX_VALUE)
        }
        rebuild()
    }

    // 从叶节点向上合并，每跳只公布当前胜者。切换上游和释放映射时重新计算。
    private fun rebuild() {
        val top = root()
        val routers = mutableListOf(top)
        var index = 0
        while (index < routers.size) {
            val node = routers[index++]
            node.addresses.values.toSet().mapNotNullTo(routers) { it.child }
        }
        top.nextExpiry = Long.MAX_VALUE
        val time = now()
        for (node in routers.asReversed()) {
            val prior = node.table.toMap()
            node.table.clear()
            node.replies.entries.removeAll { it.value.closed }
            node.local.removeAll { it.expires <= time }
            fun offer(lease: PortLease) {
                val first = node.table[lease.key]
                if (first == null || (lease.manual && !first.manual) ||
                    (lease.manual == first.manual && lease.order < first.order)) node.table[lease.key] = lease
            }
            for (lease in node.local) {
                top.nextExpiry = minOf(top.nextExpiry, lease.expires)
                offer(lease)
            }
            for (flow in node.addresses.values.toSet()) {
                val child = flow.child ?: continue
                for ((key, lease) in child.table) {
                    val ip = flow.address(key.v6) ?: continue
                    offer(lease.copy(target = IpSocket(ip, key.transport.number)))
                }
            }
            if (prior != node.table) {
                node.sessions.keys.removeAll { prior[it.key] != node.table[it.key] }
                node.fragments.clear()
                node.forwarded.clear()
            }
        }
    }

    private fun expire() {
        if (now() >= root().nextExpiry) rebuild()
    }

    fun claim(client: NetworkFlow, key: ListenerKey, internal: Int, seconds: Long): Boolean = synchronized(lock) {
        if (key.transport.protocol !in listOf(6, 17) || key.transport.number !in 1..65535 ||
            internal !in 1..65535 || seconds !in 0..4294967295L) return false
        val ip = client.address(key.v6) ?: return false
        if (addresses[ip] !== client) return false
        expire()
        val until = if (seconds == 0L) Long.MAX_VALUE else now() + seconds * 1000L
        val current = table[key]
        if (current != null) {
            if (current.owner !== client || current.target.port != internal) return false
            if (root().table[key]?.owner !== client) return false
            current.expires = until
            rebuild()
            return root().table[key]?.owner === client
        }
        val lease = PortLease(key, IpSocket(ip, internal), client, ++sequence, false, until)
        local.add(lease)
        rebuild()
        if (root().table[key]?.owner === client) return true
        local.remove(lease)
        rebuild()
        false
    }

    fun mappings(client: NetworkFlow): List<PortLease> = synchronized(lock) {
        expire()
        local.filter { it.owner === client && table[it.key] === it }.map { it.copy() }
    }

    fun release(client: NetworkFlow, key: ListenerKey): Boolean = synchronized(lock) {
        val removed = local.removeAll { it.owner === client && it.key == key }
        if (removed) rebuild()
        removed
    }

    private fun peer(packet: NetworkPacket, socket: IpSocket) =
        if (packet.protocol == 6 || packet.protocol == 17) socket else socket.copy(port = 0)

    private fun prune(time: Long) {
        if (time >= sweep) {
            forwarded.values.removeAll { it.until <= time }
            sessions.values.removeAll { it.until <= time }
            sweep = time + 5000
        }
        if (sessions.size >= 65536) sessions.remove(sessions.keys.first())
    }

    private fun outward(packet: NetworkPacket, ip: InetAddress): Boolean {
        val fragment = fragment(packet, false)
        if (packet.continuation) return follow(packet, fragment)
        val time = now()
        prune(time)
        val source = packet.source
        val remote = peer(packet, packet.target)
        val mapped = table.values.firstOrNull { it.target == source && it.key.transport.protocol == packet.protocol }
        val alias = forwarded[ForwardReply(source, remote, packet.protocol)]?.takeIf { it.until > time }
        var number = alias?.number ?: mapped?.key?.transport?.number ?: source.port
        for (attempt in 0..16384) {
            val key = ListenerKey(packet.v6, TransportPort(packet.protocol, number))
            val ret = ReturnKey(key, remote)
            val session = sessions[ret]
            if ((table[key] == null || table[key]?.target == source) &&
                (session == null || session.inside == source || session.until <= time || mapped != null)) {
                sessions[ret] = Session(source, time + if (packet.protocol == 6) 7200000L else 120000L)
                val translated = IpSocket(ip, number)
                track(fragment, translated)
                packet.translate(false, translated)
                return true
            }
            if (!packet.translatable) return false
            number = 49152 + ((source.port + attempt) and 16383)
        }
        return false
    }

    private fun inward(packet: NetworkPacket): Boolean {
        val fragment = fragment(packet, true)
        if (packet.continuation) return follow(packet, fragment)
        val key = ListenerKey(packet.v6, TransportPort(packet.protocol, packet.target.port))
        val ret = ReturnKey(key, peer(packet, packet.source))
        val time = now()
        val dest = table[key]?.target ?: sessions[ret]?.takeIf { it.until > time }?.inside ?: return false
        if (addresses[dest.ip] == null) return false
        val until = time + if (packet.protocol == 6) 7200000L else 120000L
        if (table[key] == null) sessions[ret] = Session(dest, until)
        else {
            if (forwarded.size >= 65536) forwarded.remove(forwarded.keys.first())
            forwarded[ForwardReply(dest, ret.peer, packet.protocol)] = Alias(packet.target.port, until)
        }
        track(fragment, dest)
        packet.translate(true, dest)
        return true
    }

    // 普通虚拟局域网只看IP。原包交付，反向索引只指向仍属于下游的供给。
    private fun localRoute(source: NetworkFlow, packet: IpHeader): NetworkFlow? {
        val dest = packet.target
        val origin = packet.source
        var node = this
        while (true) {
            val direct = node.addresses[dest]
            if (direct != null) {
                if (direct.child != null) return null
                if (node !== this) {
                    if (node.replies.size >= 65536) node.replies.remove(node.replies.keys.first())
                    node.replies[Route(dest, origin)] = source
                }
                return direct
            }
            val key = Route(origin, dest)
            val back = node.replies[key]
            if (back != null) {
                var cursor: NetworkRouter? = back.router
                while (cursor != null && cursor !== node) cursor = cursor.parent?.router
                if (cursor === node && back.router.addresses[dest] === back) return back
                node.replies.remove(key)
            }
            node = node.parent?.router ?: return null
        }
    }

    private fun deliver(packet: NetworkPacket): ((ByteArray) -> Boolean)? {
        var node = this
        while (true) {
            val target = node.addresses[packet.target.ip] ?: return null
            val next = target.child ?: return target.receive
            if (!next.inward(packet)) return null
            node = next
        }
    }

    fun inbound(bytes: ByteArray): Boolean {
        val packet = NetworkPacket.parse(bytes) ?: return false
        val sink = synchronized(lock) {
            expire()
            if (packet.target.ip != external[if (packet.v6) 1 else 0] || !inward(packet)) return false
            deliver(packet)
        }
        return sink?.invoke(bytes) == true
    }

    // 发现报文只在本路由器同一前缀内复制。无线端按接入点去重，避免回送。
    private fun distribute(client: NetworkFlow, packet: IpHeader, bytes: ByteArray): Boolean {
        val v6 = packet.target is java.net.Inet6Address
        val sinks = synchronized(lock) {
            if (addresses[packet.source] !== client) return false
            val radios = mutableSetOf<Any>()
            client.radio?.let(radios::add)
            addresses.values.toSet().mapNotNull { peer ->
                if (peer === client || peer.child != null || peer.address(v6) == null) return@mapNotNull null
                if (v6) {
                    if (peer.segment.ipv6 != client.segment.ipv6) return@mapNotNull null
                } else if (peer.segment.ipv4 != client.segment.ipv4) return@mapNotNull null
                if (peer.radio?.let(radios::add) == false) null else peer.receive
            }
        }
        var delivered = false
        for (sink in sinks) if (sink(bytes.copyOf())) delivered = true
        return delivered
    }

    fun send(client: NetworkFlow, bytes: ByteArray): Boolean {
        val header = IpHeader.read(bytes) ?: return false
        if (client.isGroup(header.target)) return distribute(client, header, bytes)
        val sink = synchronized(lock) {
            if (addresses[header.source] !== client) return false
            val local = localRoute(client, header)
            if (local != null) {
                if (local.router === this || forwarded.isEmpty()) return@synchronized local.receive
                expire()
                val response = NetworkPacket.parse(bytes) ?: return@synchronized local.receive
                val alias = forwarded[ForwardReply(response.source, peer(response, response.target), response.protocol)]
                if (alias == null || alias.until <= now()) return@synchronized local.receive
                var hop = this
                while (hop !== local.router) {
                    val wan = hop.parent ?: return false
                    if (!hop.outward(response, wan.address(response.v6) ?: return false)) return false
                    hop = wan.router
                }
                return@synchronized local.receive
            }
            if (parent == null && output == null && header.target !in addresses) return false
            val packet = NetworkPacket.parse(bytes) ?: return false
            expire()
            var node = this
            while (packet.target.ip !in node.addresses) {
                val uplink = node.parent
                if (uplink == null) {
                    val ip = node.external[if (packet.v6) 1 else 0] ?: return false
                    if (!node.outward(packet, ip)) return false
                    return@synchronized node.output
                }
                if (!node.outward(packet, uplink.address(packet.v6) ?: return false)) return false
                node = uplink.router
            }
            node.deliver(packet)
        }
        return sink?.invoke(bytes) == true
    }

    override fun close() = synchronized(lock) {
        attach(null)
        addresses.values.toSet().forEach { it.close() }
        replies.clear()
        local.clear()
        table.clear()
        bind(null, null, null)
    }
}
