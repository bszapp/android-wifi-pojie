package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.*

/** 一个模块实例持有自己的任务计数器，并且同时最多运行一个任务。 */
internal class WorldModuleTasks(private val log: (Long, String) -> Unit) {
    private val records = linkedMapOf<Long, WorldTaskState>()
    private var runningTaskId: Long? = null
    private var sequence = 0L

    @Synchronized fun begin(slot: WorldTaskSlot, action: WorldAction, title: String, target: String = "",
        wps: WorldWpsState? = null, firstLog: String? = null) {
        check(runningTaskId == null) { "当前模块已有运行中的任务" }
        val stage = "开始$title"
        val initial = firstLog ?: stage
        val id = ++sequence
        records[id] = WorldTaskState(id, slot, action, title, target, WorldTaskPhase.RUNNING,
            stage, listOf(WorldTaskEvent(System.currentTimeMillis(), initial)), wps)
        runningTaskId = id
        log(id, initial)
    }

    @Synchronized fun update(slot: WorldTaskSlot, stage: String, phase: WorldTaskPhase = WorldTaskPhase.RUNNING) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot || task.phase != WorldTaskPhase.RUNNING || (task.stage == stage && task.phase == phase)) return
        val event = WorldTaskEvent(System.currentTimeMillis(), stage.take(512))
        records[id] = task.copy(phase = phase, stage = event.text, events = task.events.takeLast(1023) + event)
        if (phase != WorldTaskPhase.RUNNING) runningTaskId = null
        log(task.id, stage)
    }

    @Synchronized fun setStage(slot: WorldTaskSlot, stage: String) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot || task.phase != WorldTaskPhase.RUNNING || task.stage == stage) return
        records[id] = task.copy(stage = stage.take(512))
    }

    @Synchronized fun updateWps(slot: WorldTaskSlot, wps: WorldWpsState, stage: String? = null) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot) return
        val event = stage?.let { WorldTaskEvent(System.currentTimeMillis(), it.take(512)) }
        records[id] = task.copy(wps = wps, stage = event?.text ?: task.stage,
            events = if (event == null) task.events else task.events.takeLast(1023) + event)
        event?.let { log(task.id, it.text) }
    }

    @Synchronized fun append(slot: WorldTaskSlot, text: String, time: Long = System.currentTimeMillis()) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot) return
        val event = WorldTaskEvent(time, text.take(4096))
        records[id] = task.copy(events = task.events.takeLast(1023) + event)
        log(task.id, event.text)
    }

    @Synchronized fun finish(slot: WorldTaskSlot, phase: WorldTaskPhase, stage: String? = null) {
        val id = runningTaskId ?: return
        val task = records[id] ?: return
        if (task.slot != slot || task.phase != WorldTaskPhase.RUNNING) return
        records[id] = task.copy(phase = phase, stage = stage ?: task.stage)
        runningTaskId = null
    }

    /** 功能页列表只取得运行中任务；Sheet通过任务ID继续读取已结束记录。 */
    @Synchronized fun snapshot() = WorldTaskList(listOfNotNull(runningTaskId?.let(records::get)))
    @Synchronized fun task(id: Long) = records[id]
    @Synchronized fun active(slot: WorldTaskSlot) = runningTaskId?.let(records::get)?.slot == slot
    @Synchronized fun active() = runningTaskId != null
    @Synchronized fun currentId() = runningTaskId ?: 0L
}
