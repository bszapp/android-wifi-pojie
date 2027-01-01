package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.app.Application
import android.content.ContentResolver
import android.net.Uri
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import org.json.JSONArray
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
    val deferredBytes: Long = 0L,
)

internal data class PcapFrame(val overview: PcapOverview, val busy: Boolean, val errors: List<String>)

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
    private val deferred = lazy { DeferredPcapInput(parser, directory) }
    val packets get() = deferred.value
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
        try {
            if (deferred.isInitialized()) deferred.value.close()
        } finally {
            if (native.isInitialized()) native.value.close()
        }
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
    private val mutableBusy = MutableStateFlow(false)
    private val updates = Channel<Unit>(Channel.CONFLATED)
    private val passwordLock = Mutex()
    @Volatile private var unreadBytes = 0L
    private val mutableErrors = MutableStateFlow<List<String>>(emptyList())
    val overview = mutableOverview.asStateFlow()
    val busy = mutableBusy.asStateFlow()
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
        viewModelScope.launch(Dispatchers.IO) {
            PcapToolSession.passwords.collect {
                if (appliedPasswords != PcapToolSession.passwords.value) background {
                    syncPasswords()
                }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            for (signal in updates) background {
                do {
                    val working = mutableBusy.value || source.packets.replaying
                    val state = source.queries.health()
                    val pending = working || state.optBoolean("historyPending") ||
                        state.optBoolean("metadataPending") || state.optBoolean("contentPending")
                    publishBacklog(state)
                    val errors = listOf("historyError", "metadataError", "contentError")
                        .map { state.optString(it) }.filter { it.isNotBlank() } + listOfNotNull(source.packets.error)
                    if (errors.isNotEmpty()) mutableErrors.update { (it + errors).distinct() }
                    val previous = overview.value
                    if (!pending || previous.session != state.optLong("sessionGeneration") ||
                        previous.revision != state.optLong("revision") || previous.records != state.optInt("visibleRecordCount") ||
                        previous.deferredBytes == 0L && source.packets.pendingBytes > 0L || forceRefresh) {
                        forceRefresh = false
                        reload(state)
                    }
                    if (pending) delay(150)
                } while (pending && isActive)
            }
        }
    }

    @Volatile private var forceRefresh = false
    private fun notifyChange() {
        forceRefresh = true
        updates.trySend(Unit)
    }

    private fun publishBacklog(state: JSONObject) {
        if (parserOptions.frameTypes != appliedOptions.frameTypes) return
        mutableReplayBytes.value = appliedOptions.backlogBytes(
            source.packets.activeBytes, state.optLong("historyBytes"), unreadBytes)
    }

    private suspend fun background(block: suspend () -> Unit) {
        try {
            PcapToolSession.awaitStartup()
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: LinkageError) {
            report("无法加载原生PCAP解析器，" + error.message.orEmpty())
        } catch (error: Exception) {
            report(error.message ?: "读取解析结果失败")
        }
    }

    private fun report(message: String) {
        mutableErrors.update { (it + message).distinct() }
    }

    fun displayed(frame: PcapFrame) {
        displayedFrame = frame
    }

    fun freezeFrame() {
        closingFrame = displayedFrame ?: PcapFrame(overview.value, busy.value, errors.value)
    }

    fun open() {
        if (!opened) refresh()
    }

    private val optionLock = Mutex()
    private var rangeUpdate: Job? = null
    @Volatile private var appliedOptions = CaptureParserOptions()
    var parserOptions by mutableStateOf(appliedOptions)
        private set
    private val mutableReplayBytes = MutableStateFlow(0L)
    val replayBytes = mutableReplayBytes.asStateFlow()

    // 点击立即反映在复选框上。取消旧的界面刷新任务，实际队列的断点由解析会话维护。
    fun configure(options: CaptureParserOptions) {
        val changed = options.frameTypes != parserOptions.frameTypes
        parserOptions = options
        if (changed) mutableReplayBytes.value = 0L
        rangeUpdate?.cancel()
        rangeUpdate = viewModelScope.launch(Dispatchers.IO) {
            try {
                optionLock.withLock {
                    PcapToolSession.awaitStartup()
                    ensureActive()
                    source.packets.configure(options, source.queries)
                    appliedOptions = options
                }
                notifyChange()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                parserOptions = appliedOptions
                mutableErrors.value += failure.message ?: "无法更新解析设置"
            } catch (failure: LinkageError) {
                ensureActive()
                parserOptions = appliedOptions
                mutableErrors.value += "无法加载原生PCAP解析器"
            }
        }
    }

    fun refresh() {
        opened = true
        notifyChange()
    }

    fun clear(handshakesOnly: Boolean) = editInput {
        source.packets.clear(handshakesOnly)
        mutableReplayBytes.value = 0L
    }

    private fun editInput(operation: suspend () -> Unit) {
        if (!lifetime.isActive || !mutableBusy.compareAndSet(false, true)) return
        mutableErrors.value = emptyList()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                background { operation() }
            } finally {
                unreadBytes = 0L
                mutableBusy.value = false
                notifyChange()
            }
        }
    }

    suspend fun exportFrames(
        session: Long, bssid: String, mac: String, subtypes: List<String>, destination: Uri,
    ) = withContext(Dispatchers.IO) {
        require(bssid.isNotBlank() && mac.isNotBlank() && subtypes.isNotEmpty()) { "请选择要导出的帧类型" }
        check(session == source.queries.health().getLong("sessionGeneration")) { "解析会话已更新，请重新选择设备" }
        val filter = JSONObject().put("bssid", bssid).put("mac", mac).put("subtypes", JSONArray(subtypes))
        requireNotNull(resolver.openFileDescriptor(destination, "wt")) { "无法打开保存位置" }.use { descriptor ->
            source.parser.writePcap(descriptor.fd, filter.toString())
        }
    }

    fun importFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        editInput {
            val documents = uris.map { resolver.describe(it) }
            var remaining = documents.sumOf { it.size ?: 0L }
            unreadBytes = remaining
            notifyChange()
            syncPasswords()
            for ((i, uri) in uris.withIndex()) {
                currentCoroutineContext().ensureActive()
                val document = documents[i]
                remaining -= document.size ?: 0L
                var pcap: PcapInput? = null
                try {
                    val parser = source.packets
                    val id = ++nextSource
                    requireNotNull(resolver.openInputStream(uri)) { "无法打开文档" }.use { stream ->
                        val input = PcapInput(stream)
                        pcap = input
                        val job = currentCoroutineContext().job
                        while (input.submitNext(parser, id)) {
                            job.ensureActive()
                            unreadBytes = remaining + ((document.size ?: 0L) - input.bytes).coerceAtLeast(0L)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val count = pcap?.packets ?: 0L
                    val partial = if (count > 0) "，已提交前" + count + "个完整包" else ""
                    report(document.name + "，" + (error.message ?: "无法读取PCAP") + partial)
                }
                unreadBytes = remaining
            }
        }
    }

    private suspend fun syncPasswords() = passwordLock.withLock {
        val target = PcapToolSession.passwords.value
        if (appliedPasswords == target) return@withLock
        val current = appliedPasswords.toMutableMap()
        val changes = (current.keys + target.keys).filter { current[it] != target[it] }
        try {
            for (ssid in changes) {
                currentCoroutineContext().ensureActive()
                val password = target[ssid]
                // 空密码仅撤销该网络的输入。已解析记录保留，原生历史队列只读取未解码的包。
                source.parser.updateCredential(ssid.toByteArray(), password.orEmpty(), password?.length == 64)
                if (password == null) current.remove(ssid) else current[ssid] = password
            }
        } finally {
            appliedPasswords = current
            notifyChange()
        }
    }

    private suspend fun reload(state: JSONObject) {
        val dropped = state.optLong("droppedPackets")
        val evicted = state.optLong("evictedPackets")
        val skipped = state.optLong("analysisCapacitySkips")
        if (dropped + evicted + skipped > 0) {
            report("存储空间不足，累计丢弃" + dropped + "个包，淘汰" + evicted + "个包，跳过" + skipped + "次解析")
        }
        val session = state.getLong("sessionGeneration")
        val points = pages { after ->
            val page = source.queries.accessPoints(session, after)
            if (page.reset) { notifyChange(); return@pages emptyList<MonitorAccessPointSummary>() to null }
            page.values to page.nextAfter
        }
        mutableOverview.value = PcapOverview(session, state.getLong("revision"), points,
            state.optInt("disconnectionCount"), state.optLong("retainedCaptureBytes"),
            state.optLong("nonHandshakeBytes"), state.optLong("retainedPackets"),
            state.optLong("visibleRecordCount").coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), source.packets.pendingBytes)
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
        fetch: (String?) -> Pair<List<T>, String?>,
    ): List<T> = withContext(Dispatchers.IO) {
        val values = ArrayList<T>()
        var after: String? = null
        do {
            ensureActive()
            val (page, next) = fetch(after)
            values.addAll(page)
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
