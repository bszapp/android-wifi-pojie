package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import io.github.bszapp.wifitoolbox.contract.wifilist.*
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** App 所有的只读详情快照。正文全部落盘，每块与单次 IPC 限制为 64 KiB。 */
class MonitorCommunicationDetailCache(private val context: Context, private val folder: String = "capture-details") {
    private data class Channel(val size: Long, val complete: Boolean, val binary: Boolean)

    /** 在现有落盘路径中检验UTF-8。compact保留跨页字符，最后才判定不完整的尾部。 */
    private class StreamPreview {
        private val decoder = Charsets.UTF_8.newDecoder()
        private val input = ByteBuffer.allocate(4096)
        private val output = CharBuffer.allocate(4096)
        var binary = false
            private set

        fun append(bytes: ByteArray, count: Int) {
            if (binary) return
            for (i in 0 until count) {
                val value = bytes[i].toInt()
                if (value in 0..8 || value in 14..31 || value == 127) {
                    binary = true
                    return
                }
            }
            var offset = 0
            while (offset < count) {
                val size = minOf(input.remaining(), count - offset)
                input.put(bytes, offset, size)
                offset += size
                input.flip()
                output.clear()
                if (decoder.decode(input, output, false).isError) {
                    binary = true
                    return
                }
                input.compact()
            }
        }

        fun finish(): Boolean {
            if (binary) return true
            input.flip()
            output.clear()
            // Android解码器可能将未结束的字节保存在内部，flush才会报告残缺字符。
            if (decoder.decode(input, output, true).isError || input.hasRemaining()) return true
            return decoder.flush(output).isError
        }
    }
    fun binaryPreview(page: MonitorCommunicationDetailPage): Boolean {
        if (page.channel !in STREAM_CHANNELS || page.record?.type !in listOf(MonitorCommunicationType.TCP, MonitorCommunicationType.UDP)) return false
        val preview = StreamPreview()
        preview.append(page.bytes, page.bytes.size)
        return if (page.nextCursor < 0) preview.finish() else preview.binary
    }

    private data class Snapshot(val directory: File, val session: Long, @Volatile var record: MonitorCommunicationRecord,
        @Volatile var channels: Map<MonitorCommunicationChannel, Channel>, val valid: () -> Boolean,
        @Volatile var needsRefresh: Boolean = false, @Volatile var released: Boolean = false,
        var refreshVersion: Long = 0L, val refreshLock: Mutex = Mutex(),
        var active: File = File(directory, "0"))
    private val snapshots = mutableMapOf<String, Snapshot>()
    private val root by lazy {
        File(context.cacheDir, folder).apply {
            // 上次应用进程留下的临时快照没有可恢复的服务连接所有权。
            if (exists()) check(deleteRecursively())
            check(mkdirs())
        }
    }
    private val viewed by lazy {
        SQLiteDatabase.openOrCreateDatabase(File(root, "viewed.db"), null).apply {
            execSQL("CREATE TABLE viewed(id TEXT PRIMARY KEY)")
        }
    }
    private var viewedScope: Pair<Long, Long>? = null

    suspend fun prepare(session: Long, id: String, valid: () -> Boolean,
        read: (String, Long, MonitorCommunicationChannel) -> MonitorCommunicationDetailPage,
        progress: (Long, Long) -> Unit): String {
        check(valid()) { "抓包数据已重置" }
        val initial = read(id, 0, MonitorCommunicationChannel.DETAIL)
        val record = requireNotNull(initial.record) { "通信记录不存在" }
        // 完整快照先冻结各通道长度，录制继续增长不会延长本次预取。
        val heads = CACHED_CHANNELS.associateWith { channel ->
            currentCoroutineContext().ensureActive()
            check(valid()) { "抓包数据已重置" }
            val sourceId = record.tcpStreamId.takeIf { it.isNotEmpty() && channel in STREAM_CHANNELS } ?: id
            if (channel == MonitorCommunicationChannel.DETAIL) initial
            else if (record.handshake != null) initial.copy(channel = channel, bytes = byteArrayOf(), totalBytes = 0, nextCursor = -1)
            else read(sourceId, 0, channel)
        }
        return store(session, record, valid, heads, { source, cursor, channel -> read(source, cursor, channel) }, progress)
    }

