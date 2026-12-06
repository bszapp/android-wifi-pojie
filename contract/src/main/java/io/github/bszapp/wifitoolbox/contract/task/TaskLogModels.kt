package io.github.bszapp.wifitoolbox.contract.task

data class TaskLogEntry(
    val taskId: Long,
    val taskLineId: Long,
    val globalLineId: Long,
    val timestampMillis: Long,
    val text: String,
    /** 0 表示旧的服务级任务；非 0 表示任务所属的世界模块 ID。 */
    val moduleId: Long = 0L,
)

data class TaskLogBatch(
    val scopeTaskId: Long,
    val generation: Long,
    val oldestAvailableId: Long,
    val latestId: Long,
    val lineCount: Int,
    val entries: List<TaskLogEntry>,
)

data class TaskLogState(
    val scopeTaskId: Long,
    val generation: Long = 0L,
    val oldestAvailableId: Long = 0L,
    val latestId: Long = -1L,
    val lineCount: Int = 0,
    val entries: List<TaskLogEntry> = emptyList(),
)

data class TaskLogControllerState(
    val globalLogs: TaskLogState = TaskLogState(scopeTaskId = 0L),
)

