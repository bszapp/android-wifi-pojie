package io.github.bszapp.wifitoolbox.service.world.modules.capture

import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.WorldTransport
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/** 服务进程按可信安装目录的绝对路径加载原生解析器。 */
internal class NativeWorldCaptureRecorder(
    id: Long,
    library: File,
    cacheRoot: File,
    savedNetworks: () -> List<android.net.wifi.WifiConfiguration>,
    reportError: (String, Throwable) -> Unit,
    onChanged: () -> Unit,
    inputState: () -> String,
) : CaptureRecorder {
    private val stem = "wc-" + id + "-" + UUID.randomUUID() + "-native"
    private val directory = File(cacheRoot, stem)
    private val parser = run {
        check(library.isFile) { "找不到原生监听解析器" }
        NativePcapParser.load(library.absolutePath)
        check(directory.mkdirs()) { "无法创建原生监听缓存目录" }
        android.system.Os.chmod(directory.absolutePath, 448) // 0700
        NativePcapParser(directory.absolutePath, 0L, 0L)
    }
    private val packets = DeferredPcapInput(parser, directory)
    private val session = NativeCaptureSession(parser, savedNetworks, onChanged, reportError, inputState)
    private var networkEvents: AutoCloseable? = null
    fun updateInput(state: String, unread: Long) = session.updateInput(state, unread)
    val snapshot get() = session.snapshot
    private val queries = session.queries
    private val reportErrorCallback = reportError
    private val onChangedCallback = onChanged
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "native-capture-clear").apply { isDaemon = true }
    }
    private val lock = Any()
    private var dirty = false
    private var clearBarrier: CountDownLatch? = null
    private val operationSequence = AtomicLong()
    private var clearJob: Future<*>? = null
    private var clearCancelled = false
    @Volatile private var closed = false

    @Volatile override var recording: Boolean = false
        private set
    @Volatile private var progress: MonitorCaptureClearProgress? = null

    override val analysisError: String?
        get() = session.analysisError

    init {
        session.start()
        networkEvents = observeSavedNetworks(session::savedNetworksChanged, reportError)
    }

    fun configure(options: CaptureParserOptions) = packets.configure(options, queries)

    override fun start() {
        check(!closed) { "原生录制器已关闭" }
        recording = true
    }

    override fun clear(keep: Boolean) {
        val barrier = CountDownLatch(1)
        synchronized(lock) {
            check(!closed) { "原生录制器已关闭" }
            check(clearBarrier == null) { "原生录制器正在清理" }
            val operation = operationSequence.incrementAndGet()
            progress = MonitorCaptureClearProgress(keep, true, MonitorCaptureClearStage.PREPARING, 0L, bytes(), operation)
            clearBarrier = barrier
            clearCancelled = false
            clearJob = executor.submit {
                val switching = synchronized(lock) {
                    if (closed) return@submit
                    if (clearCancelled) false else {
                        progress = progress?.copy(stage = MonitorCaptureClearStage.SWITCHING)
                        true
                    }
                }
                val result = runCatching {
                    if (switching) {
                        packets.clear(keep)
                        val size = bytes()
                        MonitorCaptureClearProgress(keep, false, MonitorCaptureClearStage.FINISHED, size, size, operation)
                    } else null
                }
                synchronized(lock) {
                    if (closed) return@submit
                    progress = result.getOrNull()
                    clearBarrier = null
                    barrier.countDown()
                }
                result.exceptionOrNull()?.let { reportErrorCallback("清理原生监听缓存", it) }
                onChangedCallback()
            }
        }
    }

    override fun clearProgress(): MonitorCaptureClearProgress? = progress

    override fun interruptClear(operation: Long) {
        synchronized(lock) {
            if (clearBarrier == null || progress?.operationId != operation || progress?.stage != MonitorCaptureClearStage.PREPARING) return
            clearCancelled = true
        }
    }

    override fun settleClear() = Unit

    override fun acceptFrame(source: Long, record: io.github.bszapp.wifitoolbox.service.PcapRecord) {
        val header = record.header
        val length = record.bytes.size
        require(header.size >= 16) { "监听包头长度无效" }
        val packetHeader = ByteBuffer.wrap(header, 0, 16).order(ByteOrder.LITTLE_ENDIAN)
        val seconds = packetHeader.int.toLong() and 0xffffffffL
        val micros = packetHeader.int.toLong() and 0xffffffffL
        val included = packetHeader.int
        val original = packetHeader.int
        require(included >= 0 && original >= included && included == length) { "监听包长度与包头不一致" }
        require(length <= 16 * 1024 * 1024) { "监听包超过原生解析上限" }
        // 清理期间让当前输入等待。切换完成、失败、取消和关闭都会放行，无须额外保留整批帧。
        while (true) {
            val barrier = synchronized(lock) {
                // 收包状态只控制写入源。已冻结的读者仍须消费截止位置之前的帧。
                if (closed) return
                clearBarrier ?: run {
                    if (packets.accept(source, seconds * 1_000_000_000L + micros * 1_000L, 127, original,
                            record.bytes, record.file, record.payloadOffset)) dirty = true
                    return
                }
            }
            barrier.await()
        }
    }

    override fun flush() {
        synchronized(lock) {
            if (!closed && dirty) {
                parser.flushInput()
                dirty = false
            }
        }
    }

    override fun stop() {
        recording = false
    }

    override fun changes(session: Long, revision: Long): MonitorChangesPage = queries.changes(session, revision)
    override fun range(): MonitorCommunicationRange = queries.range()
    fun window(request: CaptureReadWindow) = queries.window(request)
    fun options(request: CaptureReadOptions) = queries.options(request)
    override fun records(session: Long, ranges: LongArray, filter: String): MonitorCommunicationPage = queries.records(session, ranges, filter)
    override fun search(session: Long, keyword: String, after: Long, through: Long): MonitorCommunicationSearchPage =
        queries.search(session, keyword, after, through)
    override fun updates(after: Long): WorldRecordUpdates = queries.updates(after)
    override fun detail(session: Long, bssid: String, mac: String, record: String, cursor: Long, channel: String): MonitorCommunicationDetailPage =
        queries.detail(session, bssid, mac, record, cursor, channel)
    override fun accessPoints(): List<MonitorAccessPoint> = queries.allAccessPoints()
    override fun entityCounts(): Triple<Int, Int, Long> = queries.entityCounts()
    override fun accessPoints(session: Long, after: String?): MonitorAccessPointPage = queries.accessPoints(session, after)
    override fun devices(session: Long, bssid: String, after: String?): MonitorDevicePage = queries.devices(session, bssid, after)
    override fun handshakes(session: Long, bssid: String, mac: String, after: String?): MonitorHandshakePage =
        queries.handshakes(session, bssid, mac, after)
    override fun disconnections(session: Long, after: String?): MonitorDisconnectionPage = queries.disconnections(session, after)
    override fun nonHandshakeBytes(): Long = queries.nonHandshakeBytes()
    override fun bytes(): Long = queries.bytes()

    override fun exportRecord(bssid: String, device: String, handshake: String, disconnection: String, subtypes: Array<String>): ParcelFileDescriptor {
        val filter = JSONObject().put("bssid", bssid).put("mac", device)
        if (handshake.isNotBlank()) filter.put("handshake", handshake)
        else if (disconnection.isNotBlank()) filter.put("disconnection", disconnection)
        else if (subtypes.isNotEmpty()) filter.put("subtypes", JSONArray(subtypes.toList()))
        return exportFilter(filter)
    }

    override fun export(): ParcelFileDescriptor = exportFilter(JSONObject())

    private fun exportFilter(filter: JSONObject): ParcelFileDescriptor {
        flush()
        val output = File(directory, "export-" + UUID.randomUUID() + ".pcap")
        check(output.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "无法创建原生导出文件" }
        try {
            ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or ParcelFileDescriptor.MODE_WRITE_ONLY).use { descriptor ->
                parser.writePcap(descriptor.fd, filter.toString())
            }
            val length = output.length()
            check(length >= 24L) { "原生导出文件无效" }
            return WorldTransport.pcap(length, { output.delete() }) { target ->
                output.inputStream().use { it.copyTo(target, 65536) }
            }
        } catch (error: Throwable) {
            output.delete()
            throw error
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            recording = false
            clearBarrier?.countDown()
            clearBarrier = null
        }
        clearJob?.cancel(false)
        executor.shutdown()
        runCatching { executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) }
        networkEvents?.close()
        try { packets.close() } finally { session.close() }
        directory.deleteRecursively()
    }
}
