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
internal class NetworkEdge(private val host: WorldModuleHost, private val router: NetworkRouter) : AutoCloseable {
    private var key: String? = null
    @Volatile private var running: Session? = null
    fun radioStatus(): RouterRadio? {
        val sample = running?.radio ?: return null
        return sample.second.takeIf { System.nanoTime() - sample.first < 8_000_000_000L }
    }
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
            if (running?.commands?.offer(change.toString().toByteArray()) == true) forwarding = active
        }
    }

    fun hotspot(name: String, config: WirelessAccessPoint) {
        require(name == config.input && config.segment.enabled)
        start(JSONObject().put("mode", "ap").put("iface", name).put("ssid", config.ssid)
            .put("channel", config.channel).put("password", config.passphrase)
            .put("band", if (config.band == HotspotBand.BAND_5) "a" else "g").put("auth", config.auth.name)
            .put("v4", config.segment.ipv4).put("v6", config.segment.ipv6), config.segment)
    }

    private fun start(config: JSONObject, segment: NetworkSegment?, active: Boolean = true) {
        val signature = config.toString()
        if (key == signature) return
        close()
        key = signature
        val session = Session(segment)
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

    private inner class Session(val segment: NetworkSegment?) {
        val clients = mutableMapOf<String, NetworkFlow>()
        val packets = ArrayBlockingQueue<ByteArray>(512)
        val commands = ArrayBlockingQueue<ByteArray>(64)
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
            val bytes = (config + "\n").toByteArray()
            check(Os.write(control, bytes, 0, bytes.size) == bytes.size)
            terminal = manager.createChrootTerminal(onExit = { _, code ->
                if (!stopped) fail("网卡通道已退出($code)")
            })
            manager.writeInput(requireNotNull(terminal), "exec python network_edge.py /tmp/wlantool-ipc/$id")
            worker = thread(name = "network-edge-$id", isDaemon = true) {
                try {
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
            val input = StructPollfd().also { it.fd = from; it.events = OsConstants.POLLIN.toShort() }
            val output = StructPollfd().also { it.fd = to }
            val fds = arrayOf(input, output)
            val buffer = ByteArray(131080)
            var count = 0
            var sending: ByteArray? = null
            var offset = 0
            while (!stopped) {
                if (sending == null) {
                    val data = commands.poll() ?: packets.poll()
                    if (data != null) {
                        sending = ByteArray(data.size + 2)
                        sending[0] = (data.size ushr 8).toByte()
                        sending[1] = data.size.toByte()
                        data.copyInto(sending, 2)
                        offset = 0
                    }
                }
                output.events = if (sending == null) 0 else OsConstants.POLLOUT.toShort()
                if (Os.poll(fds, 3) == 0) continue
                if (output.revents.toInt() and OsConstants.POLLOUT != 0 && sending != null) {
                    offset += Os.write(to, sending, offset, sending.size - offset)
                    if (offset == sending.size) sending = null
                }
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
                        if (query.has("id")) commands.offer(reply.put("id", query.getInt("id")).toString().toByteArray())
                    } else if (segment == null) router.inbound(frame)
                    else IpHeader.read(frame)?.let { router.lookup(it.source)?.takeIf { f -> f in clients.values }?.send(frame) }
                }
                buffer.copyInto(buffer, 0, pos, count)
                count -= pos
            }
        }

        @Volatile var radio: Pair<Long, RouterRadio>? = null
        private val stations = mutableListOf<RouterClient>()

        private fun readRadio(q: JSONObject) {
            check(segment != null)
            if (q.getBoolean("first")) stations.clear()
            val input = q.getString("iface")
            val rows = q.getJSONArray("clients")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val ips = row.getJSONArray("ips")
                stations += RouterClient(input, row.getString("name"), List(ips.length()) { ips.getString(it) },
                    row.optString("seconds").toLongOrNull(), row.getString("mac"),
                    row.optString("signal").toIntOrNull(), row.getBoolean("online"))
            }
            if (q.getBoolean("last")) {
                radio = System.nanoTime() to RouterRadio(input, q.getString("state"), q.getString("mac"),
                    q.optString("channel").toIntOrNull(), q.optString("freq").toIntOrNull(), stations.toList())
            }
        }

        private fun control(q: JSONObject): JSONObject {
            val reply = JSONObject()
            when (q.getString("op")) {
                "radio" -> readRadio(q)
                "error" -> fail(q.getString("reason"))
                "link" -> {
                    check(segment == null)
                    val ipv4 = q.getString("v4")
                    val ipv6 = q.optString("v6").takeIf { it.isNotEmpty() }
                    router.bind(numericAddress(ipv4), ipv6?.let(::numericAddress), packets::offer,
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
                        NetworkFlow(router, requireNotNull(segment)).also { it.receive = packets::offer }
                    }
                    reply.put("ip", router.wireless(client, q.optBoolean("v6"), q.optString("ip")))
                }
                "public" -> reply.put("ip", router.publicIp(q.optBoolean("v6")) ?: "0.0.0.0")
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
