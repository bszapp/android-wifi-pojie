package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.*

/** 历史随本次世界存活。每条记录只保留复原这次编辑所需的布局差异。 */
internal class WorldEditHistory {
    private data class Entry(val inverse: WorldPatch, val restoredKeys: List<Long>)

    private val past = ArrayDeque<Entry>()
    private val future = ArrayDeque<Entry>()
    val canUndo get() = past.isNotEmpty()
    val canRedo get() = future.isNotEmpty()

    // 记录始终用第一次创建的编号。重新放置时运行实例获得新编号，旧任务和流不随之恢复。
    private val keyById = mutableMapOf<Long, Long>()
    private val idByKey = mutableMapOf<Long, Long>()
    private fun key(id: Long) = keyById[id] ?: id
    private fun live(key: Long) = idByKey[key] ?: key

    private fun WorldPatch.remap(resolve: (Long) -> Long) = copy(
        removeModules = removeModules.map(resolve),
        moveModules = moveModules.map { it.copy(moduleId = resolve(it.moduleId)) },
        configureModules = configureModules.map { it.copy(moduleId = resolve(it.moduleId)) },
        coreSources = coreSources.map { change ->
            val ref = change.module
            if (ref is WorldModuleReference.Existing)
                change.copy(module = WorldModuleReference.Existing(resolve(ref.moduleId))) else change
        },
    )

    fun resolve(request: WorldPatch): WorldPatch = when (request.mode) {
        WorldEditMode.UNDO -> checkNotNull(past.lastOrNull()) { "没有可撤销的操作" }.inverse.remap(::live)
        WorldEditMode.REDO -> checkNotNull(future.lastOrNull()) { "没有可重做的操作" }.inverse.remap(::live)
        else -> request
    }

    fun commit(mode: WorldEditMode, before: WorldTopology, after: WorldTopology, addedIds: List<Long>) {
        if (mode == WorldEditMode.RESTORE) return
        val replay = when (mode) {
            WorldEditMode.UNDO -> past.removeLast()
            WorldEditMode.REDO -> future.removeLast()
            else -> null
        }
        if (replay != null) {
            addedIds.forEachIndexed { index, id ->
                val key = replay.restoredKeys[index]
                idByKey[key] = id
                keyById[id] = key
            }
        }
        val removed = before.modules.filterKeys { it !in after.modules }.values
        val moves = mutableListOf<WorldModuleMove>()
        val configs = mutableListOf<WorldModuleConfiguration>()
        for ((id, old) in before.modules) {
            val next = after.modules[id] ?: continue
            if (old.x != next.x || old.y != next.y || old.turns != next.turns) {
                moves += WorldModuleMove(id, old.x, old.y, old.turns)
            }
            val config = old.configuration
            if (config != null && config != next.configuration) configs += WorldModuleConfiguration(id, config)
        }
        val indices = removed.mapIndexed { index, module -> module.id to index }.toMap()
        val slots = (before.coreSources.keys + after.coreSources.keys).filter { before.coreSources[it] != after.coreSources[it] }
        val changedBelts = (before.belts.keys + after.belts.keys).filter { before.belts[it] != after.belts[it] }
        val changedPipes = (before.pipes.keys + after.pipes.keys).filter { before.pipes[it] != after.pipes[it] }
        val inverse = WorldPatch(
            addPipes = changedPipes.mapNotNull(before.pipes::get),
            removePipes = changedPipes.filter { it in after.pipes },
            addModules = removed.map {
                WorldModuleAddition(it.kind, it.x, it.y, it.turns, it.name, it.configuration, it.coreOwned)
            },
            removeModules = addedIds,
            moveModules = moves,
            configureModules = configs,
            addBelts = changedBelts.mapNotNull(before.belts::get),
            removeBelts = changedBelts.filter { it in after.belts },
            corePlacement = before.corePlacement.takeIf { it != after.corePlacement },
            coreSources = slots.map { slot ->
                WorldCoreSourceChange(slot, before.coreSources[slot]?.let { id ->
                    indices[id]?.let(WorldModuleReference::Added) ?: WorldModuleReference.Existing(id)
                })
            },
            paused = before.paused.takeIf { it != after.paused },
        )
        if (inverse == WorldPatch()) return
        val entry = Entry(inverse.remap(::key), removed.map { key(it.id) })
        for (module in removed) keyById.remove(module.id)?.let(idByKey::remove)
        if (mode == WorldEditMode.EDIT) future.clear()
        if (mode == WorldEditMode.UNDO) future.addLast(entry) else past.addLast(entry)
    }
}
