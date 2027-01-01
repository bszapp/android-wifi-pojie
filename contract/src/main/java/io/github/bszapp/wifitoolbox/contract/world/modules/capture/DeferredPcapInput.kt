package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import android.system.Os
import java.io.File
import java.io.FileDescriptor
import java.io.RandomAccessFile
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.PriorityQueue
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 每种帧独立保存尚未提交的位置。只合并已启用的队列，按原收包顺序补读。 */
class DeferredPcapInput(
    private val parser: NativePcapParser,
    private val directory: File,
    private val onChanged: () -> Unit = {},
) : AutoCloseable {
    private class Source(val original: FileDescriptor?, val fd: FileDescriptor) {
        var references = 0L
    }

    // 分块使用基本类型数组，避免为每个跳过的包创建一个对象。
    private class Block {
        val files = arrayOfNulls<Source>(256)
        val sequence = LongArray(files.size)
        val offsets = LongArray(files.size)
        val timestamps = LongArray(files.size)
        val sources = LongArray(files.size)
        val links = IntArray(files.size)
        val originals = IntArray(files.size)
        val lengths = IntArray(files.size)
        var start = 0
        var end = 0
    }

    private class Pending : Comparable<Pending> {
        val blocks = ArrayDeque<Block>()
        var bytes = 0L
        val firstSequence get() = blocks.first.run { sequence[start] }
        override fun compareTo(other: Pending) = firstSequence.compareTo(other.firstSequence)
    }

    private val lock = ReentrantLock()
    private val submission = ReentrantLock(true)
    private inline fun <T> exclusive(block: () -> T) = submission.withLock { lock.withLock(block) }
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "pcap-resume").apply { isDaemon = true }
    }
    private val queues = Array(CaptureFrameTypes.ids.size) { Pending() }
    private val enabled = BooleanArray(queues.size) { true }
    private val ready = PriorityQueue<Pending>()
    private val files = IdentityHashMap<FileDescriptor, Source>()
    private var spool: RandomAccessFile? = null
    private var spoolSource: Source? = null
    private var sequence = 0L
    private var running = false
    private var closed = false
    @Volatile var selectAll = true
        private set
    @Volatile var pendingBytes = 0L
        private set
    @Volatile var activeBytes = 0L
        private set
    @Volatile var error: String? = null
        private set
    val replaying: Boolean get() = activeBytes > 0L && error == null

    fun configure(options: CaptureParserOptions, queries: NativePcapQueries) = exclusive {
        check(!closed)
        queries.configure(options)
        ready.clear()
        var active = 0L
        for (i in queues.indices) {
            enabled[i] = CaptureFrameTypes.ids[i] in options.frameTypes
            val queue = queues[i]
            if (enabled[i] && queue.bytes != 0L) {
                active += queue.bytes
                ready.add(queue)
            }
        }
        selectAll = enabled.all { it }
        activeBytes = active
        error = null
        startWorker()
    }

    private fun startWorker() {
        if (ready.isNotEmpty() && !running && error == null) {
            running = true
            worker.execute(::drain)
        }
    }

    /** 返回true表示已交给解析器，false表示仅记下位置。缓冲区只在本次调用中使用。 */
    fun accept(
        source: Long, timestamp: Long, link: Int, original: Int, payload: ByteArray,
        file: FileDescriptor?, offset: Long, size: Int = payload.size, enqueue: Boolean = false,
    ): Boolean = lock.withLock {
        check(!closed)
        val index = if (!enqueue && selectAll && pendingBytes == 0L) -1 else CaptureFrameTypes.index(payload, size, link)
        if (index == -1 || !enqueue && enabled[index] && queues[index].bytes == 0L) {
            parser.acceptPacket(source, timestamp, link, original,
                if (size == payload.size) payload else payload.copyOf(size))
            return true
        }
        val input: Source
        val position: Long
        if (file != null && offset >= 0) {
            input = files.getOrPut(file) { Source(file, Os.dup(file)) }
            position = offset
        } else {
            // 管道型文档无法回读，仅顺序保存跳过的原始字节。
            val cache = spool ?: RandomAccessFile(File(directory, "deferred.bin"), "rw").also { spool = it }
            input = spoolSource ?: Source(null, cache.fd).also { spoolSource = it }
            position = cache.filePointer
            cache.write(payload, 0, size)
        }
        val queue = queues[index]
        val block = queue.blocks.peekLast()?.takeIf { it.end < it.files.size }
            ?: Block().also { queue.blocks.addLast(it) }
        val i = block.end++
        input.references++
        block.files[i] = input
        block.sequence[i] = sequence++
        block.offsets[i] = position
        block.timestamps[i] = timestamp
        block.sources[i] = source
        block.links[i] = link
        block.originals[i] = original
        block.lengths[i] = size
        val bytes = size + 16L
        queue.bytes += bytes
        pendingBytes += bytes
        if (enabled[index]) {
            activeBytes += bytes
            if (queue.bytes == bytes) {
                ready.add(queue)
                startWorker()
            }
        }
        false
    }

    private fun drain() {
        try {
            while (exclusive { replayOne() }) {
                // 每次只提交一帧，等待中的范围变更先于下一帧取得锁。
            }
        } finally {
            onChanged()
        }
    }

    private fun replayOne(): Boolean {
        if (closed || ready.isEmpty()) {
            running = false
            return false
        }
        try {
            val queue = ready.element()
            val block = queue.blocks.first
            val i = block.start
            val input = checkNotNull(block.files[i])
            val data = ByteArray(block.lengths[i])
            // 保持提交权，放开队列锁供文件读取线程追加位置。新位置只会排在当前帧之后。
            lock.unlock()
            try {
                var read = 0
                while (read < data.size) {
                    val count = Os.pread(input.fd, data, read, data.size - read, block.offsets[i] + read)
                    check(count > 0) { "原始数据已截断" }
                    read += count
                }
                parser.acceptPacket(block.sources[i], block.timestamps[i], block.links[i], block.originals[i], data)
            } finally {
                lock.lock()
            }
            // 成功提交之后才移动断点。改变队头前先从堆中取出。
            ready.remove()
            block.files[i] = null
            if (++block.start == block.end) queue.blocks.removeFirst()
            val bytes = data.size + 16L
            queue.bytes -= bytes
            pendingBytes -= bytes
            if (queue.blocks.isNotEmpty()) ready.add(queue)
            activeBytes -= bytes
            if (--input.references == 0L) {
                if (input.original != null) {
                    files.remove(input.original)
                    Os.close(input.fd)
                } else releaseSpool()
            }
            if (ready.isEmpty()) parser.flushInput()
            return true
        } catch (failure: Exception) {
            error = "补解析失败，" + (failure.message ?: "无法读取历史数据")
            running = false
            return false
        }
    }

    fun clear(keep: Boolean) = exclusive {
        check(!closed)
        parser.clear(keep)
        reset()
    }

    private fun releaseSpool() {
        val cache = spool ?: return
        spool = null
        spoolSource = null
        try { cache.setLength(0) } finally { cache.close() }
    }

    private fun reset() {
        ready.clear()
        queues.forEach {
            it.blocks.clear()
            it.bytes = 0L
        }
        sequence = 0L
        pendingBytes = 0L
        activeBytes = 0L
        error = null
        files.values.forEach { runCatching { Os.close(it.fd) } }
        files.clear()
        releaseSpool()
    }

    override fun close() = exclusive {
        closed = true
        worker.shutdown()
        reset()
    }
}
