package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.content.Context
import android.net.Uri
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationChannel
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationDetailPage
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationQuery
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationRecord
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationWindow
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureReadDetail
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureReadRecords
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationDetailCache
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class CaptureSessionReset : IllegalStateException("抓包数据已重置")

/** 一次读取只拼接同一版本的字节，滚动淘汰留下缺口时使用连续的本地快照。 */
internal class CaptureDetailPages(
    val head: MonitorCommunicationDetailPage,
    val read: suspend (Long) -> MonitorCommunicationDetailPage?,
)

/** 抓包模块内部共享的数据仓库；世界控制层只负责转发通用模块事务。 */
internal class CaptureRepository(
    context: Context,
    private val source: CaptureRecordSource,
) {
    private class DetailOwner(
        val module: Long,
        val session: Long,
        @Volatile var record: MonitorCommunicationRecord,
    ) {
        val lock = Mutex()
        val versions = mutableMapOf(record.id to record.revision)
        val channels = mutableMapOf<MonitorCommunicationChannel, CachedChannel>()
    }

    private data class CachedChannel(val token: String, val source: String, val revision: Long)

    private val applicationContext = context.applicationContext
    private val indexes = ConcurrentHashMap<Long, CaptureCommunicationIndex>()
    private val owners = ConcurrentHashMap<String, DetailOwner>()
    private val details = MonitorCommunicationDetailCache(applicationContext,
        source.cacheFolder?.let { "$it/details" } ?: "world-capture-details")
    private val cleanupJob = SupervisorJob()
    private val cleanupScope = CoroutineScope(cleanupJob + Dispatchers.IO)
    private var closed = false

    suspend fun window(
        module: Long,
        query: MonitorCommunicationQuery,
        first: Int,
        last: Int,
    ): MonitorCommunicationWindow = withContext(Dispatchers.IO) {
        pruneIndexes()
        val index = synchronized(this@CaptureRepository) {
            if (closed) throw CaptureSessionReset()
            indexes.computeIfAbsent(module) { CaptureCommunicationIndex(applicationContext, source, module) }
        }
        index.window(query, first, last)
    }

    // 导航只登记列表里已有的元数据，不等待索引同步、磁盘写入或服务调用。
    @Synchronized
    fun prepare(module: Long, session: Long, record: MonitorCommunicationRecord): String {
        val token = UUID.randomUUID().toString()
        if (!closed) owners[token] = DetailOwner(module, session, record)
        return token
    }

    fun record(module: Long, token: String): MonitorCommunicationRecord? =
        owners[token]?.takeIf { it.module == module }?.record

    suspend fun markViewed(module: Long, session: Long, id: String) = withContext(Dispatchers.IO) {
        indexes[module]?.markViewed(session, id)
    }

    suspend fun refresh(token: String): Boolean = withContext(Dispatchers.IO) {
        val owner = owners[token] ?: return@withContext false
        if (!source.owns(owner.module)) {
            release(token)
            throw CaptureSessionReset()
        }
        val record = owner.record
        val ids = listOfNotNull(record.id.toLongOrNull(), record.tcpStreamId.toLongOrNull()).distinct()
        if (ids.isEmpty()) return@withContext false
        val ranges = LongArray(ids.size * 2) { ids[it / 2] }
        val page = source.records(owner.module, CaptureReadRecords(owner.session, ranges, ""))
        // 仅当服务明确处理过本条编号时，空结果才代表它已经被滚动淘汰。
        val current = page.records.firstOrNull { it.id == record.id }
        if (page.range.sessionGeneration != owner.session || (current == null && record.id.toLong() in page.processedIds)) {
            release(token)
            throw CaptureSessionReset()
        }
        if (current == null) return@withContext false
        owner.lock.withLock {
            if (owners[token] !== owner || current.revision < owner.record.revision) return@withLock false
            var changed = current.revision != owner.record.revision || current.tcpStreamId != owner.record.tcpStreamId
            owner.record = current
            owner.versions[current.id] = current.revision
            val linked = current.tcpStreamId
            val linkedId = linked.toLongOrNull()
            if (linkedId != null && linked != current.id && linkedId in page.processedIds) {
                val previous = owner.versions[linked]
                val next = page.records.firstOrNull { it.id == linked }?.revision
                if (next == null) owner.versions.remove(linked)
                else if (previous == null || next > previous) owner.versions[linked] = next
                if (previous != owner.versions[linked]) changed = true
            }
            changed
        }
    }

    suspend fun read(
        token: String,
        channel: MonitorCommunicationChannel,
        preview: suspend (MonitorCommunicationDetailPage) -> Unit,
    ): CaptureDetailPages = withContext(Dispatchers.IO) {
        val owner = owners[token] ?: throw CaptureSessionReset()
        val record = owner.record
        val linked = channel == MonitorCommunicationChannel.RAW_UPLOAD || channel == MonitorCommunicationChannel.RAW_DOWNLOAD
        val id = record.tcpStreamId.takeIf { linked && it.isNotEmpty() } ?: record.id
        suspend fun fetch(offset: Long): MonitorCommunicationDetailPage {
            if (owners[token] !== owner || !source.owns(owner.module)) throw CaptureSessionReset()
            val page = readDetail(owner.module, owner.session, record.bssid, record.deviceMac, id, offset, channel)
            if (owners[token] !== owner || page.sessionGeneration != owner.session || page.recordId != id ||
                page.channel != channel || page.record == null) throw CaptureSessionReset()
            return page
        }
        val first = fetch(0)
        if (first.trimmed || first.cursor != 0L) return@withContext compacted(token, channel, preview)
        val head = first.copy(record = if (id == record.id) first.record else record, recordId = record.id,
            binary = details.binaryPreview(first))
        preview(head)
        val cache = linkedMapOf<Long, MonitorCommunicationDetailPage>()
        CaptureDetailPages(head) { cursor ->
            withContext(Dispatchers.IO) load@ {
                cache[cursor]?.let { return@load it }
                val page = fetch(cursor)
                // 旧窗口只显示同一修订。下一次模块通知会自动读取变更后的首块。
                if (page.trimmed || page.cursor != cursor || page.record?.revision != first.record?.revision ||
                    page.totalBytes != first.totalBytes) return@load null
                if (cache.size >= 7) cache.remove(cache.keys.first())
                cache[cursor] = page
                page
            }
        }
    }

    private suspend fun compacted(
        token: String,
        channel: MonitorCommunicationChannel,
        preview: suspend (MonitorCommunicationDetailPage) -> Unit,
    ): CaptureDetailPages = withChannel(token, channel, preview) { local, owner ->
        val record = owner.record
        val head = details.read(local, 0, channel).copy(record = record, recordId = record.id)
        CaptureDetailPages(head) { cursor ->
            withContext(Dispatchers.IO) {
                owner.lock.withLock {
                    if (owners[token] !== owner) throw CaptureSessionReset()
                    if (owner.channels[channel]?.token != local) return@withLock null
                    details.read(local, cursor, channel)
                }
            }
        }
    }

    suspend fun save(token: String, channel: MonitorCommunicationChannel, destination: Uri) =
        withChannel(token, channel, {}) { local, _ -> details.save(local, channel, destination) }

    private suspend fun <T> withChannel(
        token: String,
        channel: MonitorCommunicationChannel,
        preview: suspend (MonitorCommunicationDetailPage) -> Unit,
        use: suspend (String, DetailOwner) -> T,
    ): T = withContext(Dispatchers.IO) {
        val owner = owners[token] ?: throw CaptureSessionReset()
        owner.lock.withLock {
            fun valid() = owners[token] === owner && source.owns(owner.module)
            if (!valid()) throw CaptureSessionReset()
            val record = owner.record
            val cached = owner.channels[channel]
            val linked = channel == MonitorCommunicationChannel.RAW_UPLOAD || channel == MonitorCommunicationChannel.RAW_DOWNLOAD
            val source = record.tcpStreamId.takeIf { linked && it.isNotEmpty() } ?: record.id
            if (cached != null && cached.source == source && cached.revision == owner.versions[source]) {
                return@withLock use(cached.token, owner)
            }
            // 仅完整导出和有缺口的通道需要连续文件。替换成功后再释放上个版本。
            suspend fun fetch(cursor: Long) = readDetail(owner.module, owner.session, record.bssid, record.deviceMac,
                source, cursor, channel)
            val head = fetch(0)
            check(head.recordId == source && head.channel == channel) { "通信详情已变更" }
            val metadata = requireNotNull(head.record) { "通信记录不存在" }
            val local = details.prepareChannel(owner.session, head, ::valid, ::fetch) { page ->
                val primary = if (source == record.id) page.record else record
                preview(page.copy(record = primary, recordId = record.id))
            }
            if (source == record.id) owner.record = metadata
            owner.versions[source] = metadata.revision
            owner.channels[channel] = CachedChannel(local, source, metadata.revision)
            cached?.let { details.release(it.token) }
            use(local, owner)
        }
    }

    @Synchronized
    fun release(token: String) {
        val owner = owners.remove(token) ?: return
        cleanupScope.launch {
            owner.lock.withLock { owner.channels.values.forEach { details.release(it.token) } }
        }
    }

    suspend fun close() {
        val remaining = synchronized(this) {
            closed = true
            owners.keys.toList().forEach(::release)
            cleanupJob.complete()
            indexes.values.toList().also { indexes.clear() }
        }
        // 等待已发起的详情释放，避免与整个会话目录的清理并发。
        cleanupJob.join()
        remaining.forEach { it.close() }
    }

    suspend fun packetPage(token: String, cursor: Long, bytes: Boolean, stream: Boolean): MonitorCommunicationDetailPage =
        withContext(Dispatchers.IO) {
            val owner = owners[token] ?: throw CaptureSessionReset()
            if (!source.owns(owner.module)) throw CaptureSessionReset()
            val record = owner.record
            val channel = if (bytes) MonitorCommunicationChannel.PACKET_BYTES else MonitorCommunicationChannel.PACKETS
            val id = if (stream) record.tcpStreamId.ifBlank { record.id } else record.id
            val result = readDetail(owner.module, owner.session, record.bssid, record.deviceMac, id, cursor, channel)
            if (owners[token] !== owner || result.sessionGeneration != owner.session || result.recordId != id ||
                result.channel != channel) throw CaptureSessionReset()
            result
        }

    private suspend fun readDetail(
        module: Long,
        session: Long,
        bssid: String,
        mac: String,
        record: String,
        cursor: Long,
        channel: MonitorCommunicationChannel,
    ): MonitorCommunicationDetailPage = source.detail(
        module, CaptureReadDetail(session, bssid, mac, record, cursor, channel.name),
    )

    private suspend fun pruneIndexes() {
        for ((key, index) in indexes) {
            if (!source.owns(key) && indexes.remove(key, index)) index.close()
        }
    }
}

internal object CaptureRepositories {
    @Volatile
    private var repository: CaptureRepository? = null

    fun get(context: Context, controller: IWorldController): CaptureRepository {
        repository?.let { return it }
        return synchronized(this) {
            repository ?: CaptureRepository(context.applicationContext, WorldCaptureRecords(controller)).also { repository = it }
        }
    }
}
