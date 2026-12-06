package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.service.TerminalManager

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** 网卡控制器的monitor配方在有订阅者时持有一条采集流。PCAP记录头和帧在进程内直接交给各输入线。 */
internal class WorldMonitorStream private constructor(
    private val pipe: File,
    private val reader: FileDescriptor,
) : AutoCloseable {
    private val pending = ByteArray(128 * 1024)
    private val recordHeader = ByteArray(16)
    private var available = 0
    private var checked = false
    private var closed = false

    fun drain(accept: (ByteArray, ByteArray, Int, Int) -> Unit) {
        // 非阻塞管道。限制每轮读取量，防止繁忙源占住整个世界。
        repeat(32) {
            val read = try {
                Os.read(reader, pending, available, pending.size - available)
            } catch (error: ErrnoException) {
                if (error.errno == OsConstants.EAGAIN) return
                if (error.errno == OsConstants.EINTR) return@repeat
                throw error
            }
            if (read == 0) return
            available += read
            var pos = 0
            if (!checked) {
                if (available < 24) return@repeat
                val header = ByteBuffer.wrap(pending).order(ByteOrder.LITTLE_ENDIAN)
                check(header.int == 0xa1b2c3d4.toInt() && (header.getInt(20) and 0xffff) == 127) { "监听源PCAP格式无效" }
                pos = 24
                checked = true
            }
            val bytes = ByteBuffer.wrap(pending).order(ByteOrder.LITTLE_ENDIAN)
            while (available - pos >= 16) {
                val length = bytes.getInt(pos + 8)
                check(length in 0..65535) { "监听源帧长度无效" }
                if (available - pos < 16 + length) break
                pending.copyInto(recordHeader, 0, pos, pos + 16)
                accept(recordHeader, pending, pos + 16, length)
                pos += 16 + length
            }
            if (pos > 0) {
                pending.copyInto(pending, 0, pos, available)
                available -= pos
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try { Os.close(reader) } finally { pipe.delete() }
    }

    val containerPath: String get() = "/tmp/${pipe.name}"

    companion object {
        fun open(terminals: TerminalManager): WorldMonitorStream {
            val directory = File(terminals.rootfsPathForFifo(), "tmp")
            check(directory.isDirectory || directory.mkdirs()) { "无法创建监听流目录" }
            val pipe = File(directory, "monitor-" + UUID.randomUUID())
            Os.mkfifo(pipe.absolutePath, 384)
            try {
                val reader = Os.open(pipe.absolutePath, OsConstants.O_RDWR or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
                return WorldMonitorStream(pipe, reader)
            } catch (error: Throwable) {
                pipe.delete()
                throw error
            }
        }
    }
}
