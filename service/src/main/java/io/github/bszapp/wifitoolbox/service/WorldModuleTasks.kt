package io.github.bszapp.wifitoolbox.service

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.*

/** 一个模块实例持有自己的任务计数器，并且同时最多运行一个任务。 */
internal class WorldModuleTasks(private val logs: ModuleTaskLogs) {
    private val records = linkedMapOf<Long, WorldTaskState>()
    private var runningTaskId: Long? = null
    private var sequence = 0L

    @Synchronized fun begin(slot: String, action: WorldAction, title: String, target: String = "",
        detail: Parcelable? = null, firstLog: String? = null) {
        check(runningTaskId == null) { "当前模块已有运行中的任务" }
        val stage = "开始$title"
        val initial = firstLog ?: stage
        val id = ++sequence
        records[id] = WorldTaskState(id, slot, action, title, target, WorldTaskPhase.RUNNING,
            stage, emptyList(), detail)
        runningTaskId = id
        logs.append(id, initial)
    }

    @Synchronized fun update(slot: String, stage: String, phase: WorldTaskPhase = WorldTaskPhase.RUNNING) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot || task.phase != WorldTaskPhase.RUNNING || (task.stage == stage && task.phase == phase)) return
        val text = stage.take(512)
        records[id] = task.copy(phase = phase, stage = text)
        if (phase != WorldTaskPhase.RUNNING) runningTaskId = null
        logs.append(task.id, text)
    }

    @Synchronized fun setStage(slot: String, stage: String) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot || task.phase != WorldTaskPhase.RUNNING || task.stage == stage) return
        records[id] = task.copy(stage = stage.take(512))
    }

    @Synchronized fun updateDetail(slot: String, detail: Parcelable, stage: String? = null) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot) return
        val text = stage?.take(512)
        records[id] = task.copy(detail = detail, stage = text ?: task.stage)
        text?.let { logs.append(task.id, it) }
    }

    @Synchronized fun append(slot: String, text: String, time: Long = System.currentTimeMillis()) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot) return
        logs.append(task.id, text.take(4096), time)
    }

    @Synchronized fun finish(slot: String, phase: WorldTaskPhase, stage: String? = null) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot || task.phase != WorldTaskPhase.RUNNING) return
        records[id] = task.copy(phase = phase, stage = stage ?: task.stage)
        runningTaskId = null
    }

    /** 功能页列表只取得运行中任务；Sheet通过任务ID继续读取已结束记录。 */
    @Synchronized fun snapshot() = WorldTaskList(listOfNotNull(
        runningTaskId?.let(records::get)?.withLogs(),
    ))
    @Synchronized fun task(id: Long) = records[id]?.withLogs()
    @Synchronized fun active(slot: String) = runningTaskId?.let(records::get)?.slot == slot
    @Synchronized fun active() = runningTaskId != null
    @Synchronized fun currentId() = runningTaskId ?: 0L

    private fun WorldTaskState.withLogs() = copy(events = logs.events(id))
}
