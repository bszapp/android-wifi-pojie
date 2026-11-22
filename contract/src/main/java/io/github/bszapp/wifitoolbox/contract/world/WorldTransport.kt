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
        val trace = "发送 世界=${snapshot.worldId} 修订=${snapshot.revision}"
        Log.i(TAG, "$trace 模块数=${snapshot.modules.size} 连线数=${snapshot.wires.size}")
        DataOutputStream(stream.buffered()).use { out ->
            fun item(value: Parcelable, entry: String) {
                val bytes = PagedDataTransport.bytes(value)
                Log.d(TAG, "$trace $entry 偏移=${out.size()} 长度=${bytes.size}")
                out.writeInt(bytes.size)
                out.write(bytes)
            }
            out.writeUTF(snapshot.worldId)
            out.writeLong(snapshot.revision)
            out.writeInt(snapshot.modules.size)
            val locked = snapshot.lockedModules.toSet()
            for ((index, module) in snapshot.modules.withIndex()) {
                item(module, "模块[${index + 1}/${snapshot.modules.size}] ID=${module.id} 类型=${module.kind}")
                out.writeUTF(snapshot.errors[module.id].orEmpty())
                out.writeBoolean(module.id in locked)
            }
            out.writeInt(snapshot.wires.size)
            snapshot.wires.forEachIndexed { index, wire ->
                item(wire, "连线[${index + 1}/${snapshot.wires.size}] ID=${wire.id}")
            }
            out.size()
        }.also { size ->
            Log.i(TAG, "$trace 写入完成 字节数=$size")
        }
    }

    fun readGraph(handle: ParcelFileDescriptor): WorldSnapshot {
        val counted = GraphInput(ParcelFileDescriptor.AutoCloseInputStream(handle).buffered())
        var trace = "接收"
        var stage = "世界标识"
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
                val world = input.readUTF()
                stage = "修订号"
                val revision = input.readLong()
                trace = "接收 世界=${world.take(36).filter { it in '0'..'9' || it in 'a'..'f' || it == '-' }} 修订=$revision"
                val errors = mutableMapOf<Long, String>()
                val locked = mutableListOf<Long>()
                stage = "模块数"
                val moduleCount = input.readInt()
                Log.i(TAG, "$trace 模块数=$moduleCount 下一偏移=${counted.offset}")
                val modules = buildList {
                    repeat(moduleCount.also { require(it >= 0) }) { index ->
                        val entry = "模块[${index + 1}/$moduleCount]"
                        val module = item(WorldModule::class.java, entry)
                        add(module)
                        stage = "$entry ID=${module.id} 状态文本"
                        input.readUTF().takeIf { it.isNotEmpty() }?.let { errors[module.id] = it }
                        stage = "$entry 锁状态"
                        if (input.readBoolean()) locked.add(module.id)
                        Log.d(TAG, "$trace $entry ID=${module.id} 类型=${module.kind} 下一偏移=${counted.offset}")
                    }
                }
                stage = "连线数"
                val wireCount = input.readInt()
                Log.i(TAG, "$trace 连线数=$wireCount 下一偏移=${counted.offset}")
                val wires = buildList {
                    repeat(wireCount.also { require(it >= 0) }) { index ->
                        val entry = "连线[${index + 1}/$wireCount]"
                        val wire = item(WorldWire::class.java, entry)
                        add(wire)
                        Log.d(TAG, "$trace $entry ID=${wire.id} 下一偏移=${counted.offset}")
                    }
                }
                stage = "流结尾"
                check(input.read() == -1) { "世界快照含有多余数据" }
                Log.i(TAG, "$trace 读取完成 字节数=${counted.offset}")
                WorldSnapshot(world, revision, modules, wires, errors, locked)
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