    /** 页面只请求当前通道。首块可直接展示，导出仍须等待整个通道落盘。 */
    suspend fun prepareChannel(session: Long, head: MonitorCommunicationDetailPage,
        valid: () -> Boolean, read: suspend (Long) -> MonitorCommunicationDetailPage,
        preview: suspend (MonitorCommunicationDetailPage) -> Unit): String {
        currentCoroutineContext().ensureActive()
        check(valid()) { "抓包数据已重置" }
        val metadata = requireNotNull(head.record) { "通信记录不存在" }
        check(head.sessionGeneration == session && head.recordId == metadata.id) { "通信详情已变更" }
        return store(session, metadata, valid, mapOf(head.channel to head), { _, cursor, _ -> read(cursor) },
            progress = { _, _ -> }, preview = preview)
    }

    private suspend fun store(session: Long, record: MonitorCommunicationRecord, valid: () -> Boolean,
        heads: Map<MonitorCommunicationChannel, MonitorCommunicationDetailPage>,
        read: suspend (String, Long, MonitorCommunicationChannel) -> MonitorCommunicationDetailPage,
        progress: (Long, Long) -> Unit, preview: (suspend (MonitorCommunicationDetailPage) -> Unit)? = null): String {
        val token = UUID.randomUUID().toString()
        val directory = File(root, token).apply { check(mkdir()) }
        var committed = false
        try {
            fun checkCurrent() { check(valid()) { "抓包数据已重置" } }
            checkCurrent()
            val total = heads.values.sumOf { it.totalBytes }
            var copied = 0L
            progress(0, total)
            val active = File(directory, "0").apply { check(mkdir()) }
            val channels = heads.mapValues { (channel, head) ->
                val info = copyChannel(active, session, channel, head, ::checkCurrent,
                    { cursor -> read(head.recordId, cursor, channel) }, { progress(copied + it, total) }, preview)
                copied += head.totalBytes
                info
            }
            checkCurrent()
            synchronized(snapshots) {
                snapshots[token] = Snapshot(directory, session, record, channels, valid)
            }
            committed = true
            return token
        } finally {
            if (!committed) directory.deleteRecursively()
        }
    }

    private fun snapshot(token: String): Snapshot = synchronized(snapshots) {
        requireNotNull(snapshots[token]) { "详情快照已释放" }.also { check(it.valid()) { "抓包数据已重置" } }
    }

    fun hasPendingRefresh(): Boolean = synchronized(snapshots) { snapshots.values.any { it.needsRefresh && it.valid() && !it.released } }

    fun invalidate(changedIds: Set<String>) = synchronized(snapshots) {
        snapshots.values.forEach { snapshot ->
            if (snapshot.record.id in changedIds || snapshot.record.tcpStreamId in changedIds) synchronized(snapshot) {
                snapshot.refreshVersion++; snapshot.needsRefresh = true
            }
        }
    }

