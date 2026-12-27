package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONObject

internal data class PcapOverview(
    val session: Long = 0,
    val revision: Long = 0,
    val points: List<MonitorAccessPointSummary> = emptyList(),
    val disconnections: Int = 0,
    val bytes: Long = 0,
    val nonHandshakeBytes: Long = 0,
    val packets: Long = 0,
    val records: Int = 0,
)

internal data class PcapProgress(
    val stage: String,
    val file: String = "",
    val number: Int = 0,
    val total: Int = 0,
    val bytes: Long = 0,
    val size: Long? = null,
    val packets: Long = 0,
    val batchPackets: Long = 0,
    val points: Int = 0,
    val records: Long = 0,
    val mergedPoints: Int? = null,
)

internal data class PcapFrame(val overview: PcapOverview, val progress: PcapProgress?, val errors: List<String>)

private data class PcapDocument(val name: String, val size: Long?)

private fun ContentResolver.describe(uri: Uri): PcapDocument {
    val fallback = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "PCAP"
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    return try {
        query(uri, columns, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getColumnIndex(columns[0])
                val size = cursor.getColumnIndex(columns[1])
                return PcapDocument(
                    if (name >= 0) cursor.getString(name)?.takeIf { it.isNotBlank() } ?: fallback else fallback,
                    if (size >= 0 && !cursor.isNull(size)) cursor.getLong(size).takeIf { it > 0 } else null,
                )
            }
        }
        PcapDocument(fallback, null)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // 有些文档提供方允许读流，却不提供名称或长度。
        PcapDocument(fallback, null)
    }
}

/** 此仓库只拥有一个本地会话，索引键不会传给世界控制器。 */
private class PcapToolSource(app: Application) : CaptureRecordSource {
    override val cacheFolder = PcapToolSession.newFolder()
    private val directory = File(app.cacheDir, cacheFolder)
    @Volatile private var closed = false
    private val native = lazy {
        val instance = NativePcapParser(File(directory, "native").absolutePath, 0, 0)
        try {
            val result = JSONObject(instance.queryJson("""{"op":"useSessionCredentials"}"""))
            check(result.optBoolean("sessionOnly")) { "无法启用临时密码存储" }
            instance
        } catch (failure: Throwable) {
            instance.close()
            throw failure
        }
    }
    val parser: NativePcapParser get() = synchronized(this) {
        check(!closed) { "解析会话已关闭" }
        native.value
    }
    val queries by lazy { NativePcapQueries(parser) }
    override fun owns(module: Long) = !closed
    override suspend fun window(module: Long, request: CaptureReadWindow): MonitorCommunicationWindowPage {
        // 进程重建后，通信子页可能先于解析器主页开始读取。
        PcapToolSession.awaitStartup()
        return queries.window(request)
    }
    override suspend fun options(module: Long, request: CaptureReadOptions) = queries.options(request)
    override suspend fun records(module: Long, request: CaptureReadRecords) =
        queries.records(request.session, request.ranges, request.filter)

    override suspend fun detail(module: Long, request: CaptureReadDetail): MonitorCommunicationDetailPage {
        fun read() = queries.detail(request.session, request.bssid, request.mac, request.record, request.cursor, request.channel)
        val first = read()
        if (request.cursor != 0L || first.complete || first.channel !in decodedChannels) return first
        // 压缩正文由首次读取触发解码。等待已有工作结束，再冻结通道长度，截断的流也能返回。
        while (true) {
            val health = queries.health()
            val error = health.optString("contentError")
            check(error.isEmpty()) { error }
            if (!health.optBoolean("contentPending")) return read()
            delay(40)
        }
    }

    fun close() {
        synchronized(this) { closed = true }
        if (native.isInitialized()) native.value.close()
        if (directory.exists() && !directory.deleteRecursively()) {
            Log.e("PcapTool", "清理解析会话临时目录失败，将在下次启动时重试")
        }
    }

    private val decodedChannels = setOf(MonitorCommunicationChannel.REQUEST, MonitorCommunicationChannel.RESPONSE,
        MonitorCommunicationChannel.REQUEST_BODY, MonitorCommunicationChannel.RESPONSE_BODY)
}

internal class PcapToolViewModel(app: Application) : AndroidViewModel(app) {
    private val source = PcapToolSource(app)
    private val repository = CaptureRepository(app, source)
    private val resolver = app.contentResolver
    private val lifetime = viewModelScope.coroutineContext.job
    private val mutableOverview = MutableStateFlow(PcapOverview())
    private val mutableProgress = MutableStateFlow<PcapProgress?>(null)
    private val mutableErrors = MutableStateFlow<List<String>>(emptyList())
    val overview = mutableOverview.asStateFlow()
    val progress = mutableProgress.asStateFlow()
    val errors = mutableErrors.asStateFlow()
    private var displayedFrame: PcapFrame? = null
    var closingFrame by mutableStateOf<PcapFrame?>(null)
        private set
    @Volatile private var appliedPasswords: Map<String, String> = emptyMap()
    @Volatile private var opened = false
    private var nextSource = System.currentTimeMillis()

