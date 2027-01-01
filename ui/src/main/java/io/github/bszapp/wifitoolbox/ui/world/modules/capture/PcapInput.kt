package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.world.modules.capture.DeferredPcapInput
import java.io.FileInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 从文档流读取经典PCAP的封装。只将完整记录交给JNI，进度不包含缓冲区预读的字节。 */
internal class PcapInput(stream: InputStream) {
    // 记录缓冲预读前的起点。文档提供方可能返回带起始偏移的文件片段或只读管道。
    private val file = stream as? FileInputStream
    private val base = file?.let { runCatching { it.channel.position() }.getOrNull() }
    private val descriptor = if (base != null) file?.fd else null
    private val input = DataInputStream(stream.buffered(64 * 1024))
    private val header = ByteBuffer.allocate(24)
    private var scratch = ByteArray(0)
    private val nanos: Boolean
    private val link: Int
    var bytes = 24L
        private set
    var packets = 0L
        private set

    init {
        readFully(header.array(), 0, 24, "PCAP文件头不完整")
        val magic = header.getInt(0)
        header.order(when (magic) {
            0xa1b2c3d4.toInt(), 0xa1b23c4d.toInt() -> ByteOrder.BIG_ENDIAN
            0xd4c3b2a1.toInt(), 0x4d3cb2a1 -> ByteOrder.LITTLE_ENDIAN
            0x0a0d0d0a -> error("当前解析器仅支持经典PCAP格式，无法读取PCAPNG")
            else -> error("无法识别PCAP文件头")
        })
        nanos = header.getInt(0) == 0xa1b23c4d.toInt()
        require(header.getShort(4).toInt() == 2 && header.getShort(6).toInt() == 4) { "不支持此PCAP版本" }
        link = header.getInt(20) and 0xffff
        require(link == 105 || link == 127) { "不支持链路类型$link，仅支持802.11和Radiotap" }
    }

    fun submitNext(parser: DeferredPcapInput, source: Long): Boolean {
        val first = input.read()
        if (first < 0) return false
        header.put(0, first.toByte())
        readFully(header.array(), 1, 15, "数据包头不完整")
        val seconds = header.getInt(0).toLong() and 0xffffffffL
        val fraction = header.getInt(4)
        val length = header.getInt(8)
        val original = header.getInt(12)
        require(length in 0..(16 * 1024 * 1024) && original >= length) { "数据包长度无效" }
        require(fraction in 0 until (if (nanos) 1_000_000_000 else 1_000_000)) { "数据包时间戳无效" }
        val timestamp = seconds * 1_000_000_000L + fraction * (if (nanos) 1L else 1000L)
        // 队列只保存位置，顺序扫描文件时重复使用同一个读缓冲区。
        val payload = if (length > 65536) ByteArray(length) else {
            if (scratch.size < length) scratch = ByteArray(65536)
            scratch
        }
        readFully(payload, 0, length, "数据包内容不完整")
        parser.accept(source, timestamp, link, original, payload, descriptor, (base ?: 0L) + bytes + 16L, length, enqueue = true)
        bytes += 16L + length
        packets++
        return true
    }

    private fun readFully(buffer: ByteArray, start: Int, size: Int, message: String) {
        try {
            input.readFully(buffer, start, size)
        } catch (end: EOFException) {
            throw EOFException(message)
        }
    }
}
