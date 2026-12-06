package io.github.bszapp.wifitoolbox.service

import android.os.RemoteCallbackList
import io.github.bszapp.wifitoolbox.contract.task.TaskLogBatch
import io.github.bszapp.wifitoolbox.contract.task.TaskLogEntry
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskEvent

/** 模块写入并回读自身任务日志时使用的作用域。 */
internal interface ModuleTaskLogs {
    fun append(task: Long, text: String, time: Long = System.currentTimeMillis())
    fun range(task: Long): TaskLogBatch
    fun batch(task: Long, from: Long, to: Long): TaskLogBatch
    fun events(task: Long): List<WorldTaskEvent>
}

/** 集中保存任务日志；任务内行号按模块ID和任务ID组合分别递增。 */
internal class WorldActivityLog : AutoCloseable {
    private data class Row(val module: Long, val entry: TaskLogEntry)
    private data class TaskKey(val module: Long, val task: Long)

    private val entries = ArrayDeque<Row>()
    private val nextLocal = mutableMapOf<TaskKey, Long>()
    private var nextGlobal = 1L
    private var generation = 0L
    private val callbacks = RemoteCallbackList<ITaskLogCallback>()

    fun scope(module: Long): ModuleTaskLogs = object : ModuleTaskLogs {
        override fun append(task: Long, text: String, time: Long) =
            this@WorldActivityLog.append(module, task, text, time)

        override fun range(task: Long): TaskLogBatch = taskBatch(module, task, 1L, 0L)

        override fun batch(task: Long, from: Long, to: Long): TaskLogBatch =
            taskBatch(module, task, from, to)

        override fun events(task: Long): List<WorldTaskEvent> =
            taskEvents(module, task)
    }

    @Synchronized fun append(
        module: Long,
        task: Long,
        text: String,
        time: Long = System.currentTimeMillis(),
    ) {
        val key = TaskKey(module, task)
        val local = (nextLocal[key] ?: 0L) + 1L
        nextLocal[key] = local
        entries.addLast(Row(module, TaskLogEntry(task, local, nextGlobal++, time, text, module)))
        if (entries.size > 12000) entries.removeFirst()
        generation++
        publish()
    }

    @Synchronized fun globalRange(): TaskLogBatch = globalBatch(1L, 0L)

    @Synchronized fun globalBatch(from: Long, to: Long): TaskLogBatch {
        val rows = entries
        fun line(row: Row) = row.entry.globalLineId
        val next = nextGlobal
        return TaskLogBatch(0L, generation, rows.firstOrNull()?.let(::line) ?: next,
            rows.lastOrNull()?.let(::line) ?: next - 1, rows.size,
            if (from > to) emptyList() else rows.asSequence().filter { line(it) in from..to }
                .take(500).map { it.entry }.toList())
    }

    @Synchronized private fun taskBatch(module: Long, task: Long, from: Long, to: Long): TaskLogBatch {
        val key = TaskKey(module, task)
        val rows = entries.filter { it.module == module && it.entry.taskId == task }
        val next = (nextLocal[key] ?: 0L) + 1L
        return TaskLogBatch(
            scopeTaskId = task,
            generation = generation,
            oldestAvailableId = rows.firstOrNull()?.entry?.taskLineId ?: next,
            latestId = rows.lastOrNull()?.entry?.taskLineId ?: next - 1L,
            lineCount = rows.size,
            entries = if (from > to) emptyList() else rows.asSequence()
                .filter { it.entry.taskLineId in from..to }
                .take(500)
                .map { it.entry }
                .toList(),
        )
    }

    @Synchronized private fun taskEvents(module: Long, task: Long): List<WorldTaskEvent> =
        entries.filter { it.module == module && it.entry.taskId == task }
            .takeLast(1024)
            .map { WorldTaskEvent(it.entry.timestampMillis, it.entry.text) }

    @Synchronized fun clear() {
        entries.clear()
        generation++
        publish()
    }

    private fun publish() {
        val range = globalRange()
        val count = callbacks.beginBroadcast()
        try {
            for (index in 0 until count) runCatching {
                val callback = callbacks.getBroadcastItem(index)
                callback.onTaskLogRangeChanged(
                    generation, range.oldestAvailableId, range.latestId, range.lineCount,
                )
            }
        } finally { callbacks.finishBroadcast() }
    }

    fun register(cb: ITaskLogCallback) { callbacks.register(cb) }
    fun unregister(cb: ITaskLogCallback) { callbacks.unregister(cb) }
    override fun close() = callbacks.kill()
}
