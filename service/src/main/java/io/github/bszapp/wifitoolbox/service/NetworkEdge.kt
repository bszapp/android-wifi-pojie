package io.github.bszapp.wifitoolbox.service

import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedNetwork
import io.github.bszapp.wifitoolbox.service.world.modules.WorldModuleHost
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileDescriptor
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import kotlin.concurrent.thread

/** 仅在实体边界创建。控制FIFO传入会话参数，双向二进制FIFO传送整包及少量请求响应。 */
internal class NetworkEdge(private val host: WorldModuleHost, private val router: NetworkRouter,
                           private val admission: (String, String?) -> Unit = { _, _ -> }) : AutoCloseable {
    private var key: String? = null
    @Volatile private var running: Session? = null
    fun radioStatus(): RouterRadio? = running?.radio
    @Volatile var failure: String? = null
        private set

    @Volatile private var stationAddresses: Pair<String, String?>? = null
    private var forwarding = false

    fun stationIpv6(ip: String): String? = stationAddresses?.takeIf { it.first == ip }?.second

    fun station(name: String?, network: ManagedNetwork?, active: Boolean) {
        if (name == null || network == null) return close()
        val config = JSONObject().put("mode", "station").put("iface", name).put("ip", network.ip)
            .put("prefix", network.prefix).put("gateway", network.gateway).put("owned", network.owned)
            .put("dns", JSONArray(network.dns))
        // WiFi关联期间持续发现IPv6。增减下游只切换转发，保留同一IPv6地址。
        if (forwarding != active && failure != null) close()
        start(config, null, active)
        if (forwarding != active) {
            val change = JSONObject().put("op", "forward").put("active", active)
            if (running?.enqueue(change.toString().toByteArray(), true) == true) forwarding = active
        }
    }

    fun startPbc() {
        val session = checkNotNull(running) { "接入点未启动" }
        val token = UUID.randomUUID().toString()
        val result = ArrayBlockingQueue<Boolean>(1)
        session.pbc[token] = result
        try {
            session.command(JSONObject().put("op", "pbc").put("token", token))
            check(result.poll(4, java.util.concurrent.TimeUnit.SECONDS) == true) { "接入点未能开始配网" }
        } finally {
            session.pbc.remove(token)
        }
    }

    private var lastPolicy: RouterAccess? = null
    fun hotspot(name: String, config: WirelessAccessPoint, policy: RouterAccess) {
        require(name == config.input && config.segment.enabled)
        val access = JSONObject().put("whitelist", policy.whitelist)
            .put("blocked", JSONArray(policy.blocked.map { it.lowercase() }))
            .put("allowed", JSONArray(policy.allowed.map { it.lowercase() }))
            .put("names", JSONArray(policy.names))
        val settings = JSONObject().put("mode", "ap").put("iface", name).put("ssid", config.ssid)
            .put("channel", config.channel).put("password", config.passphrase)
            .put("band", if (config.band == HotspotBand.BAND_5) "a" else "g").put("auth", config.auth.name)
            .put("mac", config.mac).put("wps", config.wps).put("pin", config.pin)
            .put("wpsLockDisabled", config.wpsLockDisabled).put("wpsRandomDefect", config.wpsRandomDefect)
            .put("v4", config.segment.ipv4).put("v6", config.segment.ipv6).put("whitelist", policy.whitelist)
        val signature = settings.toString()
        if (signature == key && failure == null) {
            if (lastPolicy != policy) running?.command(JSONObject().put("op", "access").put("access", access))
        } else start(settings.put("access", access), config.segment, signature = signature)
        lastPolicy = policy
    }

    private fun start(config: JSONObject, segment: NetworkSegment?, active: Boolean = true, signature: String = config.toString()) {
        if (key == signature) return
        close()
        key = signature
        val session = Session(segment, config.getString("iface"))
        running = session
        try {
            forwarding = active
            session.start(config.put("forward", active).toString())
        } catch (e: Exception) {
            session.close()
            failure = e.message ?: "网卡通道启动失败"
        }
    }

    override fun close() {
        val old = running
        running = null
        key = null
        old?.close()
        failure = null
    }

    private inner class Session(val segment: NetworkSegment?, val inputName: String) {
        val pbc = java.util.concurrent.ConcurrentHashMap<String, ArrayBlockingQueue<Boolean>>()
        fun command(value: JSONObject) {
            val bytes = value.toString().toByteArray()
            check(!stopped && bytes.size <= 65535 && enqueue(bytes, true)) { "接入点控制通道忙" }
        }

        val clients = mutableMapOf<String, NetworkFlow>()
        private val gateway = GatewaySoap { query ->
            mappingRequest(router, query) { segment != null && it.segment === segment && it in clients.values }
        }
        val packets = ArrayBlockingQueue<ByteArray>(512)
        val commands = ArrayBlockingQueue<ByteArray>(64)
        val ready = java.util.concurrent.Semaphore(0)
        fun enqueue(bytes: ByteArray, command: Boolean = false): Boolean {
            if (stopped || !(if (command) commands else packets).offer(bytes)) return false
            ready.release()
            return true
        }
        val descriptors = mutableListOf<FileDescriptor>()
        val id = UUID.randomUUID().toString()
        var dir: File? = null
        var terminal: Long? = null
        var worker: Thread? = null
        @Volatile var stopped = false

        fun start(config: String) {
            val manager = host.terminalManager()
            val path = File(manager.rootfsPathForFifo(), "tmp/wlantool-ipc/$id")
            check(path.mkdirs())
            dir = path
            Os.chmod(path.path, 448)
            fun fifo(name: String): FileDescriptor {
                val file = File(path, name)
                Os.mkfifo(file.path, 384)
                return Os.open(file.path, OsConstants.O_RDWR or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
                    .also { descriptors += it }
            }
            val control = fifo("control")
            val from = fifo("rx")
            val to = fifo("tx")
            val mode = if (segment == null) "station" else "hotspot"
            terminal = manager.createNetworkEdge(mode, id) { _, code ->
                if (!stopped) fail("网卡通道已退出($code)")
            }
            worker = thread(name = "network-edge-$id", isDaemon = true) {
                try {
                    val bytes = (config + "\n").toByteArray()
                    val poll = arrayOf(StructPollfd().also { it.fd = control; it.events = OsConstants.POLLOUT.toShort() })
                    var offset = 0
                    while (!stopped && offset < bytes.size) {
                        try {
                            offset += Os.write(control, bytes, offset, bytes.size - offset)
                        } catch (e: android.system.ErrnoException) {
                            if (e.errno != OsConstants.EAGAIN) throw e
                            Os.poll(poll, 100)
                        }
                    }
                    if (stopped) return@thread
                    transfer(from, to)
                } catch (e: Exception) {
                    if (!stopped) fail(e.message ?: "网络通道异常")
                }
            }
        }

        private fun fail(message: String) {
            host.dispatch {
                if (running === this && !stopped) {
                    failure = message
                    close()
                }
            }
        }

        private fun transfer(from: FileDescriptor, to: FileDescriptor) {
            val writer = thread(name = "network-edge-tx", isDaemon = true) {
                val buffer = ByteArray(81922)
                val poll = arrayOf(StructPollfd().also { it.fd = to; it.events = OsConstants.POLLOUT.toShort() })
                try {
                    while (!stopped) {
                        ready.acquire()
                        var size = 0
                        do {
                            val packet = commands.poll() ?: packets.remove()
                            buffer[size++] = (packet.size ushr 8).toByte()
                            buffer[size++] = packet.size.toByte()
                            packet.copyInto(buffer, size)
                            size += packet.size
                        } while (size < 16384 && ready.tryAcquire())
                        var offset = 0
                        while (offset < size && !stopped) {
                            try {
                                offset += Os.write(to, buffer, offset, size - offset)
                            } catch (e: android.system.ErrnoException) {
                                if (e.errno != OsConstants.EAGAIN) throw e
                                Os.poll(poll, 100)
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    // 会话关闭时唤醒队列。
                } catch (e: Exception) {
                    if (!stopped) fail(e.message ?: "网络写入失败")
                }
            }
            try {
                readPackets(from)
            } finally {
                writer.interrupt()
                writer.join(500)
            }
        }

        private fun readPackets(from: FileDescriptor) {
            val input = StructPollfd().also { it.fd = from; it.events = OsConstants.POLLIN.toShort() }
            val fds = arrayOf(input)
            val buffer = ByteArray(131080)
            var count = 0
            while (!stopped) {
                if (Os.poll(fds, 100) == 0) continue
                if (input.revents.toInt() and OsConstants.POLLIN == 0) continue
                count += Os.read(from, buffer, count, buffer.size - count)
                var pos = 0
                while (pos + 2 <= count) {
                    val size = (buffer[pos].toInt() and 255) * 256 + (buffer[pos+1].toInt() and 255)
                    if (pos + size + 2 > count) break
                    val frame = buffer.copyOfRange(pos + 2, pos + size + 2)
                    pos += size + 2
                    if (frame.isEmpty()) continue
                    if (frame[0] == 123.toByte()) {
                        val query = JSONObject(String(frame, Charsets.UTF_8))
                        val reply = runCatching { control(query) }.getOrElse { JSONObject().put("error", it.message ?: "请求失败") }
                        if (query.has("id")) enqueue(reply.put("id", query.getInt("id")).toString().toByteArray(), true)
                    } else if (segment == null) router.inbound(frame)
                    else IpHeader.read(frame)?.let { router.lookup(it.source)?.takeIf { f -> f in clients.values }?.send(frame) }
                }
                buffer.copyInto(buffer, 0, pos, count)
                count -= pos
            }
        }

        @Volatile var radio = RouterRadio(inputName, "", "", null, null, emptyList())
        private var stationBatch: MutableList<RouterClient>? = null

        // 两类消息都由此会话的FIFO读线程合并。只有完整批次才能替换上一份设备列表。
        private fun readStations(q: JSONObject) {
            if (q.getBoolean("first")) stationBatch = mutableListOf()
            val stations = checkNotNull(stationBatch)
            val rows = q.getJSONArray("clients")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val ips = row.getJSONArray("ips")
                stations += RouterClient(inputName, row.getString("name"), List(ips.length()) { ips.getString(it) },
                    row.optString("seconds").toLongOrNull(), row.getString("mac"),
                    row.optString("signal").toIntOrNull(), row.getBoolean("online"))
            }
            if (q.getBoolean("last")) {
                radio = radio.copy(clients = stations.toList(), clientsUpdatedAt = System.currentTimeMillis(),
                    clientsFailed = false)
                stationBatch = null
            }
        }

        private fun control(q: JSONObject): JSONObject {
            val reply = JSONObject()
            when (q.getString("op")) {
                "radio" -> radio = radio.copy(state = q.getString("state"), mac = q.getString("mac"),
                    channel = q.optString("channel").toIntOrNull(), frequency = q.optString("freq").toIntOrNull(),
                    pbc = q.optString("pbc", radio.pbc), stateUpdatedAt = System.currentTimeMillis(), stateFailed = false)
                "radioFailed" -> radio = radio.copy(stateFailed = true)
                "stations", "stationsFailed" -> try {
                    if (q.getString("op") == "stations") readStations(q) else {
                        stationBatch = null
                        radio = radio.copy(clientsFailed = true)
                    }
                } catch (_: Exception) {
                    stationBatch = null
                    radio = radio.copy(clientsFailed = true)
                }
                "pbcResult" -> pbc[q.getString("token")]?.offer(q.getBoolean("ok"))
                "rejected", "blockedName" -> if (running === this && segment != null) {
                    val mac = q.getString("mac").lowercase()
                    if (validRouterMac(mac)) admission(mac, q.optString("name").takeIf { it.isNotBlank() })
                }
                "error" -> fail(q.getString("reason"))
                "link" -> {
                    check(segment == null)
                    val ipv4 = q.getString("v4")
                    val ipv6 = q.optString("v6").takeIf { it.isNotEmpty() }
                    router.bind(numericAddress(ipv4), ipv6?.let(::numericAddress), { enqueue(it) },
                        q.optJSONArray("dns")?.let { addresses -> List(addresses.length()) { addresses.getString(it) } }.orEmpty())
                    if (stationAddresses != (ipv4 to ipv6)) {
                        stationAddresses = ipv4 to ipv6
                        host.dispatch {}
                    }
                }
                "dns" -> reply.put("servers", JSONArray(router.dnsServers()))
                "leave" -> clients.remove(q.getString("client"))?.close()
                "local" -> reply.put("found", router.lookup(numericAddress(q.getString("ip"))) != null)
                "address" -> {
                    val client = clients.getOrPut(q.getString("client")) {
                        NetworkFlow(router, requireNotNull(segment)).also {
                            it.radio = this
                            it.receive = { bytes -> enqueue(bytes) }
                        }
                    }
                    reply.put("ip", router.wireless(client, q.optBoolean("v6"), q.optString("ip")))
                }
                "public" -> reply.put("ip", router.publicIp(q.optBoolean("v6")) ?: "0.0.0.0")
                "gateway" -> {
                    check(segment != null)
                    reply.put("uuid", gateway.identifier(q.getString("iface")))
                }
                "soap" -> {
                    check(segment != null)
                    return gateway.respond(q.getString("peer"), q.getString("xml"), router.publicIp(false) ?: "0.0.0.0")
                }
                else -> {
                    return mappingRequest(router, q) { segment != null && it.segment === segment && it in clients.values }
                }
            }
            return reply
        }

        fun close() {
            if (stopped) return
            stopped = true
            worker?.interrupt()
            worker?.join(1000)
            terminal?.let { runCatching { host.terminalManager().stopTerminalAndAwait(it, "网络通道关闭") } }
            descriptors.forEach { runCatching { Os.close(it) } }
            dir?.let { directory ->
                for (name in listOf("control", "rx", "tx")) File(directory, name).delete()
                directory.delete()
            }
            clients.values.forEach { it.close() }
            if (segment == null) {
                stationAddresses = null
                router.bind(null, null, null)
            }
        }
    }
}

internal fun mappingRequest(router: NetworkRouter, q: JSONObject, allowed: (NetworkFlow) -> Boolean): JSONObject {
    val reply = JSONObject()
    val ip = numericAddress(q.getString("ip"))
    val client = requireNotNull(router.lookup(ip))
    require(allowed(client))
    val key = ListenerKey(ip.address.size == 16, TransportPort(q.optInt("protocol"), q.optInt("external")))
    when (q.getString("op")) {
        "add" -> reply.put("ok", router.claim(client, key, q.getInt("internal"), q.getLong("seconds")))
        "remove" -> reply.put("ok", router.release(client, key))
        "list" -> reply.put("rules", JSONArray().apply {
            for (lease in router.mappings(client)) put(JSONObject()
                .put("protocol", lease.key.transport.protocol).put("external", lease.key.transport.number)
                .put("internal", lease.target.port).put("ip", lease.target.ip.hostAddress)
                .put("seconds", if (lease.expires == Long.MAX_VALUE) 0L else
                    maxOf(0L, (lease.expires - System.nanoTime() / 1000000L) / 1000L)))
        })
    }
    return reply
}
