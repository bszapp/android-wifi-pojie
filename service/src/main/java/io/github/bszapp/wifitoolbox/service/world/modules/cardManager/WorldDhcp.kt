package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.service.TerminalManager

import android.os.SystemClock
import android.system.Os
import android.util.Log
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** A lease belongs to the kernel association owned by one supplicant session. */
internal class WorldDhcp(
    private val terminals: TerminalManager,
    private val interfaceName: String,
    private val directory: File,
    private val onLog: (String) -> Unit = {},
) : AutoCloseable {
    private val lease = File(directory, "lease")
    private val script = File(directory, "dhcp")
    private var terminal: Long? = null
    private var peer: String? = null
    private var installed: String? = null
    private var retryAt = 0L

    fun update(connectedPeer: String?): String? {
        if (peer != connectedPeer) {
            close()
            peer = connectedPeer
        }
        if (connectedPeer == null) return null
        if (currentIpv4() != null && terminal == null) return currentIpv4()
        val now = SystemClock.elapsedRealtime()
        val activeTerminal = terminal
        if (activeTerminal == null || activeTerminal !in terminals.aliveSnapshot().terminalIds) {
            if (now < retryAt) return currentIpv4()
            retryAt = now + 12_000
            try {
                start()
            } catch (error: Exception) {
                Log.w("WorldDhcp", "启动DHCP失败，接口$interfaceName", error)
                return currentIpv4()
            }
        }
        val next = readLease()
        if (next != null && installed != next && !hasAddress(next)) {
            try {
                addAddress(next)
            } catch (error: Exception) {
                Log.w("WorldDhcp", "无法设置DHCP地址，接口$interfaceName", error)
            }
        }
        return currentIpv4()
    }

    private fun start() {
        val base = "/tmp/" + directory.name
        val path = "$base/lease"
        script.writeText(
            "#!/bin/sh\n" +
            "case \"\$1\" in\n" +
            "  bound|renew) printf '%s %s\\n' \"\$ip\" \"\$subnet\" > '$path.tmp' && mv '$path.tmp' '$path' ;;\n" +
            "  deconfig) rm -f '$path' '$path.tmp' ;;\n" +
            "esac\n",
        )
        Os.chmod(script.absolutePath, 448)
        val id = terminals.createChrootTerminal(onOutputLines = { _, lines -> lines.forEach(onLog) })
        terminal = id
        try {
            terminals.writeInput(id, "exec /bin/busybox udhcpc -f -n -i '$interfaceName' -s $base/dhcp")
        } catch (error: Exception) {
            stopProcess()
            throw error
        }
    }

    private fun readLease(): String? {
        val fields = runCatching { lease.readText().trim().split(' ') }.getOrNull() ?: return null
        if (fields.size != 2) return null
        val address = numbers(fields[0]) ?: return null
        val mask = numbers(fields[1]) ?: return null
        val maskBits = mask.fold(0) { bits, byte -> (bits shl 8) or byte }
        val prefix = Integer.bitCount(maskBits)
        if (prefix == 0 || maskBits != (-1 shl (32 - prefix))) return null
        return address.joinToString(".") + "/" + prefix
    }

    private fun numbers(value: String): List<Int>? {
        val parts = value.split('.').map { it.toIntOrNull()?.takeIf { octet -> octet in 0..255 } ?: return null }
        return parts.takeIf { it.size == 4 }
    }

    private fun hasAddress(address: String): Boolean =
        NetworkInterface.getByName(interfaceName)?.interfaceAddresses.orEmpty().any {
            it.address is Inet4Address && it.address.hostAddress + "/" + it.networkPrefixLength == address
        }

    private fun currentIpv4(): String? =
        NetworkInterface.getByName(interfaceName)?.inetAddresses?.toList()
            ?.firstOrNull { it is Inet4Address }?.hostAddress

    private fun addAddress(next: String) {
        runIp("add", next)
        val previous = installed
        installed = next
        if (previous != null && previous != next && hasAddress(previous)) runIp("del", previous)
    }

    private fun runIp(action: String, address: String) {
        val done = CompletableFuture<Int>()
        val id = terminals.createChrootTerminal(
            onOutputLines = { _, lines -> lines.forEach(onLog) },
            onExit = { _, code -> done.complete(code) })
        try {
            terminals.writeInput(id, "exec /bin/busybox ip -4 address $action $address dev '$interfaceName'")
            check(done.get(5, TimeUnit.SECONDS) == 0) { "网卡拒绝DHCP地址变更" }
        } finally {
            if (!done.isDone) terminals.stopTerminalAndAwait(id, "DHCP地址操作结束")
        }
    }

    private fun stopProcess() {
        val id = terminal ?: return
        terminal = null
        terminals.stopTerminalAndAwait(id, "DHCP会话结束")
    }

    override fun close() {
        runCatching { stopProcess() }.onFailure { Log.w("WorldDhcp", "结束DHCP进程失败", it) }
        installed?.let { old ->
            runCatching { if (hasAddress(old)) runIp("del", old) }
                .onFailure { Log.w("WorldDhcp", "清理DHCP地址失败", it) }
        }
        installed = null
        retryAt = 0L
        listOf(lease, File(directory, "lease.tmp"), script).forEach { if (it.exists()) it.delete() }
    }
}
