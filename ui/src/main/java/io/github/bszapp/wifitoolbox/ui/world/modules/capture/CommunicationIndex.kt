package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.content.Context
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationPage
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationQuery
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationSearchPage
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorCommunicationWindow
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureReadRecords
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureReadUpdates
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureSearchRecords
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.MonitorCommunicationIndex
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.WorldRecordUpdates
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 抓包模块页面私有的通信元数据索引。 */
internal class CaptureCommunicationIndex(
    context: Context,
    private val controller: IWorldController,
    private val world: String,
    private val module: Long,
) {
    private val index = MonitorCommunicationIndex(
        context,
        File.createTempFile("capture-index-", ".db", context.cacheDir),
    )
    private val lock = Mutex()
    private var generation = 0L
    private var session = -1L
    private var cursor = -1L
    private var closed = false
    private val viewed = mutableSetOf<String>()

    suspend fun window(
        query: MonitorCommunicationQuery,
        first: Int,
        last: Int,
    ): MonitorCommunicationWindow = lock.withLock {
        check(!closed) { "监听模块已移除" }
        val update = PagedDataTransport.decode(
            controller.transact(world, module, CaptureReadUpdates(cursor)),
            WorldRecordUpdates::class.java,
        )
        if (session != update.range.sessionGeneration || update.reset) {
            generation++
            if (session != update.range.sessionGeneration) viewed.clear()
            session = update.range.sessionGeneration
        }
        index.announce(generation, update.range, update.ids)
        cursor = update.cursor
        index.requestKeyword(query.keyword)
        for (batch in 0 until 8) {
            val request = index.request() ?: break
            val page = PagedDataTransport.decode(
                controller.transact(
                    world,
                    module,
                    CaptureReadRecords(session, request.ranges(), request.keyword),
                ),
                MonitorCommunicationPage::class.java,
            )
            if (page.range.sessionGeneration != session || page.processedIds.isEmpty()) break
            index.apply(request, page)
        }
        for (batch in 0 until 4) {
            val request = index.searchRequest() ?: break
            val page = PagedDataTransport.decode(
                controller.transact(
                    world,
                    module,
                    CaptureSearchRecords(session, request.keyword, request.after, request.through),
                ),
                MonitorCommunicationSearchPage::class.java,
            )
            if (!index.applySearch(request, page)) break
        }
        val result = index.window(generation, query, first, last)
        result.copy(viewed = result.rows.values.mapNotNull { it.id.takeIf(viewed::contains) }.toSet())
    }

    fun markViewed(owner: Long, record: String) = synchronized(viewed) {
        if (!closed && owner == session) viewed.add(record) else false
    }

    suspend fun close() = lock.withLock {
        if (closed) return@withLock
        closed = true
        index.dispose()
    }
}