    val reader: CaptureReader = object : CaptureReader(repository, 0L, app) {
        override val changes = overview.map { Unit }
        override suspend fun state(): WorldCaptureState? = null
        override suspend fun accessPoints(session: Long) = overview.value.points

        override suspend fun exportRecord(record: MonitorCommunicationRecord, destination: Uri) = withContext(Dispatchers.IO) {
            // 文件详情只导出选中的记录，缺少编号时不能退化成导出整个设备。
            val id = requireNotNull(record.handshake?.id?.takeIf(String::isNotBlank)) { "缺少握手记录编号" }
            val filter = JSONObject().put("bssid", record.bssid).put("mac", record.deviceMac).put("handshake", id)
            val parser = source.parser
            requireNotNull(resolver.openFileDescriptor(destination, "wt")) { "无法打开保存位置" }.use { descriptor ->
                parser.writePcap(descriptor.fd, filter.toString())
            }
        }
    }

    init {
        viewModelScope.launch {
            PcapToolSession.passwords.collect {
                // 另一窗口可能在本会话导入期间保存密码。等当前任务完成后只同步最新版本。
                awaitIdle()
                if (appliedPasswords != PcapToolSession.passwords.value) execute("正在同步网络密码") {}
            }
        }
    }

    private suspend fun awaitIdle() {
        // 从文件选择器和共享密码流同时恢复时，前一个等待者可能已经启动了下一项任务。
        while (progress.value != null) progress.first { it == null }
    }

    fun displayed(frame: PcapFrame) {
        displayedFrame = frame
    }

    fun freezeFrame() {
        closingFrame = displayedFrame ?: PcapFrame(overview.value, progress.value, errors.value)
    }

    fun open() {
        if (!opened) refresh()
    }

    fun refresh() = execute("正在读取本地数据") {}

    fun clear(handshakesOnly: Boolean) = execute(if (handshakesOnly) "正在清空非握手数据" else "正在清空抓取数据") {
        source.parser.clear(handshakesOnly)
    }

