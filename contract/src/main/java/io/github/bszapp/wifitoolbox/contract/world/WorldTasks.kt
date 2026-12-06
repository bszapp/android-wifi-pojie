package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.RawValue

enum class WorldTaskPhase(val label: String) {
    RUNNING("运行中"), SUCCEEDED("已完成"), FAILED("失败"), STOPPED("已停止")
}

@Parcelize
data class WorldTaskEvent(val time: Long, val text: String) : Parcelable

@Parcelize
data class WorldTaskState(
    val id: Long, val slot: String, val action: WorldAction, val title: String, val target: String,
    val phase: WorldTaskPhase, val stage: String, val events: List<WorldTaskEvent>,
    val detail: @RawValue Parcelable? = null,
) : Parcelable

@Parcelize
data class WorldTaskList(val tasks: List<WorldTaskState>) : Parcelable
