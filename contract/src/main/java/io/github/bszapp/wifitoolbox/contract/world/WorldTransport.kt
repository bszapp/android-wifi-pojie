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
        Log.i(TAG, "$trace 模块数=${snapshot.modules.size} 传送带数=${snapshot.belts.size} 物理连接数=${snapshot.physicalConnections.size}")
        DataOutputStream(stream.buffered()).use { out ->
            fun item(value: Parcelable, entry: String) {
                val bytes = PagedDataTransport.bytes(value)
                Log.d(TAG, "$trace $entry 偏移=${out.size()} 长度=${bytes.size}")
                out.writeInt(bytes.size)
                out.write(bytes)
            }
            out.writeLong(snapshot.revision)
            out.writeBoolean(snapshot.paused)
            out.writeBoolean(snapshot.canUndo)
            out.writeBoolean(snapshot.canRedo)
            out.writeInt(snapshot.corePlacement.x)
            out.writeInt(snapshot.corePlacement.y)
            out.writeInt(snapshot.corePlacement.turns)
            out.writeInt(snapshot.interfaces.size)
            snapshot.interfaces.forEach(out::writeUTF)
            out.writeInt(snapshot.modules.size)
            for ((index, module) in snapshot.modules.withIndex()) {
                item(module, "模块[${index + 1}/${snapshot.modules.size}] ID=${module.id} 类型=${module.kind}")
            }
            out.writeInt(snapshot.belts.size)
            snapshot.belts.forEachIndexed { index, belt ->
                item(belt, "传送带[${index + 1}/${snapshot.belts.size}] 坐标=${belt.cell.x},${belt.cell.y}")
            }
            out.writeInt(snapshot.pipes.size)
            snapshot.pipes.forEach { item(it, "管线") }
            out.writeInt(snapshot.beltFlows.size)
            snapshot.beltFlows.forEachIndexed { index, flows ->
                item(flows, "传送带数据[${index + 1}/${snapshot.beltFlows.size}] 坐标=${flows.cell.x},${flows.cell.y}")
            }
            out.writeInt(snapshot.physicalConnections.size)
            snapshot.physicalConnections.forEachIndexed { index, connection ->
                item(connection, "物理连接[${index + 1}/${snapshot.physicalConnections.size}] ID=${connection.id}")
            }
            out.writeInt(snapshot.coreSources.size)
            snapshot.coreSources.forEachIndexed { index, source ->
                item(source, "核心来源[${index + 1}/${snapshot.coreSources.size}] 槽位=${source.slot}")
            }
            out.writeInt(snapshot.sockets.size)
            snapshot.sockets.forEach { item(it, "地图口") }
            out.writeInt(snapshot.valves.size)
            snapshot.valves.forEach { item(it, "单向阀") }
            // 一个电位可能包含整张地图，按端点和流分条传输。
            out.writeInt(snapshot.connections.size)
            for (potential in snapshot.connections) {
                out.writeUTF(potential.id)
                out.writeInt(potential.ports.size)
                potential.ports.forEach { item(it, "电位端口") }
                out.writeInt(potential.belts.size)
                for (cell in potential.belts) {
                    out.writeInt(cell.x)
                    out.writeInt(cell.y)
                }
                out.writeInt(potential.pipes.size)
                for (cell in potential.pipes) {
                    out.writeInt(cell.x)
                    out.writeInt(cell.y)
                }
                out.writeInt(potential.flows.size)
                potential.flows.forEach { item(it, "电位数据流") }
                out.writeInt(potential.loads.size)
                for (load in potential.loads) {
                    out.writeInt(load.index)
                    out.writeLong(load.flowId)
                    out.writeInt(load.demands)
                    out.writeInt(load.supplies)
                }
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
                stage = "周期状态、核心摆放与网卡列表"
                val paused = input.readBoolean()
                val canUndo = input.readBoolean()
                val canRedo = input.readBoolean()
                val corePlacement = WorldCorePlacement(input.readInt(), input.readInt(), input.readInt())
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
                stage = "传送带数"
                val beltCount = input.readInt()
                Log.i(TAG, "$trace 传送带数=$beltCount 下一偏移=${counted.offset}")
                val belts = buildList {
                    repeat(beltCount.also { require(it >= 0) }) { index ->
                        val entry = "传送带[${index + 1}/$beltCount]"
                        val belt = item(WorldBelt::class.java, entry)
                        add(belt)
                        Log.d(TAG, "$trace $entry 坐标=${belt.cell.x},${belt.cell.y} 下一偏移=${counted.offset}")
                    }
                }
                stage = "管线"
                val pipes = List(input.readInt()) { item(WorldBelt::class.java, "管线") }
                stage = "传送带数据数"
                val beltFlowCount = input.readInt()
                val beltFlows = buildList {
                    repeat(beltFlowCount.also { require(it >= 0) }) { index ->
                        add(item(WorldBeltFlows::class.java, "传送带数据[${index + 1}/$beltFlowCount]"))
                    }
                }
                stage = "物理连接数"
                val connectionCount = input.readInt()
                Log.i(TAG, "$trace 物理连接数=$connectionCount 下一偏移=${counted.offset}")
                val connections = buildList {
                    repeat(connectionCount.also { require(it >= 0) }) { index ->
                        val entry = "物理连接[${index + 1}/$connectionCount]"
                        val connection = item(WorldPhysicalConnection::class.java, entry)
                        add(connection)
                        Log.d(TAG, "$trace $entry ID=${connection.id} 下一偏移=${counted.offset}")
                    }
                }
                stage = "核心来源数"
                val coreSourceCount = input.readInt()
                val coreSources = buildList {
                    repeat(coreSourceCount.also { require(it >= 0) }) { index ->
                        add(item(WorldCoreSource::class.java, "核心来源[${index + 1}/$coreSourceCount]"))
                    }
                }
                stage = "地图口"
                val sockets = List(input.readInt()) { item(WorldSocketView::class.java, "地图口") }
                stage = "单向阀"
                val valves = List(input.readInt()) { item(WorldValveView::class.java, "单向阀") }
                stage = "电位"
                val potentials = List(input.readInt()) {
                    WorldPotentialView(
                        id = input.readUTF(),
                        ports = List(input.readInt()) { item(WorldPort::class.java, "电位端口") },
                        belts = List(input.readInt()) { WorldCell(input.readInt(), input.readInt()) },
                        pipes = List(input.readInt()) { WorldCell(input.readInt(), input.readInt()) },
                        flows = List(input.readInt()) { item(WorldBeltFlow::class.java, "电位数据流") },
                        loads = List(input.readInt()) {
                            WorldPathLoad(
                                index = input.readInt(),
                                flowId = input.readLong(),
                                demands = input.readInt(),
                                supplies = input.readInt(),
                            )
                        },
                    )
                }
                stage = "流结尾"
                check(input.read() == -1) { "世界快照含有多余数据" }
                Log.i(TAG, "$trace 读取完成 字节数=${counted.offset}")
                WorldSnapshot(revision, modules, belts, beltFlows, connections, corePlacement, coreSources,
                    interfaces, paused, sockets, valves, potentials, canUndo, canRedo, pipes)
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
