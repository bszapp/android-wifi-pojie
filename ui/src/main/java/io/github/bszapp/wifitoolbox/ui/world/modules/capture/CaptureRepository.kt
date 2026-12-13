package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.content.Context
import android.net.Uri
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationChannel
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationDetailPage
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationPage
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationQuery
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationRecord
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationWindow
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureReadDetail
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureReadRecords
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationDetailCache
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** 抓包模块内部共享的数据仓库；世界控制层只负责转发通用模块事务。 */
internal class CaptureRepository(
    context: Context,
    private val controller: IWorldController,
) {
    private data class DetailOwner(
        val module: Long,
        val session: Long,
        val record: MonitorCommunicationRecord,
        var versions: Map<String, Long> = emptyMap(),
    )

    private val applicationContext = context.applicationContext
    private val indexes = ConcurrentHashMap<Long, CaptureCommunicationIndex>()
    private val owners = ConcurrentHashMap<String, DetailOwner>()
    private val details = MonitorCommunicationDetailCache(applicationContext, "world-capture-details")
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun window(
        module: Long,
        query: MonitorCommunicationQuery,
        first: Int,
        last: Int,
    ): MonitorCommunicationWindow = withContext(Dispatchers.IO) {
        pruneIndexes()
        indexes.computeIfAbsent(module) {
            CaptureCommunicationIndex(applicationContext, controller, module)
        }.window(query, first, last)
    }

    suspend fun prepare(
        module: Long,
        session: Long,
        record: MonitorCommunicationRecord,
        progress: (Long, Long) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        details.prepare(
            session,
            record.id,
            valid = { owns(module) },
            read = { id, cursor, channel ->
                runBlocking {
                    readDetail(module, session, record.bssid, record.deviceMac, id, cursor, channel)
                }
            },
            progress = progress,
        ).also { token ->
            owners[token] = DetailOwner(module, session, record)
            indexes[module]?.markViewed(session, record.id)
        }
    }

    suspend fun refresh(token: String): Boolean = withContext(Dispatchers.IO) {
        val owner = owners[token] ?: return@withContext false
        if (!owns(owner.module)) return@withContext false
        val ids = listOfNotNull(owner.record.id.toLongOrNull(), owner.record.tcpStreamId.toLongOrNull()).distinct()
        if (ids.isEmpty()) return@withContext false
        val ranges = LongArray(ids.size * 2) { ids[it / 2] }
        val page = PagedDataTransport.decode(
            controller.transact(
                owner.module,
                CaptureReadRecords(owner.session, ranges, ""),
            ),
            MonitorCommunicationPage::class.java,
        )
        if (page.range.sessionGeneration != owner.session || page.processedIds.isEmpty()) return@withContext false
        val versions = page.records.associate { it.id to it.revision }
        if (versions == owner.versions || versions.isEmpty()) return@withContext false
        details.refresh(setOf(owner.record.id), token) { bssid, mac, id, offset, channel ->
            runBlocking {
                readDetail(owner.module, owner.session, bssid, mac, id, offset, channel)
            }
        }
        owner.versions = versions
        true
    }

    suspend fun read(
        token: String,
        cursor: Long,
        channel: MonitorCommunicationChannel,
    ): MonitorCommunicationDetailPage = withContext(Dispatchers.IO) {
        details.read(token, cursor, channel)
    }

    suspend fun save(token: String, channel: MonitorCommunicationChannel, destination: Uri) =
        withContext(Dispatchers.IO) { details.save(token, channel, destination) }

    fun release(token: String) {
        owners.remove(token)
        cleanupScope.launch { details.release(token) }
    }

    private fun owns(module: Long): Boolean {
        val state = controller.snapshot.value ?: return false
        return state.modules.any { it.id == module }
    }

    private suspend fun readDetail(
        module: Long,
        session: Long,
        bssid: String,
        mac: String,
        record: String,
        cursor: Long,
        channel: MonitorCommunicationChannel,
    ): MonitorCommunicationDetailPage = PagedDataTransport.decode(
        controller.transact(
            module,
            CaptureReadDetail(session, bssid, mac, record, cursor, channel.name),
        ),
        MonitorCommunicationDetailPage::class.java,
    )

    private suspend fun pruneIndexes() {
        val state = controller.snapshot.value
        val valid = state?.modules?.mapTo(hashSetOf()) { it.id }.orEmpty()
        for ((key, index) in indexes) {
            if (key !in valid && indexes.remove(key, index)) index.close()
        }
    }
}

internal object CaptureRepositories {
    @Volatile
    private var repository: CaptureRepository? = null

    fun get(context: Context, controller: IWorldController): CaptureRepository {
        repository?.let { return it }
        return synchronized(this) {
            repository ?: CaptureRepository(context.applicationContext, controller).also { repository = it }
        }
    }
}
