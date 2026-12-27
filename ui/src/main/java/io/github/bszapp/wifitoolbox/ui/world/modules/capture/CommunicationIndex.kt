package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 文件直接使用JNI，录制页只通过服务管道传输当前窗口。 */
internal interface CaptureRecordSource {
    val cacheFolder: String? get() = null
    fun owns(module: Long): Boolean
    suspend fun window(module: Long, request: CaptureReadWindow): MonitorCommunicationWindowPage
    suspend fun options(module: Long, request: CaptureReadOptions): MonitorCommunicationOptionsPage
    suspend fun records(module: Long, request: CaptureReadRecords): MonitorCommunicationPage
    suspend fun detail(module: Long, request: CaptureReadDetail): MonitorCommunicationDetailPage
}

internal class WorldCaptureRecords(private val controller: IWorldController) : CaptureRecordSource {
    override fun owns(module: Long) = controller.snapshot.value?.modules?.any { it.id == module } == true

    override suspend fun window(module: Long, request: CaptureReadWindow) =
        PagedDataTransport.decode(controller.transact(module, request), MonitorCommunicationWindowPage::class.java)

    override suspend fun options(module: Long, request: CaptureReadOptions) =
        PagedDataTransport.decode(controller.transact(module, request), MonitorCommunicationOptionsPage::class.java)

    override suspend fun records(module: Long, request: CaptureReadRecords) =
        PagedDataTransport.decode(controller.transact(module, request), MonitorCommunicationPage::class.java)

    override suspend fun detail(module: Long, request: CaptureReadDetail) =
        PagedDataTransport.decode(controller.transact(module, request), MonitorCommunicationDetailPage::class.java)
}

/** 排序、筛选和总数来自同一原生会话。本地只保存用户点开过的编号。 */
internal class CaptureCommunicationIndex(
    context: Context,
    private val source: CaptureRecordSource,
    private val module: Long,
) {
    private val file = source.cacheFolder?.let { File(context.cacheDir, "$it/index.db") }
        ?: File.createTempFile("capture-index-", ".db", context.cacheDir)
    private val database = lazy {
        SQLiteDatabase.openOrCreateDatabase(file, null).apply {
            execSQL("CREATE TABLE IF NOT EXISTS viewed(id INTEGER PRIMARY KEY)")
        }
    }
    private val lock = Mutex()
    private var session = -1L
    private var oldest = 0L
    private var closed = false

    suspend fun window(query: MonitorCommunicationQuery, first: Int, last: Int): MonitorCommunicationWindow = lock.withLock {
        check(!closed) { "监听模块已移除" }
        val start = (first - 24).coerceAtLeast(0)
        val limit = (last - start + 33).coerceIn(48, 100)
        var request = CaptureReadWindow(query, start, limit)
        val rows = mutableMapOf<Int, MonitorCommunicationRecord>()
        var page: MonitorCommunicationWindowPage
        do {
            currentCoroutineContext().ensureActive()
            page = source.window(module, request)
            val range = page.range
            if (session != range.sessionGeneration) {
                if (database.isInitialized()) database.value.execSQL("DELETE FROM viewed")
                session = range.sessionGeneration
                oldest = 0
            }
            if (oldest < range.oldestAvailableId) {
                oldest = range.oldestAvailableId
                if (database.isInitialized()) database.value.execSQL("DELETE FROM viewed WHERE id<?", arrayOf(oldest))
            }
            for (row in page.records) rows[start + rows.size] = row
            request = request.copy(session = session, before = page.before)
        } while (page.before != null)
        val viewed = if (rows.isEmpty() || !database.isInitialized()) emptySet() else {
            val args = rows.values.map { it.id }.toTypedArray()
            val placeholders = args.joinToString(",") { "?" }
            database.value.rawQuery("SELECT id FROM viewed WHERE id IN ($placeholders)", args).use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
        }
        val available = if (query.includeOptions) options(page.range.latestId) else MonitorCommunicationAvailability()
        MonitorCommunicationWindow(session, page.count, rows, viewed, available)
    }

    private suspend fun options(through: Long): MonitorCommunicationAvailability {
        val pairs = mutableSetOf<String>()
        val protocols = mutableSetOf<String>()
        val contents = mutableSetOf<String>()
        val groups = mutableSetOf<Int>()
        var after = 0L
        do {
            currentCoroutineContext().ensureActive()
            val page = source.options(module, CaptureReadOptions(session, after, through))
            pairs.addAll(page.pairs)
            protocols.addAll(page.protocols)
            contents.addAll(page.contentKinds)
            groups.addAll(page.statusGroups)
            after = page.next
        } while (after != 0L && after < through)
        return MonitorCommunicationAvailability(pairs.mapTo(mutableSetOf()) { it.substringBefore('/') },
            pairs.mapTo(mutableSetOf()) { it.substringAfter('/') }, protocols, contents, groups, pairs)
    }

    suspend fun markViewed(owner: Long, record: String) = lock.withLock {
        if (!closed && owner == session) database.value.execSQL("INSERT OR IGNORE INTO viewed VALUES(?)", arrayOf(record.toLong()))
    }

    suspend fun close() = lock.withLock {
        if (closed) return@withLock
        closed = true
        if (database.isInitialized()) database.value.close()
        SQLiteDatabase.deleteDatabase(file)
    }
}
