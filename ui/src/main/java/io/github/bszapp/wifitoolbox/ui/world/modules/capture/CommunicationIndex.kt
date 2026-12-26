package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.content.Context
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationPage
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationQuery
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationSearchPage
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationWindow
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureReadDetail
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationDetailPage
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureReadRecords
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureReadUpdates
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureSearchRecords
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationIndex
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.WorldRecordUpdates
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 页面取数只依赖分页查询。离线会话直接返回对象，不创建服务模块或传输管道。 */
internal interface CaptureRecordSource {
    val cacheFolder: String? get() = null
    fun owns(module: Long): Boolean
    suspend fun updates(module: Long, request: CaptureReadUpdates): WorldRecordUpdates
    suspend fun records(module: Long, request: CaptureReadRecords): MonitorCommunicationPage
    suspend fun search(module: Long, request: CaptureSearchRecords): MonitorCommunicationSearchPage
    suspend fun detail(module: Long, request: CaptureReadDetail): MonitorCommunicationDetailPage
}

internal class WorldCaptureRecords(private val controller: IWorldController) : CaptureRecordSource {
    override fun owns(module: Long) = controller.snapshot.value?.modules?.any { it.id == module } == true

    override suspend fun updates(module: Long, request: CaptureReadUpdates) =
        PagedDataTransport.decode(controller.transact(module, request), WorldRecordUpdates::class.java)

    override suspend fun records(module: Long, request: CaptureReadRecords) =
        PagedDataTransport.decode(controller.transact(module, request), MonitorCommunicationPage::class.java)

    override suspend fun search(module: Long, request: CaptureSearchRecords) =
        PagedDataTransport.decode(controller.transact(module, request), MonitorCommunicationSearchPage::class.java)

    override suspend fun detail(module: Long, request: CaptureReadDetail) =
        PagedDataTransport.decode(controller.transact(module, request), MonitorCommunicationDetailPage::class.java)
}

/** 抓包模块页面私有的通信元数据索引。 */
internal class CaptureCommunicationIndex(
    context: Context,
    private val source: CaptureRecordSource,
    private val module: Long,
) {
    private val index = MonitorCommunicationIndex(
        context,
        source.cacheFolder?.let { File(context.cacheDir, "$it/index.db") }
            ?: File.createTempFile("capture-index-", ".db", context.cacheDir),
        // 已有通信组收到新包时编号不变，使用最近的抓包时间排序。
        orderByPacketTime = true,
    )
    private val lock = Mutex()
    private var generation = 0L
    private var session = -1L
    private var cursor = -1L
    private var closed = false

    suspend fun window(
        query: MonitorCommunicationQuery,
        first: Int,
        last: Int,
    ): MonitorCommunicationWindow = lock.withLock {
        check(!closed) { "监听模块已移除" }
        val update = source.updates(module, CaptureReadUpdates(cursor))
        if (session != update.range.sessionGeneration || update.reset) {
            generation++
            session = update.range.sessionGeneration
        }
        index.announce(generation, update.range, update.ids)
        cursor = update.cursor
        index.requestKeyword(query.keyword)
        for (batch in 0 until 8) {
            val request = index.request() ?: break
            val page = source.records(module, CaptureReadRecords(session, request.ranges(), request.keyword))
            if (page.range.sessionGeneration != session || page.processedIds.isEmpty()) break
            index.apply(request, page)
        }
        for (batch in 0 until 4) {
            val request = index.searchRequest() ?: break
            val page = source.search(module, CaptureSearchRecords(session, request.keyword, request.after, request.through))
            if (!index.applySearch(request, page)) break
        }
        val result = index.window(generation, query, first, last)
        result.copy(
            pendingSync = update.ids.size == 100 || index.request() != null || index.searchRequest() != null,
        )
    }

    suspend fun markViewed(owner: Long, record: String) = lock.withLock {
        !closed && owner == session && index.markViewed(owner, record)
    }

    suspend fun close() = lock.withLock {
        if (closed) return@withLock
        closed = true
        index.dispose()
    }
}
