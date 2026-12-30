package io.github.bszapp.wifitoolbox.service

import java.net.InetAddress

internal data class TransportPort(val protocol: Int, val number: Int)
internal data class IpSocket(val ip: InetAddress, val port: Int)

/** 局域网查表只读IP首部，不解析传输层。 */
internal data class IpHeader(val source: InetAddress, val target: InetAddress) {
    companion object {
        fun read(data: ByteArray): IpHeader? {
            if (data.size < 20) return null
            val version = (data[0].toInt() and 255) ushr 4
            val v6 = version == 6
            if (v6 && data.size < 40) return null
            if (!v6 && (version != 4 || (data[0].toInt() and 15) * 4 !in 20..data.size)) return null
            val at = if (v6) 4 else 2
            val length = ((data[at].toInt() and 255) shl 8) + (data[at+1].toInt() and 255)
            if (data.size != length + if (v6) 40 else 0) return null
            val offset = if (v6) 8 else 12
            val split = if (v6) 24 else 16
            return IpHeader(InetAddress.getByAddress(data.copyOfRange(offset, split)),
                InetAddress.getByAddress(data.copyOfRange(split, if (v6) 40 else 20)))
        }
    }
}

/** 入队时取得包的所有权。局域网原样交付，跨网段转换时按RFC1624增量更新校验和。 */
internal class NetworkPacket private constructor(val bytes: ByteArray) {
    private fun byte(at: Int) = bytes[at].toInt() and 255
    private fun word(at: Int) = byte(at) * 256 + byte(at + 1)
    private fun write(at: Int, value: Int) {
        bytes[at] = (value ushr 8).toByte()
        bytes[at + 1] = value.toByte()
    }
    val v6 = byte(0) ushr 4 == 6
    private val start = if (v6) 8 else 12
    private val size = if (v6) 16 else 4
    private var offset = if (v6) 40 else (byte(0) and 15) * 4
    var continuation = !v6 && word(6) and 0x1fff != 0
        private set
    var fragmentId: Int? = if (!v6 && word(6) and 0x3fff != 0) word(4) else null
        private set
    val protocol: Int
    init {
        require((v6 || byte(0) ushr 4 == 4) && offset >= 20 && offset <= bytes.size)
        require(bytes.size == if (v6) 40 + word(4) else word(2))
        var next = byte(if (v6) 6 else 9)
        if (v6) while (next == 0 || next == 60) {
            next = byte(offset)
            offset += 8 * (byte(offset + 1) + 1)
            require(offset <= bytes.size)
        }
        if (v6 && next == 44) {
            continuation = word(offset+2) and 0xfff8 != 0
            fragmentId = (word(offset+4) shl 16) or word(offset+6)
            next = byte(offset)
            offset += 8
        }
        protocol = next
    }
    private val echo = !continuation && (protocol == 1 && !v6 && (byte(offset) == 0 || byte(offset) == 8) ||
        protocol == 58 && v6 && byte(offset) in 128..129)
    val translatable = !continuation && (protocol == 6 || protocol == 17 || echo) &&
        bytes.size - offset >= if (protocol == 6) 20 else 8
    private fun socket(to: Boolean): IpSocket {
        val index = if (to) start + size else start
        val port = if (!translatable) 0 else word(offset + if (echo) 4 else if (to) 2 else 0)
        return IpSocket(InetAddress.getByAddress(bytes.copyOfRange(index, index + size)), port)
    }
    var source = socket(false)
        private set
    var target = socket(true)
        private set

    fun translate(to: Boolean, socket: IpSocket) {
        val ports = translatable
        val ip = socket.ip.address
        require(ip.size == size)
        val index = if (to) start + size else start
        val check = offset + when (protocol) { 6 -> 16; 17 -> 6; else -> 2 }
        val skip = !ports || protocol == 17 && !v6 && word(check) == 0
        fun update(at: Int, old: Int, new: Int) {
            var sum = (word(at) xor 65535) + (old xor 65535) + new
            sum = (sum and 65535) + (sum ushr 16)
            write(at, ((sum and 65535) + (sum ushr 16)) xor 65535)
        }
        for (i in ip.indices step 2) {
            val old = word(index + i)
            val value = (ip[i].toInt() and 255) * 256 + (ip[i+1].toInt() and 255)
            if (!v6) update(10, old, value)
            if (!skip && protocol != 1) update(check, old, value)
            write(index + i, value)
        }
        val port = offset + if (echo) 4 else if (to) 2 else 0
        if (!skip) update(check, word(port), socket.port)
        if (!skip && protocol == 17 && word(check) == 0) write(check, 65535)
        if (ports) write(port, socket.port)
        if (to) target = socket else source = socket
    }

    companion object {
        fun parse(bytes: ByteArray): NetworkPacket? = try {
            NetworkPacket(bytes)
        } catch (_: Exception) { null }
    }
}
