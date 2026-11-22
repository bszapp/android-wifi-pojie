package io.github.bszapp.wifitoolbox.service

import android.os.RemoteCallbackList
import io.github.bszapp.wifitoolbox.contract.task.TaskLogBatch
import io.github.bszapp.wifitoolbox.contract.task.TaskLogEntry

/**
 * 沿用原任务日志的行号和分页协议。作用域仍然是模块ID（兼容既有查询协议），
 * 但每条日志携带真实任务ID，分页行号在模块内连续，避免不同任务的行号互相冲突。
 */
internal class WorldActivityLog : AutoCloseable {
    private data class Row(val module: Long, val entry: TaskLogEntry)

    private val entries = ArrayDeque<Row>()
    private val nextLocal = mutableMapOf<Long, Long>()
    private var nextGlobal = 1L
    private var generation = 0L
    private val callbacks = RemoteCallbackList<ITaskManagerCallback>()

    @Synchronized fun append(module: Long, task: Long, text: String) {
        val local = (nextLocal[module] ?: 0L) + 1L
        nextLocal[module] = local
        entries.addLast(Row(module, TaskLogEntry(task, local, nextGlobal++, System.currentTimeMillis(), text, module)))
        if (entries.size > 12000) entries.removeFirst()
        generation++
        publish(listOf(module))
    }

    @Synchronized fun range(module: Long): TaskLogBatch = batch(module, 1L, 0L)

    @Synchronized fun batch(module: Long, from: Long, to: Long): TaskLogBatch {
        val rows = if (module == 0L) entries else entries.filter { it.module == module }
        fun line(row: Row) = if (module == 0L) row.entry.globalLineId else row.entry.taskLineId
        val next = if (module == 0L) nextGlobal else (nextLocal[module] ?: 0L) + 1L
        return TaskLogBatch(module, generation, rows.firstOrNull()?.let(::line) ?: next,
            rows.lastOrNull()?.let(::line) ?: next - 1, rows.size,
            if (from > to) emptyList() else rows.asSequence().filter { line(it) in from..to }
                .take(500).map { it.entry }.toList())
    }

    @Synchronized fun clear() {
        entries.clear()
        generation++
        publish(nextLocal.keys)
    }

    private fun publish(modules: Collection<Long>) {
        val range = range(0)
        val count = callbacks.beginBroadcast()
        try {
            for (index in 0 until count) runCatching {
                val callback = callbacks.getBroadcastItem(index)
                for (module in modules) {
                    val local = range(module)
                    callback.onTaskLogRangeChanged(module, generation, local.oldestAvailableId, local.latestId, local.lineCount)
                }
                callback.onGlobalTaskLogRangeChanged(
                    generation, range.oldestAvailableId, range.latestId, range.lineCount,
                )
            }
        } finally { callbacks.finishBroadcast() }
    }

    fun register(cb: ITaskManagerCallback) { callbacks.register(cb) }
    fun unregister(cb: ITaskManagerCallback) { callbacks.unregister(cb) }
    override fun close() = callbacks.kill()
}
