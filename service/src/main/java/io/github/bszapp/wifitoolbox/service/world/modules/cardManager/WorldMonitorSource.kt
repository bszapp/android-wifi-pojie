package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.service.MonitorChannelSetting
import io.github.bszapp.wifitoolbox.service.TerminalManager

import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import io.github.bszapp.wifitoolbox.contract.world.flow.MonitorChannel
import java.io.ByteArrayOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * 单个monitor网卡的通用包源。脚本只接收收包开关和主频率，调用方只收到PCAP帧。
 * 这里没有扫描、跳频、网络列表或任何下游模块概念。
 */
internal class WorldMonitorSource(
    private val terminals: TerminalManager,
    private val interfaceName: String,
) : AutoCloseable {
    internal data class State(
        val channels: List<MonitorChannel>,
        val channel: MonitorChannelSetting?,
        val receiving: Boolean,
    )

    private data class Session(
        val id: String,
        val directory: File,
        val commandPipe: File,
        val eventPipe: File,
        val pcap: File,
        val input: FileInputStream,
        val writer: BufferedWriter,
        val ready: CompletableFuture<Unit> = CompletableFuture(),
        val requests: MutableMap<Long, CompletableFuture<JSONObject>> = linkedMapOf(),
        val tail: WorldMonitorPcapTail = WorldMonitorPcapTail(pcap),
        @Volatile var stopping: Boolean = false,
        @Volatile var terminalId: Long? = null,
        @Volatile var readerThread: Thread? = null,
    )

    private val lock = Any()
    private val startLock = Any()
    private var session: Session? = null
    private var nextRequestId = 0L
    private var channels: List<MonitorChannel> = emptyList()
    private var channel: MonitorChannelSetting? = null
    private var receiving = false
    private var closed = false

    fun initialize(): State {
        val current = ensureStarted()
        await(current.ready, 10, "等待monitor控制脚本就绪超时")
        return state()
    }

    fun setFrequency(frequencyMhz: Int, channelWidth: Int, centerFreq0: Int, centerFreq1: Int): MonitorChannelSetting {
        initialize()
        val response = request(JSONObject().put("action", "set_frequency").put("frequencyMhz", frequencyMhz)
            .put("channelWidth", channelWidth).put("centerFreq0", centerFreq0).put("centerFreq1", centerFreq1))
        return MonitorChannelSetting(
            primaryMhz = response.getInt("frequencyMhz"),
            width = response.getInt("channelWidth"),
            center0Mhz = response.getInt("centerFreq0"),
            center1Mhz = response.getInt("centerFreq1"),
        )
    }

    fun setReceiving(enabled: Boolean) {
        initialize()
        if (state().receiving == enabled) return
        request(JSONObject().put("action", "set_receiving").put("enabled", enabled))
    }

    fun state(): State = synchronized(lock) { State(channels, channel, receiving) }

    fun isRunning(): Boolean = synchronized(lock) {
        val current = session
        current != null && current.ready.isDone && !current.ready.isCompletedExceptionally &&
            !current.stopping && current.readerThread?.isAlive == true
    }

    fun drain(accept: (ByteArray, ByteArray, Int, Int) -> Unit) {
        val current = synchronized(lock) { session } ?: return
        current.tail.drain(accept)
    }

    private fun ensureStarted(): Session = synchronized(startLock) start@{
        val existing = synchronized(lock) {
            check(!closed) { "monitor包源已关闭" }
            session
        }
        if (existing != null) return@start existing
        require(interfaceName.matches(Regex("[a-zA-Z0-9_.-]{1,15}"))) { "无效的网卡名称" }
        val rootfs = File(terminals.rootfsPathForFifo())
        val id = UUID.randomUUID().toString()
        val directory = File(rootfs, "tmp/wlantool-monitor/$id")
        check(directory.mkdirs()) { "无法创建monitor通信目录: $directory" }
        Os.chmod(directory.absolutePath, 448)
        val commands = File(directory, "commands")
        val events = File(directory, "events")
        val pcap = File(directory, "capture.pcap")
        var created: Session? = null
        try {
            Os.mkfifo(commands.absolutePath, 384)
            Os.mkfifo(events.absolutePath, 384)
            val input = FileInputStream(Os.open(events.absolutePath, OsConstants.O_RDWR, 0))
            val writer = FileOutputStream(Os.open(commands.absolutePath, OsConstants.O_RDWR, 0))
                .bufferedWriter(Charsets.UTF_8)
            val current = Session(id, directory, commands, events, pcap, input, writer)
            created = current
            synchronized(lock) {
                check(!closed && session == null) { "monitor包源启动状态已改变" }
                session = current
            }
            current.readerThread = Thread({ readEvents(current) }, "world-monitor-events").apply {
                isDaemon = true
                start()
            }
            val terminalId = terminals.createChrootTerminal(
                onExit = { exited, code -> terminalExited(current, exited, code) },
            )
            current.terminalId = terminalId
            terminals.writeInput(
                terminalId,
                "exec python3 -u /wlantool/monitor.py -i '$interfaceName' " +
                    "--command-pipe '/tmp/wlantool-monitor/$id/commands' " +
                    "--event-pipe '/tmp/wlantool-monitor/$id/events' " +
                    "--pcap '/tmp/wlantool-monitor/$id/capture.pcap'",
            )
            current
        } catch (failure: Throwable) {
            synchronized(lock) { if (session?.id == id) session = null }
            created?.stopping = true
            created?.terminalId?.let { runCatching { terminals.stopTerminalAndAwait(it, "monitor包源初始化失败") } }
            created?.readerThread?.join(1000)
            runCatching { created?.writer?.close() }
            runCatching { created?.input?.close() }
            runCatching { created?.tail?.close() }
            directory.deleteRecursively()
            throw failure
        }
    }

    private fun request(command: JSONObject): JSONObject {
        val current = ensureStarted()
        await(current.ready, 10, "monitor控制脚本尚未就绪")
        val requestId: Long
        val completion = CompletableFuture<JSONObject>()
        synchronized(lock) {
            check(session === current && !current.stopping) { "monitor控制脚本已停止" }
            requestId = ++nextRequestId
            current.requests[requestId] = completion
        }
        try {
            synchronized(current.writer) {
                current.writer.write(command.put("requestId", requestId).toString())
                current.writer.newLine()
                current.writer.flush()
            }
        } catch (failure: Throwable) {
            synchronized(lock) { current.requests.remove(requestId) }
            completion.completeExceptionally(failure)
        }
        val response = await(completion, 10, "等待monitor控制响应超时")
        if (!response.optBoolean("ok")) {
            throw IOException(response.optString("message").ifBlank { "monitor控制失败" })
        }
        return response
    }

    private fun readEvents(current: Session) {
        val pending = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        val poll = StructPollfd().apply { fd = current.input.fd; events = OsConstants.POLLIN.toShort() }
        try {
            while (!current.stopping) {
                if (Os.poll(arrayOf(poll), 200) <= 0 || current.stopping) continue
                if (poll.revents.toInt() and OsConstants.POLLIN == 0) {
                    throw IOException("monitor事件FIFO已关闭: ${poll.revents}")
                }
                val count = Os.read(current.input.fd, buffer, 0, buffer.size)
                if (count <= 0) throw IOException("monitor事件FIFO已结束")
                for (index in 0 until count) {
                    if (buffer[index] == 10.toByte()) {
                        val line = pending.toString("UTF-8").trim()
                        pending.reset()
                        if (line.isNotEmpty() && !current.stopping) handleEvent(current, JSONObject(line))
                    } else pending.write(buffer[index].toInt())
                }
            }
        } catch (failure: Throwable) {
            if (!current.stopping) failSession(current, failure)
        }
    }

    private fun handleEvent(current: Session, event: JSONObject) {
        when (event.optString("type")) {
            "ready" -> {
                updateState(event)
                current.ready.complete(Unit)
            }
            "response" -> {
                val requestId = event.optLong("requestId", -1L)
                updateState(event)
                synchronized(lock) { current.requests.remove(requestId) }
                    ?.complete(event)
            }
            "capture_failed", "protocol_error" -> failSession(
                current,
                IOException(event.optString("message").ifBlank { "monitor包源异常" }),
            )
        }
    }

    private fun updateState(event: JSONObject) = synchronized(lock) {
        val values = event.optJSONArray("channels")
        if (values != null) {
            channels = List(values.length()) { index ->
                val item = values.getJSONObject(index)
                MonitorChannel(item.getInt("channel"), item.getInt("frequencyMhz"))
            }
        }
        event.optInt("frequencyMhz").takeIf { it > 0 }?.let { frequency ->
            if (event.has("channelWidth")) {
                channel = MonitorChannelSetting(
                    primaryMhz = frequency,
                    width = event.getInt("channelWidth"),
                    center0Mhz = event.optInt("centerFreq0", frequency),
                    center1Mhz = event.optInt("centerFreq1", 0),
                )
            } else if (channel?.primaryMhz != frequency) {
                channel = MonitorChannelSetting(frequency, 0, frequency, 0)
            }
        }
        if (event.has("receiving")) receiving = event.optBoolean("receiving")
    }

    private fun terminalExited(current: Session, terminalId: Long, code: Int) {
        if (current.terminalId != terminalId || current.stopping) return
        failSession(current, IOException("monitor控制脚本已退出，退出码$code"))
    }

    private fun failSession(current: Session, failure: Throwable) {
        val pending = synchronized(lock) {
            if (session !== current) return
            receiving = false
            current.stopping = true
            current.requests.values.toList().also { current.requests.clear() }
        }
        current.ready.completeExceptionally(failure)
        pending.forEach { it.completeExceptionally(failure) }
    }

    override fun close() {
        val existing = synchronized(lock) { session }
        if (existing != null && existing.ready.isDone && !existing.ready.isCompletedExceptionally) {
            runCatching { request(JSONObject().put("action", "shutdown")) }
        }
        val current = synchronized(startLock) {
            synchronized(lock) {
                if (closed) return
                closed = true
                session.also { session = null }
            }
        } ?: return
        current.stopping = true
        val stopped = IOException("monitor包源已关闭")
        current.ready.completeExceptionally(stopped)
        synchronized(lock) { current.requests.values.toList().also { current.requests.clear() } }
            .forEach { it.completeExceptionally(stopped) }
        current.terminalId?.let {
            runCatching { terminals.stopTerminalAndAwait(it, "monitor包源关闭") }
        }
        current.readerThread?.join(1000)
        runCatching { current.writer.close() }
        runCatching { current.input.close() }
        runCatching { current.tail.close() }
        current.directory.deleteRecursively()
    }

    private fun <T> await(future: CompletableFuture<T>, seconds: Long, timeout: String): T = try {
        future.get(seconds, TimeUnit.SECONDS)
    } catch (failure: ExecutionException) {
        val cause = failure.cause ?: failure
        throw when (cause) {
            is RuntimeException -> cause
            is IOException -> cause
            else -> IOException(cause.message ?: "monitor操作失败", cause)
        }
    } catch (failure: java.util.concurrent.TimeoutException) {
        throw IOException(timeout, failure)
    }
}