    fun importFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        // 在系统文件选择器停留时进程可能重建，选择结果可与首次缓存读取同时到达。
        viewModelScope.launch {
            awaitIdle()
            startImport(uris)
        }
    }

    private fun startImport(uris: List<Uri>) {
        execute("正在打开文件") { failures ->
            var submitted = 0L
            for ((i, uri) in uris.withIndex()) {
                currentCoroutineContext().ensureActive()
                val document = resolver.describe(uri)
                val file = PcapProgress("正在解析数据包", document.name, i + 1, uris.size,
                    size = document.size, batchPackets = submitted)
                mutableProgress.value = file
                var pcap: PcapInput? = null
                try {
                    val parser = source.parser
                    val id = ++nextSource
                    requireNotNull(resolver.openInputStream(uri)) { "无法打开文档" }.use { stream ->
                        val input = PcapInput(stream)
                        pcap = input
                        val job = currentCoroutineContext().job
                        var nextTick = 0L
                        while (input.submitNext(parser, id)) {
                            job.ensureActive()
                            val now = SystemClock.elapsedRealtime()
                            if (now >= nextTick) {
                                publishFile(file, input)
                                nextTick = now + 150L
                            }
                        }
                        publishFile(file, input)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val count = pcap?.packets ?: 0L
                    val partial = if (count > 0) "，已提交前" + count + "个完整包" else ""
                    failures += document.name + "，" + (error.message ?: "无法读取PCAP") + partial
                }
                submitted += pcap?.packets ?: 0L
                // 坏文件仍可能包含有效的前缀。提交失败必须停止本批，避免报告虚假的成功。
                source.parser.flushInput()
            }
            mutableProgress.value = PcapProgress("正在合并解析结果", batchPackets = submitted)
        }
    }

    private fun publishFile(file: PcapProgress, input: PcapInput) {
        val health = source.queries.health()
        mutableProgress.value = file.copy(bytes = input.bytes, packets = input.packets,
            batchPackets = file.batchPackets + input.packets, points = health.optInt("accessPointCount"),
            records = health.optLong("visibleRecordCount"))
    }

    private suspend fun syncPasswords() {
        val target = PcapToolSession.passwords.value
        if (appliedPasswords == target) return
        val current = appliedPasswords.toMutableMap()
        val changes = (current.keys + target.keys).filter { current[it] != target[it] }
        val previous = mutableProgress.value
        try {
            for ((index, ssid) in changes.withIndex()) {
                currentCoroutineContext().ensureActive()
                mutableProgress.value = PcapProgress("正在同步网络密码（" + (index + 1) + "/" + changes.size + "）")
                val password = target[ssid]
                // 空密码仅撤销该网络的输入。已解析记录保留，原生历史队列只读取未解码的包。
                source.parser.updateCredential(ssid.toByteArray(), password.orEmpty(), password?.length == 64)
                if (password == null) current.remove(ssid) else current[ssid] = password
            }
        } finally {
            appliedPasswords = current
            mutableProgress.value = previous
        }
    }

    private fun execute(stage: String, operation: suspend (MutableList<String>) -> Unit) {
        if (!lifetime.isActive || !mutableProgress.compareAndSet(null, PcapProgress(stage))) return
        mutableErrors.value = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            val failures = mutableListOf<String>()
            try {
                PcapToolSession.awaitStartup()
                syncPasswords()
                try {
                    operation(failures)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    failures += error.message ?: "操作失败"
                }
                // 文件读取期间保存的密码与本批数据一起更新，保留本批的文件错误提示。
                syncPasswords()
                reload(failures)
                opened = true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: LinkageError) {
                failures += "无法加载原生PCAP解析器，" + error.message.orEmpty()
            } catch (error: Exception) {
                failures += error.message ?: "读取解析结果失败"
            } finally {
                mutableErrors.value = failures.toList()
                mutableProgress.value = null
            }
        }
    }

    private suspend fun settle(failures: MutableList<String>): JSONObject {
        while (true) {
            currentCoroutineContext().ensureActive()
            val state = source.queries.health()
            val errors = listOf("historyError", "metadataError", "contentError").map { state.optString(it) }.filter { it.isNotBlank() }
            val stage = when {
                state.optBoolean("historyPending") && state.optBoolean("keyPreparationPending") -> "正在更新网络解密状态"
                state.optBoolean("historyPending") -> "正在更新历史数据"
                state.optBoolean("contentPending") -> "正在解析通信正文"
                state.optBoolean("metadataPending") -> "正在更新历史记录中的网络和设备信息"
                else -> null
            }
            if (stage == null || errors.isNotEmpty()) {
                failures += errors
                return state
            }
            mutableProgress.value = mutableProgress.value?.copy(stage = stage,
                points = state.optInt("accessPointCount"), records = state.optLong("visibleRecordCount"))
            delay(100)
        }
    }

    private suspend fun reload(failures: MutableList<String>) {
        val state = settle(failures)
        val session = state.getLong("sessionGeneration")
        val loading = PcapProgress("正在合并接入点", batchPackets = progress.value?.batchPackets ?: 0,
            points = state.optInt("accessPointCount"), records = state.optLong("visibleRecordCount"))
        mutableProgress.value = loading
        val points = pages(onPage = { count ->
            mutableProgress.value = loading.copy(mergedPoints = count)
        }) { after ->
            val page = source.queries.accessPoints(session, after)
            check(!page.reset) { "解析会话已更新" }
            page.values to page.nextAfter
        }
        val dropped = state.optLong("droppedPackets")
        val evicted = state.optLong("evictedPackets")
        val skipped = state.optLong("analysisCapacitySkips")
        if (dropped + evicted + skipped > 0) {
            failures += "存储空间不足，累计丢弃" + dropped + "个包，淘汰" + evicted + "个包，跳过" + skipped + "次解析"
        }
        mutableOverview.value = PcapOverview(session, state.getLong("revision"), points,
            state.optInt("disconnectionCount"), state.optLong("retainedCaptureBytes"),
            state.optLong("nonHandshakeBytes"), state.optLong("retainedPackets"),
            state.optLong("visibleRecordCount").coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    suspend fun devices(session: Long, bssid: String) = pages { after ->
        val page = source.queries.devices(session, bssid, after)
        check(!page.reset) { "解析会话已更新" }
        page.values.map { device ->
            // 工具不向服务查询已保存网络，避免将无密码的离线数据一直显示为加载中。
            if (device.decryptionStatus == MonitorDecryptionStatus.LOADING)
                device.copy(decryptionStatus = MonitorDecryptionStatus.NO_PASSWORD)
            else device
        } to page.nextAfter
    }

    suspend fun handshakes(session: Long, bssid: String, mac: String) = pages { after ->
        val page = source.queries.handshakes(session, bssid, mac, after, publishedOnly = false)
        check(!page.reset) { "解析会话已更新" }
        page.values to page.nextAfter
    }

    suspend fun disconnections(session: Long) = pages { after ->
        val page = source.queries.disconnections(session, after)
        check(!page.reset) { "解析会话已更新" }
        page.values to page.nextAfter
    }

    private suspend fun <T> pages(
        onPage: ((Int) -> Unit)? = null,
        fetch: (String?) -> Pair<List<T>, String?>,
    ): List<T> = withContext(Dispatchers.IO) {
        val values = ArrayList<T>()
        var after: String? = null
        do {
            ensureActive()
            val (page, next) = fetch(after)
            values.addAll(page)
            onPage?.invoke(values.size)
            after = next
        } while (after != null)
        values
    }

    override fun onCleared() {
        // 取消读取后再释放索引和JNI句柄，避免在主线程等待原生事务结束。
        CoroutineScope(Dispatchers.IO).launch {
            lifetime.join()
            appliedPasswords = emptyMap()
            try {
                try { repository.close() } finally { source.close() }
            } catch (failure: Exception) {
                Log.e("PcapTool", "关闭解析会话失败，将在下次启动时清理残留缓存", failure)
            }
        }
        super.onCleared()
    }
}
