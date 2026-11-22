package io.github.bszapp.wifitoolbox.service

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import io.github.bszapp.wifitoolbox.contract.world.WorldLinkInfo
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.WorldScan
import java.io.File
import org.json.JSONObject
import java.util.UUID

internal class WorldSupplicant(
    val interfaceName: String,
    private val terminals: TerminalManager,
    private val onOutput: (String) -> Unit = {},
) : AutoCloseable {
    data class Event(val id: Long, val time: Long, val text: String)
    data class Events(val oldest: Long, val latest: Long, val entries: List<Event>)
    data class LogLine(val id: Long, val time: Long, val text: String)
    data class Logs(val oldest: Long, val latest: Long, val entries: List<LogLine>)
    private val directoryName = "wm-" + UUID.randomUUID().toString().take(8)
    private val directory = File(terminals.rootfsPathForFifo(), "tmp/$directoryName")
    private val remote = File(directory, "manager")
    private val dhcp = WorldDhcp(terminals, interfaceName, directory, onOutput)
    private var terminal: Long? = null
    fun start(localMac: String = "") {
        require(localMac.isEmpty() || localMac.matches(Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}"))) { "本机MAC格式无效" }
        val addressOption = if (localMac.isEmpty()) "" else " --local-mac '$localMac'" 
        require(interfaceName.matches(Regex("[a-zA-Z0-9_.-]{1,15}"))) { "无效的网卡名称" }
        check(terminals.isContainerSystemInstalled()) { "容器系统尚未安装" }
        check(directory.mkdir()) { "无法创建网卡管理会话目录" }
        Os.chmod(directory.absolutePath, 448)
        val script = File(directory, "world_card_manager.py")
        checkNotNull(javaClass.getResourceAsStream("/world_card_manager.py")) { "应用缺少网卡管理脚本" }.use { source ->
            script.outputStream().use { source.copyTo(it) }
        }
        val id = terminals.createChrootTerminal(onOutputLines = { _, lines -> lines.forEach(onOutput) })
        terminal = id
        terminals.writeInput(id, "exec /usr/bin/python3 -u /tmp/$directoryName/world_card_manager.py --interface '$interfaceName' --directory /tmp/$directoryName$addressOption")
    }

    @Synchronized
    fun attach(): Boolean {
        val id = checkNotNull(terminal)
        check(id in terminals.aliveSnapshot().terminalIds) {
            File(directory, "startup-error").takeIf { it.isFile }?.readText() ?: "容器内wpa_supplicant已退出"
        }
        return File(directory, "ready").isFile
    }

    private fun request(action: String, vararg fields: Pair<String, Any>): JSONObject {
        val message = JSONObject().put("action", action)
        fields.forEach { (key, value) -> message.put(key, value) }
        return LocalSocket(LocalSocket.SOCKET_STREAM).use { socket ->
            socket.connect(LocalSocketAddress(remote.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = 5000
            socket.outputStream.write((message.toString() + "\n").toByteArray(Charsets.UTF_8))
            val line = socket.inputStream.bufferedReader(Charsets.UTF_8).readLine() ?: error("网卡管理脚本已关闭")
            val reply = JSONObject(line)
            if (reply.has("error")) error(reply.getString("error"))
            reply.getJSONObject("result")
        }
    }

    fun scan() { request("scan") }
    fun events(after: Long): Events {
        val reply = request("events", "after" to after.toString())
        val rows = reply.getJSONArray("events")
        return Events(reply.getLong("oldest"), reply.getLong("latest"), (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            Event(row.getLong("id"), row.getLong("time"), row.getString("text"))
        })
    }

    /** 底层脚本及 wpa_supplicant 的原始日志，独立于结构化事件读取。 */
    fun logs(after: Long): Logs {
        val reply = request("logs", "after" to after.toString())
        val rows = reply.getJSONArray("logs")
        return Logs(reply.getLong("oldest"), reply.getLong("latest"), (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            LogLine(row.getLong("id"), row.getLong("time"), row.getString("text"))
        })
    }
    fun connect(ssid: String, password: String): Int = request("connect", "ssid" to ssid, "password" to password).getInt("id")
    fun temporary(ssid: String, password: String): Int =
        request("test", "ssid" to ssid, "password" to password).getInt("id")
    fun removeTemporary(id: Int) { request("finish_test", "id" to id.toString()) }
    fun disconnect() { request("disconnect") }

    fun scanState(): WorldScan {
        val reply = request("state")
        val status = reply.getJSONObject("status")
        val connected = status.optString("wpa_state") == "COMPLETED"
        val rows = reply.getString("rows").lineSequence().drop(1).mapNotNull { line ->
            val cells = line.split('\t', limit = 5)
            if (cells.size != 5) return@mapNotNull null
            WorldNetwork(cells[4], cells[0], cells[1].toIntOrNull() ?: return@mapNotNull null,
                cells[2].toIntOrNull() ?: return@mapNotNull null, cells[3])
        }.toList()
        val ipv4 = dhcp.update(status.optString("bssid").takeIf { connected && it.isNotEmpty() })
        fun field(name: String) = status.optString(name).takeIf(String::isNotBlank)
        val link = if (connected) WorldLinkInfo(
            ssid = status.optString("ssid"), bssid = field("bssid"), localMac = field("address"), state = field("wpa_state"),
            frequency = field("freq")?.toIntOrNull(), ipv4 = ipv4, supplicantId = field("id")?.toIntOrNull(),
            security = field("key_mgmt"),
        ) else null
        return WorldScan(rows, reply.getBoolean("scanning"), status.optString("ssid").takeIf { connected },
            status.optString("id").toIntOrNull().takeIf { connected }, status.optString("wpa_state"),
            controls = setOf(
                WorldAction.CONNECT,
                WorldAction.CONNECT_SAVED,
                WorldAction.DISCONNECT,
                WorldAction.WPS_PIN,
                WorldAction.WPS_PBC,
                WorldAction.WPS_CANCEL,
            ),
            failure = reply.optString("failure").takeUnless { reply.isNull("failure") }, ipv4Address = ipv4,
            link = link, localMacSupported = true)
    }

    override fun close() {
        dhcp.close()
        if (remote.exists()) runCatching { request("close") }
        terminal?.let { terminals.stopTerminalAndAwait(it, "网卡管理器退出") }
        terminal = null
        val ctrl = File(directory, "supplicant")
        for (file in listOf(File(ctrl, interfaceName), ctrl, remote, File(directory, "ready"), File(directory, "control"), File(directory, "events"),
            File(directory, "config"), File(directory, "startup-error"), File(directory, "world_card_manager.py"))) {
            file.delete()
        }
        directory.delete()
    }
}