    // 服务游标沿用原有偏移。被滚动淘汰的数据不占本地文件空间，也不写入占位字节。
    private suspend fun copyChannel(directory: File, session: Long, channel: MonitorCommunicationChannel,
        head: MonitorCommunicationDetailPage, checkCurrent: () -> Unit,
        read: suspend (Long) -> MonitorCommunicationDetailPage, progress: (Long) -> Unit = {},
        firstPage: (suspend (MonitorCommunicationDetailPage) -> Unit)? = null): Channel {
        var written = 0L
        require(head.sessionGeneration == session && head.totalBytes >= 0)
        val preview = if (channel in STREAM_CHANNELS && head.record?.type in listOf(MonitorCommunicationType.TCP, MonitorCommunicationType.UDP)) StreamPreview() else null
        File(directory, channel.name).outputStream().buffered().use { output ->
            DataOutputStream(File(directory, channel.name + ".lines").outputStream().buffered()).use { lines ->
                var cursor = 0L
                while (cursor < head.totalBytes) {
                    currentCoroutineContext().ensureActive()
                    checkCurrent()
                    val page = if (cursor == 0L) head else read(cursor)
                    check(page.sessionGeneration == session && page.channel == channel && page.recordId == head.recordId &&
                        page.cursor >= cursor && page.bytes.size <= 65536) {
                        "通信详情游标无效"
                    }
                    val next = if (page.nextCursor < 0) page.totalBytes else page.nextCursor
                    check(next > cursor && next >= page.cursor + page.bytes.size) { "通信详情预取未前进" }
                    val count = minOf(page.bytes.size.toLong(), (head.totalBytes - page.cursor).coerceAtLeast(0)).toInt()
                    val boundary = ((65536 - written % 65536) % 65536).toInt()
                    if (boundary < count) {
                        var line = page.startLine
                        for (i in 0 until boundary) if (page.bytes[i] == 10.toByte()) line++
                        lines.writeLong(line)
                    }
                    preview?.append(page.bytes, count)
                    output.write(page.bytes, 0, count)
                    written += count
                    cursor = minOf(next, head.totalBytes)
                    progress(cursor)
                    if (page === head && firstPage != null && written > 0 && cursor < head.totalBytes) {
                        checkCurrent()
                        // 首块只公布实际可读的本地字节，不能把已淘汰的服务游标当成本地偏移。
                        firstPage(head.copy(cursor = 0, previousCursor = -1, nextCursor = -1, totalBytes = written,
                            complete = false, binary = preview?.binary == true))
                    }
                }
            }
        }
        return Channel(written, head.complete, preview?.finish() == true)
    }

    /** 滚动淘汰可能改变旧页。所有通道成功落盘后，再一起切换读取目录。 */
    suspend fun refresh(changedIds: Set<String>, onlyToken: String? = null, read: (String, String, String, Long, MonitorCommunicationChannel) -> MonitorCommunicationDetailPage) {
        val targets = synchronized(snapshots) { if (onlyToken == null) snapshots.values.toList() else listOfNotNull(snapshots[onlyToken]) }
        for (snapshot in targets) snapshot.refreshLock.withLock {
            if (!snapshot.valid() || snapshot.released || (!snapshot.needsRefresh &&
                snapshot.record.id !in changedIds && snapshot.record.tcpStreamId !in changedIds)) return@withLock
            snapshot.needsRefresh = true
            val refreshVersion = synchronized(snapshot) { snapshot.refreshVersion }
            val stage = File(snapshot.directory, if (snapshot.active.name == "0") "1" else "0")
            fun checkCurrent() { check(snapshot.valid() && !snapshot.released) { "详情快照已失效" } }
            try {
                check(stage.isDirectory || stage.mkdir())
                val record = snapshot.record
                val head = read(record.bssid, record.deviceMac, record.id, 0, MonitorCommunicationChannel.DETAIL)
                val metadata = requireNotNull(head.record)
                val channels = CACHED_CHANNELS.associateWith { channel ->
                    currentCoroutineContext().ensureActive()
                    checkCurrent()
                    val id = metadata.tcpStreamId.takeIf { it.isNotEmpty() && channel in STREAM_CHANNELS } ?: metadata.id
                    fun page(cursor: Long) = read(metadata.bssid, metadata.deviceMac, id, cursor, channel)
                    val first = when {
                        channel == MonitorCommunicationChannel.DETAIL -> head
                        metadata.handshake != null -> head.copy(channel = channel, bytes = byteArrayOf(), totalBytes = 0, nextCursor = -1)
                        else -> page(0)
                    }
                    copyChannel(stage, snapshot.session, channel, first, ::checkCurrent, { cursor -> page(cursor) })
                }
                checkCurrent()
                val previous = synchronized(snapshot) {
                    val previous = snapshot.active
                    snapshot.active = stage
                    snapshot.record = metadata
                    snapshot.channels = channels
                    snapshot.needsRefresh = snapshot.refreshVersion != refreshVersion
                    previous
                }
                previous.deleteRecursively()
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                if (snapshot.valid() && !snapshot.released) throw error
            }
        }
    }

