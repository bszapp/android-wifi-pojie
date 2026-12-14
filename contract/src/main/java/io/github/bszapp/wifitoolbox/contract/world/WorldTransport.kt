package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.PipeTransport
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors

object WorldTransport {
    private const val TAG = "WorldTransport"

    // 在缓冲层之上计数，偏移只包含解码器已经消费的字节。
    private class GraphInput(stream: InputStream) : FilterInputStream(stream) {
        var offset = 0L
            private set

        override fun read(): Int = super.read().also { if (it >= 0) offset++ }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int =
            super.read(buffer, off, len).also { if (it > 0) offset += it.toLong() }
    }

    private val writers = Executors.newCachedThreadPool { task ->
        Thread(task, "world-data-writer").apply { isDaemon = true }
    }

    fun graph(snapshot: WorldSnapshot) = PipeTransport.open(writers, "世界快照") { stream ->
        val trace = "发送 修订=${snapshot.revision}"
        Log.i(TAG, "$trace 模块数=${snapshot.modules.size} 连接数=${snapshot.connections.size}")
        DataOutputStream(stream.buffered()).use { out ->
            fun item(value: Parcelable, entry: String) {
                val bytes = PagedDataTransport.bytes(value)
                Log.d(TAG, "$trace $entry 偏移=${out.size()} 长度=${bytes.size}")
                out.writeInt(bytes.size)
                out.write(bytes)
            }
            out.writeLong(snapshot.revision)
            out.writeBoolean(snapshot.paused)
            out.writeInt(snapshot.interfaces.size)
            snapshot.interfaces.forEach(out::writeUTF)
            out.writeInt(snapshot.modules.size)
            for ((index, module) in snapshot.modules.withIndex()) {
                item(module, "模块[${index + 1}/${snapshot.modules.size}] ID=${module.id} 类型=${module.kind}")
            }
            out.writeInt(snapshot.connections.size)
            snapshot.connections.forEachIndexed { index, connection ->
                item(connection, "连接[${index + 1}/${snapshot.connections.size}] ID=${connection.id}")
            }
            out.size()
        }.also { size ->
            Log.i(TAG, "$trace 写入完成 字节数=$size")
        }
    }

    fun readGraph(handle: ParcelFileDescriptor): WorldSnapshot {
        val counted = GraphInput(ParcelFileDescriptor.AutoCloseInputStream(handle).buffered())
        var trace = "接收"
        var stage = "修订号"
        return try {
            DataInputStream(counted).use { input ->
                fun <T : Parcelable> item(type: Class<T>, entry: String): T {
                    stage = "$entry 长度"
                    val offset = counted.offset
                    val length = input.readInt()
                    val position = "$trace $entry 偏移=$offset 长度=$length (0x${Integer.toHexString(length)})"
                    Log.d(TAG, position)
                    require(length in 1..PagedDataTransport.MAX_PAGE_BYTES) {
                        "世界快照条目长度无效，$position，有效范围=1..${PagedDataTransport.MAX_PAGE_BYTES}"
                    }
                    stage = "$entry 数据，长度=$length"
                    val bytes = ByteArray(length).also(input::readFully)
                    stage = "$entry Parcel解码"
                    val parcel = Parcel.obtain()
                    return try {
                        parcel.unmarshall(bytes, 0, bytes.size)
                        parcel.setDataPosition(0)
                        requireNotNull(type.cast(parcel.readParcelable<Parcelable>(type.classLoader)))
                    } finally { parcel.recycle() }
                }
                val revision = input.readLong()
                trace = "接收 修订=$revision"
                stage = "周期状态与网卡列表"
                val paused = input.readBoolean()
                val interfaces = List(input.readInt()) { input.readUTF() }
                stage = "模块数"
                val moduleCount = input.readInt()
                Log.i(TAG, "$trace 模块数=$moduleCount 下一偏移=${counted.offset}")
                val modules = buildList {
                    repeat(moduleCount.also { require(it >= 0) }) { index ->
                        val entry = "模块[${index + 1}/$moduleCount]"
                        val module = item(WorldModule::class.java, entry)
                        add(module)
                        Log.d(TAG, "$trace $entry ID=${module.id} 类型=${module.kind} 下一偏移=${counted.offset}")
                    }
                }
                stage = "连接数"
                val connectionCount = input.readInt()
                Log.i(TAG, "$trace 连接数=$connectionCount 下一偏移=${counted.offset}")
                val connections = buildList {
                    repeat(connectionCount.also { require(it >= 0) }) { index ->
                        val entry = "连接[${index + 1}/$connectionCount]"
                        val connection = item(WorldConnection::class.java, entry)
                        add(connection)
                        Log.d(TAG, "$trace $entry ID=${connection.id} 下一偏移=${counted.offset}")
                    }
                }
                stage = "流结尾"
                check(input.read() == -1) { "世界快照含有多余数据" }
                Log.i(TAG, "$trace 读取完成 字节数=${counted.offset}")
                WorldSnapshot(revision, modules, connections, interfaces, paused)
            }
        } catch (error: Exception) {
            Log.e(TAG, "$trace 读取失败 阶段=$stage 已读字节数=${counted.offset}", error)
            throw error
        }
    }

    fun pcap(length: Long, release: () -> Unit, write: (OutputStream) -> Unit): ParcelFileDescriptor =
        PipeTransport.open(writers, "导出PCAP") { stream ->
            try {
                DataOutputStream(stream).writeLong(length)
                write(stream)
            } finally { release() }
        }

    fun copyPcap(handle: ParcelFileDescriptor, open: () -> OutputStream) {
        DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(handle)).use { input ->
            val length = input.readLong()
            require(length >= 24L) { "PCAP长度无效" }
            open().use { destination ->
                check(input.copyTo(destination, 65536) == length) { "PCAP传输中断" }
            }
        }
    }
}
