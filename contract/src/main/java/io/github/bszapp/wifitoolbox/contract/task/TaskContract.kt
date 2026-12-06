package io.github.bszapp.wifitoolbox.contract.task

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * Service长时间任务只提供不透明请求、更新和进度载体。
 * 具体任务数据由各模块定义，中央契约不识别任何模块或任务类别。
 */

enum class TaskExecutionState {
    RUNNING,
    FINISHED,
}

abstract class TaskProgress : Parcelable

abstract class TaskRequestPayload : Parcelable

abstract class TaskUpdatePayload : Parcelable

@Parcelize
data class TaskUpdateRequest(
    val payload: TaskUpdatePayload,
) : Parcelable

@Parcelize
data class TaskStartRequest(
    val payload: TaskRequestPayload,
) : Parcelable {
    companion object
}

@Parcelize
data class TaskSnapshot(
    val taskId: Long,
    val request: TaskStartRequest,
    val state: TaskExecutionState,
    val progress: TaskProgress?,
) : Parcelable