    fun read(token: String, cursor: Long, channel: MonitorCommunicationChannel): MonitorCommunicationDetailPage {
        val snapshot = snapshot(token)
        return synchronized(snapshot) {
            val info = snapshot.channels.getValue(channel)
            require(cursor in 0..info.size && cursor % 65536 == 0L)
            val bytes = ByteArray(minOf(65536L, info.size - cursor).toInt())
            RandomAccessFile(File(snapshot.active, channel.name), "r").use { it.seek(cursor); it.readFully(bytes) }
            val line = if (bytes.isEmpty()) 1L else RandomAccessFile(File(snapshot.active, channel.name + ".lines"), "r").use {
                it.seek(cursor / 65536 * 8); it.readLong()
            }
            check(snapshot.valid() && !snapshot.released) { "抓包数据已重置" }
            MonitorCommunicationDetailPage(snapshot.session, snapshot.record.id, cursor,
                if (cursor == 0L) -1 else cursor - 65536, if (cursor + bytes.size >= info.size) -1 else cursor + bytes.size,
                bytes, info.size, info.complete, channel, snapshot.record, line, info.binary)
        }
    }

    suspend fun save(token: String, channel: MonitorCommunicationChannel, destination: Uri) {
        val snapshot = snapshot(token)
        val (stream, limit) = synchronized(snapshot) {
            File(snapshot.active, channel.name).inputStream() to snapshot.channels.getValue(channel).size
        }
        stream.buffered().use { input ->
            requireNotNull(context.contentResolver.openOutputStream(destination, "wt")).buffered().use { output ->
                val buffer = ByteArray(65536)
                var remaining = limit
                while (remaining > 0) {
                    currentCoroutineContext().ensureActive()
                    check(snapshot.valid()) { "抓包数据已重置" }
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    check(count > 0) { "本地详情文件不完整" }
                    output.write(buffer, 0, count)
                    remaining -= count
                }
            }
        }
    }

    fun release(token: String) {
        synchronized(snapshots) { snapshots.remove(token)?.also { it.released = true } }?.directory?.deleteRecursively()
    }

    @Synchronized private fun setViewedScope(generation: Long, session: Long) {
        if (viewedScope != (generation to session)) {
            viewed.execSQL("DELETE FROM viewed")
            viewedScope = generation to session
        }
    }

    @Synchronized fun viewed(generation: Long, session: Long, ids: List<String>): Set<String> {
        setViewedScope(generation, session)
        if (ids.isEmpty()) return emptySet()
        require(ids.size <= 256)
        return viewed.rawQuery("SELECT id FROM viewed WHERE id IN (${ids.joinToString(",") { "?" }})", ids.toTypedArray()).use {
            buildSet { while (it.moveToNext()) add(it.getString(0)) }
        }
    }

    @Synchronized fun markViewed(generation: Long, session: Long, id: String) {
        setViewedScope(generation, session)
        viewed.execSQL("INSERT OR IGNORE INTO viewed(id) VALUES(?)", arrayOf(id))
    }

    private companion object {
        val CACHED_CHANNELS = MonitorCommunicationChannel.entries.filterNot {
            it == MonitorCommunicationChannel.PACKETS || it == MonitorCommunicationChannel.PACKET_BYTES
        }
        val STREAM_CHANNELS = setOf(MonitorCommunicationChannel.RAW_UPLOAD, MonitorCommunicationChannel.RAW_DOWNLOAD)
    }
}