/** 读取由tcpdump持续追加的普通PCAP文件，只交付已经完整落盘的记录。 */
private class WorldMonitorPcapTail(private val file: File) : AutoCloseable {
    private var input: RandomAccessFile? = null
    private var order: ByteOrder? = null
    private var position = 0L
    private var closed = false

    @Synchronized
    fun drain(accept: (ByteArray, ByteArray, Int, Int) -> Unit) {
        if (closed || !file.isFile) return
        val source = input ?: RandomAccessFile(file, "r").also { input = it }
        if (source.length() < position) {
            source.seek(0)
            position = 0
            order = null
        }
        if (order == null) {
            if (source.length() < 24) return
            source.seek(0)
            val header = ByteArray(24)
            source.readFully(header)
            val byteOrder = when {
                header.sliceArray(0..3).contentEquals(byteArrayOf(0xd4.toByte(), 0xc3.toByte(), 0xb2.toByte(), 0xa1.toByte())) -> ByteOrder.LITTLE_ENDIAN
                header.sliceArray(0..3).contentEquals(byteArrayOf(0x4d, 0x3c, 0xb2.toByte(), 0xa1.toByte())) -> ByteOrder.LITTLE_ENDIAN
                header.sliceArray(0..3).contentEquals(byteArrayOf(0xa1.toByte(), 0xb2.toByte(), 0xc3.toByte(), 0xd4.toByte())) -> ByteOrder.BIG_ENDIAN
                header.sliceArray(0..3).contentEquals(byteArrayOf(0xa1.toByte(), 0xb2.toByte(), 0x3c, 0x4d)) -> ByteOrder.BIG_ENDIAN
                else -> error("监听源PCAP格式无效")
            }
            check(ByteBuffer.wrap(header).order(byteOrder).getInt(20) == 127) { "监听源PCAP链路类型无效" }
            order = byteOrder
            position = 24
        }
        repeat(64) {
            if (source.length() - position < 16) return
            source.seek(position)
            val header = ByteArray(16)
            source.readFully(header)
            val sourceHeader = ByteBuffer.wrap(header).order(requireNotNull(order))
            val seconds = sourceHeader.getInt(0)
            val micros = sourceHeader.getInt(4)
            val length = sourceHeader.getInt(8)
            val originalLength = sourceHeader.getInt(12)
            check(length in 0..(16 * 1024 * 1024)) { "监听源帧长度无效" }
            if (source.length() - position - 16 < length) return
            val payload = ByteArray(length)
            source.readFully(payload)
            position += 16 + length
            val normalizedHeader = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(seconds)
                .putInt(micros)
                .putInt(length)
                .putInt(originalLength)
                .array()
            accept(normalizedHeader, payload, 0, payload.size)
        }
    }

    override fun close() {
        closed = true
        input?.close()
        input = null
    }
}
