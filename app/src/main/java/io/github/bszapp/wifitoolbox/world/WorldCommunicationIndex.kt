package io.github.bszapp.wifitoolbox.world

import android.content.Context
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.wifilist.*
import io.github.bszapp.wifitoolbox.contract.world.WorldRecordUpdates
import io.github.bszapp.wifitoolbox.service.IMainService
import io.github.bszapp.wifitoolbox.wifilist.MonitorCommunicationIndex
import java.io.File

internal class WorldCommunicationIndex(context: Context, private val world: String, private val module: Long) {
    private val index = MonitorCommunicationIndex(context, File.createTempFile("capture-index-", ".db", context.cacheDir))
    private var generation = 0L
    private var session = -1L
    private var cursor = -1L
    private var closed = false
    private val viewed = mutableSetOf<String>()

    @Synchronized fun window(remote: IMainService, query: MonitorCommunicationQuery, first: Int, last: Int): MonitorCommunicationWindow {
        check(!closed) { "监听模块已移除" }
        val update = PagedDataTransport.decode(remote.getWorldRecordUpdates(world, module, cursor), WorldRecordUpdates::class.java)
        if (session != update.range.sessionGeneration || update.reset) {
            generation++
            if (session != update.range.sessionGeneration) viewed.clear()
            session = update.range.sessionGeneration
        }
        index.announce(generation, update.range, update.ids)
        cursor = update.cursor
        index.requestKeyword(query.keyword)
        // 每次同步处理有限批次，返回原列表当前可显示的窗口，下一轮接着补齐。
        for (batch in 0 until 8) {
            val request = index.request() ?: break
            val page = PagedDataTransport.decode(remote.getWorldCaptureRecords(world, module, session,
                request.ranges(), request.keyword), MonitorCommunicationPage::class.java)
            if (page.range.sessionGeneration != session || page.processedIds.isEmpty()) break
            index.apply(request, page)
        }
        for (batch in 0 until 4) {
            val request = index.searchRequest() ?: break
            val page = PagedDataTransport.decode(remote.searchWorldRecords(world, module, session,
                request.keyword, request.after, request.through), MonitorCommunicationSearchPage::class.java)
            if (!index.applySearch(request, page)) break
        }
        val window = index.window(generation, query, first, last)
        return window.copy(viewed = window.rows.values.mapNotNull { it.id.takeIf(viewed::contains) }.toSet())
    }

    @Synchronized fun markViewed(owner: Long, record: String) {
        if (!closed && owner == session) viewed.add(record)
    }

    @Synchronized fun close() {
        closed = true
        index.dispose()
    }
}
