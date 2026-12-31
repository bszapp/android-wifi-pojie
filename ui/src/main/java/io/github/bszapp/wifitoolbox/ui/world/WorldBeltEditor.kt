package io.github.bszapp.wifitoolbox.ui.world

import android.os.Parcelable
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import io.github.bszapp.wifitoolbox.contract.settings.WorldLayout
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection.LINE
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import io.github.bszapp.wifitoolbox.contract.world.modules.physicalPortIndex
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import java.util.ArrayDeque
import kotlinx.parcelize.Parcelize
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val EDITOR_TAG = "WorldBeltEditor"

@Parcelize
internal data class BeltSession(
    val camera: BeltCamera = BeltCamera(),
    val preview: BeltDevice? = null,
    val wiring: Boolean = false,
    val stroke: BeltStroke? = null,
    val cursor: BeltCell? = null,
    val previewGroup: List<BeltDevice> = emptyList(),
    val previewBelts: Map<BeltCell, WorldBeltType>? = null,
    val previewAnchor: BeltCell? = null,
    val previewSourceBelts: List<BeltCell> = emptyList(),
    val continuous: Boolean = false,
    val copyWhileMoving: Boolean = false,
    val fixedSource: Boolean = true,
    val allowEmptyEndpoints: Boolean = false,
    val autoJunctions: Boolean = true,
    val openInspectorOnSecondClick: Boolean = false,
    val piping: Boolean = false,
    val previewPipes: Map<BeltCell, WorldBeltType> = emptyMap(),
    val sourcePipes: List<BeltCell> = emptyList(),
) : Parcelable

internal data class BeltHit(
    val device: BeltDevice? = null,
    val cell: BeltCell? = null,
    val pipe: Boolean = false,
)

internal enum class BeltCandidateAction { Select, Move }

private fun List<BeltCell>.gridPath(): List<BeltCell> {
    if (isEmpty()) return emptyList()
    return buildList {
        var current = this@gridPath.first()
        add(current)
        for (target in this@gridPath.drop(1)) {
            require(current.x == target.x || current.y == target.y) { "传送带只能水平或垂直延伸" }
            val stepX = target.x.compareTo(current.x)
            val stepY = target.y.compareTo(current.y)
            while (current != target) {
                current = BeltCell(current.x + stepX, current.y + stepY)
                add(current)
            }
        }
    }
}

private fun BeltCell.requireEdgeTo(other: BeltCell): WorldBeltEdge =
    requireNotNull(edgeTo(other)) { "传送带路径必须逐格相邻" }

internal data class BeltRoutePlan(
    val belts: Map<BeltCell, WorldBeltType>,
    val removeCells: Set<BeltCell> = emptySet(),
    val junctions: Map<BeltCell, ModuleKind?> = emptyMap(),
    val error: String? = null,
)

private sealed interface BeltPlacement {
    data object Clear : BeltPlacement
    data object Blocked : BeltPlacement
    data class Insert(
        val removeCells: Set<BeltCell>,
        val paths: List<BeltInsertionPath>,
    ) : BeltPlacement
}

private data class BeltInsertionPath(
    val cells: List<BeltCell>,
    val socket: BeltSocket,
) {
    fun types(): Map<BeltCell, WorldBeltType> {
        val path = cells.gridPath()
        return path.mapIndexed { index, cell ->
            val from = if (index > 0) cell.requireEdgeTo(path[index - 1]) else {
                val next = path.getOrNull(1) ?: socket.cell
                cell.requireEdgeTo(next).opposite()
            }
            val to = if (index < path.lastIndex) cell.requireEdgeTo(path[index + 1])
            else cell.requireEdgeTo(socket.cell)
            cell to WorldBeltType(from, to)
        }.toMap()
    }
}

private fun WorldBeltType.samePath(other: WorldBeltType): Boolean = connections == other.connections

private fun WorldBeltType.connectedEdges(): List<WorldBeltEdge> =
    WorldBeltEdge.entries.filter { connections and it.mask != 0 }

private fun WorldBeltType.edgeExcept(edge: WorldBeltEdge?): WorldBeltEdge? =
    connectedEdges().firstOrNull { it != edge }

private fun WorldBeltType.crosses(other: WorldBeltType): Boolean =
    straight && other.straight && connections and other.connections == 0

private fun WorldBeltType.mergedKind(other: WorldBeltType): ModuleKind? = when {
    crosses(other) -> LogisticsBridgeModule.kind
    Integer.bitCount(connections or other.connections) == 3 && connections and other.connections != 0 ->
        JunctionModule.kind
    else -> null
}

private fun undirectedTypes(
    path: List<BeltCell>,
    line: BeltStroke,
    sockets: Map<WorldPort, BeltSocket>,
    belts: Map<BeltCell, WorldBeltType>,
): List<Pair<BeltCell, WorldBeltType>>? {
    val result = mutableListOf<Pair<BeltCell, WorldBeltType>>()
    path.forEachIndexed { index, cell ->
        val from = when {
            index > 0 -> cell.requireEdgeTo(path[index - 1])
            line.start is BeltTerminal.Port -> cell.requireEdgeTo(sockets.getValue(line.start.port).cell)
            line.start is BeltTerminal.Belt -> {
                val next = path.getOrNull(1)?.let(cell::requireEdgeTo)
                belts[line.start.cell]?.edgeExcept(next) ?: next?.opposite()
            }
            else -> path.getOrNull(1)?.let(cell::requireEdgeTo)?.opposite()
        } ?: error("传送带缺少连接方向")
        val to = when {
            index < path.lastIndex -> cell.requireEdgeTo(path[index + 1])
            line.end is BeltTerminal.Port -> cell.requireEdgeTo(sockets.getValue(line.end.port).cell)
            line.end is BeltTerminal.Belt -> belts[line.end.cell]?.edgeExcept(from) ?: from.opposite()
            else -> from.opposite()
        }
        if (to == from) return null
        result += cell to WorldBeltType(from, to)
    }
    return result
}

private fun BeltDevice.lineSockets(): List<BeltSocket> {
    val kind = kind ?: return emptyList()
    val contract = worldModuleContract(kind)
    val sockets = sockets()
    return contract.ports.filter { contract.map.inlineValve || it.direction == LINE }.mapNotNull { definition ->
        val index = contract.physicalPortIndex(definition.id)
        sockets.find { it.port.side == definition.side && it.port.index == index }
    }
}

private fun BeltDraft.beltPlacement(device: BeltDevice): BeltPlacement {
    if (device.pipeHub) return BeltPlacement.Clear
    val affected = belts.keys.filterTo(linkedSetOf(), device::contains)
    if (affected.isEmpty()) return BeltPlacement.Clear
    if (device.junction) return BeltPlacement.Insert(affected, emptyList())
    // 单格器件可以直接替换两端都紧贴模块的末节传送带，无需再补一格引线。
    if (device.singleCell && device.lineSockets().size == 2 && device.sockets().all { socket ->
            belts.getValue(device.center).connects(socket.outward.x, socket.outward.y)
        }) return BeltPlacement.Insert(affected, emptyList())

    val lineSockets = device.lineSockets()
    if (lineSockets.size < 2) return BeltPlacement.Blocked
    val steps = listOf(BeltCell(1, 0), BeltCell(-1, 0), BeltCell(0, 1), BeltCell(0, -1))
    val boundaries = affected.flatMap { cell ->
        val type = belts.getValue(cell)
        steps.filter { step ->
            val neighbor = belts[cell + step]
            neighbor != null && type.connects(step.x, step.y) && neighbor.connects(-step.x, -step.y)
        }.map { cell + it }
    }.filter { it !in affected }.distinct()
    if (boundaries.isEmpty() || boundaries.size > lineSockets.size) return BeltPlacement.Blocked
    val unaffectedCells = belts.keys - affected
    val occupiedDevices = devices.filter { it.id != device.id }

    fun route(start: BeltCell, goal: BeltCell): List<BeltCell>? {
        if (start == goal) return listOf(start)
        if (goal in unaffectedCells || occupiedDevices.any { it.contains(goal) }) return null
        val margin = 5
        val minX = min(min(start.x, goal.x), device.box.left) - margin
        val maxX = max(max(start.x, goal.x), device.box.right) + margin
        val minY = min(min(start.y, goal.y), device.box.top) - margin
        val maxY = max(max(start.y, goal.y), device.box.bottom) + margin
        val queue = ArrayDeque<BeltCell>()
        val previous = linkedMapOf<BeltCell, BeltCell?>()
        queue.add(start)
        previous[start] = null
        val steps = listOf(BeltCell(1, 0), BeltCell(-1, 0), BeltCell(0, 1), BeltCell(0, -1))
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (current == goal) break
            for (step in steps) {
                val next = current + step
                if (next.x !in minX..maxX || next.y !in minY..maxY || next in previous) continue
                val blocked = next != goal && next != start && (
                    device.contains(next) || occupiedDevices.any { it.contains(next) } ||
                        next in unaffectedCells
                    )
                if (blocked) continue
                previous[next] = current
                queue.addLast(next)
            }
        }
        if (goal !in previous) return null
        return buildList {
            var current: BeltCell? = goal
            while (current != null) {
                add(current)
                current = previous[current]
            }
            reverse()
        }
    }

    fun connected(boundary: BeltCell, socket: BeltSocket): List<BeltCell>? {
        val approach = route(boundary, socket.outside) ?: return null
        return approach
    }

    var best: List<BeltInsertionPath>? = null
    var bestCost = Int.MAX_VALUE
    fun assign(index: Int, used: MutableSet<Int>, paths: MutableList<BeltInsertionPath>, cost: Int) {
        if (cost >= bestCost) return
        if (index == boundaries.size) {
            best = paths.toList()
            bestCost = cost
            return
        }
        for (socketIndex in lineSockets.indices) {
            if (!used.add(socketIndex)) continue
            val path = connected(boundaries[index], lineSockets[socketIndex])
            if (path != null) {
                paths += BeltInsertionPath(path, lineSockets[socketIndex])
                assign(index + 1, used, paths, cost + path.size)
                paths.removeAt(paths.lastIndex)
            }
            used.remove(socketIndex)
        }
    }
    assign(0, mutableSetOf(), mutableListOf(), 0)
    val paths = best ?: return BeltPlacement.Blocked
    return BeltPlacement.Insert(
        removeCells = affected,
        paths = paths,
    )
}

private fun WorldSnapshot.toBeltDraft(): BeltDraft {
    val modules = modules.associateBy { it.id }
    val hidden = this.modules.filterTo(hashSetOf()) { it.coreOwned }.mapTo(hashSetOf()) { it.id }
    val core = BeltDevice(
        id = 0L,
        kind = null,
        center = BeltCell(corePlacement.x, corePlacement.y),
        turns = corePlacement.turns,
    )
    val devices = buildList {
        add(core)
        this@toBeltDraft.modules.filterNot { it.id in hidden }.forEach { module ->
            add(BeltDevice(
                id = module.id,
                kind = module.kind,
                center = BeltCell(module.x, module.y),
                turns = if (worldModuleContract(module.kind).map.fixedRotation) 0 else module.turns,
                configuration = module.configuration,
                name = module.name,
            ))
        }
    }
    val coreSources = coreSources.associate { it.slot to it.moduleId }
    val belts = belts.associate { it.cell.beltCell() to it.type }
    val sources = coreSources.mapNotNull { (slot, moduleId) ->
        modules[moduleId]?.let { module ->
            slot to module.coreSourceKey()
        }
    }.toMap()
    return BeltDraft(devices, belts, sources, pipes.associate { it.cell.beltCell() to it.type })
}

internal sealed interface BeltIntent {
    data class Place(
        val devices: List<BeltDevice>,
        val belts: Map<BeltCell, WorldBeltType>,
        val removeBelts: List<BeltCell>,
        val copy: Boolean,
        val pipes: Map<BeltCell, WorldBeltType>,
        val removePipes: List<BeltCell>,
    ) : BeltIntent
    data class AddPipe(val plan: BeltRoutePlan) : BeltIntent
    data class AddBelt(val plan: BeltRoutePlan) : BeltIntent
    data class Remove(val moduleIds: Set<Long>, val cells: Set<BeltCell>, val pipes: Set<BeltCell> = emptySet()) : BeltIntent
    data class RemoveBelt(val cell: BeltCell) : BeltIntent
    data class RemoveBeltComponent(val cell: BeltCell) : BeltIntent
    data class Configure(val moduleId: Long, val configuration: WorldConfiguration) : BeltIntent
    data class ChooseSource(val index: Int, val value: String?) : BeltIntent
    data object RestoreDefault : BeltIntent
    data object Undo : BeltIntent
    data object Redo : BeltIntent
}

internal class BeltEditorState(session: BeltSession, blueprint: BeltDraft? = null) {
    val readOnly = blueprint != null
    private var nextPreviewId = -1L
    var draft by mutableStateOf(blueprint ?: BeltDraft())
        private set
    var camera by mutableStateOf(if (session.camera.oblique) session.camera else session.camera.copy(yaw = session.camera.alignedYaw))
    // 仅过渡时使用。两种视角共享同一个实际角度，恢复会话也只读取相机。
    var yawTarget by mutableStateOf<Float?>(null)
    fun turnLeft() {
        yawTarget = (yawTarget ?: camera.yaw) - 90f
    }
    fun alignTop() {
        if (!camera.oblique) yawTarget = camera.alignedYaw.takeIf { it != camera.yaw }
    }
    fun switchView() {
        camera = camera.copy(oblique = !camera.oblique)
        if (camera.oblique) yawTarget = null else alignTop()
    }

    var preview by mutableStateOf(session.preview)
    var previewGroup by mutableStateOf(session.previewGroup)
    private var previewBelts by mutableStateOf(session.previewBelts)
    private var previewAnchor by mutableStateOf(session.previewAnchor)
    private var previewSourceBelts by mutableStateOf(session.previewSourceBelts)
    var piping by mutableStateOf(session.piping)
    var selectedPipes by mutableStateOf(emptySet<BeltCell>())
    private var previewPipes by mutableStateOf(session.previewPipes)
    private var sourcePipes by mutableStateOf(session.sourcePipes)
    val pipeHit get() = selected?.pipe == true
    val pipeCells by derivedStateOf {
        (draft.pipes - sourcePipes.toSet() - moving.filter { it.pipeHub }.map { it.center }.toSet() - pipePlan?.removeCells.orEmpty()) + previewPipes + pipePlan?.belts.orEmpty()
    }
    val pipePreview get() = previewPipes.keys + pipePlan?.belts.orEmpty().keys
    var wiring by mutableStateOf(session.wiring)
    var stroke by mutableStateOf(session.stroke)
    var cursor by mutableStateOf(session.cursor)
    var hover by mutableStateOf<WorldPort?>(null)
    var hoverCell by mutableStateOf<BeltCell?>(null)
    var pressing by mutableStateOf<BeltCell?>(null)
    var selected by mutableStateOf<BeltHit?>(null)
    var candidates by mutableStateOf<List<BeltHit>>(emptyList())
    var candidateAction by mutableStateOf(BeltCandidateAction.Select)
        private set
    var candidateAnchor by mutableStateOf<BeltCell?>(null)
        private set
    var menu by mutableStateOf<PlannerMenu?>(null)
    var outlet by mutableStateOf<WorldPort?>(null)
    val selectedRoute by derivedStateOf {
        if (previewActive || selecting) emptySet() else selected?.cell?.let { if (pipeHit) draft.pipeComponent(it) else draft.beltComponent(it) }.orEmpty()
    }
    var configuring by mutableStateOf(false)
    var sourceIndex by mutableStateOf<Int?>(null)
    val activeSocket get() = outlet?.let(sockets::get) ?: sourceIndex?.let { index ->
        sockets.values.find { it.port.moduleId == 0L && it.output && it.port.index == index }
    }
    var mouse by mutableStateOf(false)
    var selecting by mutableStateOf(false)
    var marquee by mutableStateOf<Pair<Offset, Offset>?>(null)
    var reverse by mutableStateOf(false)
    var continuous by mutableStateOf(session.continuous)
    var copyWhileMoving by mutableStateOf(session.copyWhileMoving)
    var allowEmptyEndpoints by mutableStateOf(session.allowEmptyEndpoints)
    var autoJunctions by mutableStateOf(session.autoJunctions)
    var openInspectorOnSecondClick by mutableStateOf(session.openInspectorOnSecondClick)
    private var fixedSource = session.fixedSource
    private val workingDraft get() = if (piping) draft.copy(devices = draft.devices.filter { it.blocksPipe }, belts = draft.pipes) else draft
    var selection by mutableStateOf(emptySet<Long>())
    var selectedBelts by mutableStateOf(emptySet<BeltCell>())
    var canUndo by mutableStateOf(false)
    var canRedo by mutableStateOf(false)
    var submit: (BeltIntent) -> Unit = {}
    val previewCenter get() = preview?.center ?: previewAnchor
    val canCopyMoving get() = previewActive && moving.isNotEmpty() && moving.none(BeltDevice::isCore) && moving.any { it.id > 0 }
    val previewActive get() = preview != null || previewGroup.isNotEmpty() || previewBelts != null
    private val moving by derivedStateOf { preview?.let { listOf(it) } ?: previewGroup }
    val devices by derivedStateOf {
        if (moving.isEmpty()) draft.devices else {
            val moved = moving.mapTo(mutableSetOf()) { it.id }
            draft.devices.filterNot { it.id in moved } + moving
        }
    }
    val activeWarehouse by derivedStateOf { connectedWarehouse(devices.mapNotNull(BeltDevice::warehousePart)) }
    val sockets by derivedStateOf { devices.flatMap { it.sockets() }.associateBy { it.port } }
    private val insertionPreview by derivedStateOf {
        moving.singleOrNull()?.let {
            draft.copy(belts = draft.belts - previewSourceBelts.toSet()).beltPlacement(it)
        }
    }
    private val insertionBelts by derivedStateOf {
        (insertionPreview as? BeltPlacement.Insert)?.paths.orEmpty()
            .flatMap { it.types().entries }
            .associate { it.toPair() }
    }
    private val strokePlan by derivedStateOf { if (piping) null else stroke?.let { routePlan(it, cursor) } }
    private val pipePlan by derivedStateOf { if (piping) stroke?.let { routePlan(it, cursor) } else null }
    private val strokeBelts by derivedStateOf { strokePlan?.belts.orEmpty() }
    private val strokeCells by derivedStateOf { strokeBelts.keys.toList() }
    val previewJunctions by derivedStateOf { (strokePlan ?: pipePlan)?.junctions.orEmpty().filterValues { it != null } }
    val beltCells by derivedStateOf {
        val base = (draft.belts.keys - previewSourceBelts.toSet()).toMutableSet()
        val insertion = insertionPreview
        if (insertion is BeltPlacement.Insert) {
            base.removeAll(insertion.removeCells)
            base.addAll(insertionBelts.keys)
        }
        base.removeAll(strokePlan?.removeCells.orEmpty())
        base.addAll(previewBelts.orEmpty().keys)
        base.addAll(strokeCells)
        base.toSet()
    }
    val previewBeltCells by derivedStateOf {
        buildSet {
            addAll(previewBelts.orEmpty().keys)
            addAll(strokeCells)
            addAll(insertionBelts.keys)
        }
    }
    fun beltTypeAt(cell: BeltCell): WorldBeltType = previewBelts.orEmpty()[cell]
        ?: strokeBelts[cell]
        ?: insertionBelts[cell]
        ?: draft.belts[cell]
        ?: error("传送带坐标不存在")

    private fun routePlan(line: BeltStroke, previewCursor: BeltCell? = null): BeltRoutePlan {
        val medium = if (piping) "管线" else "传送带"
        val tracks = workingDraft.belts
        val junction = if (piping) PipeJunctionModule.kind else JunctionModule.kind
        val bridge = if (piping) PipeBridgeModule.kind else LogisticsBridgeModule.kind
        fun merge(a: WorldBeltType, b: WorldBeltType) = when (a.mergedKind(b)) {
            JunctionModule.kind -> junction
            LogisticsBridgeModule.kind -> bridge
            else -> null
        }
        val path = line.path(sockets, previewCursor).gridPath()
        if (path.size == 1 && line.start !is BeltTerminal.Port && line.end !is BeltTerminal.Port) return BeltRoutePlan(emptyMap(), error = "请选择方向")
        if (path.isEmpty()) return BeltRoutePlan(emptyMap(), error = "${medium}路径为空")
        if (piping && path.any { cell -> draft.devices.any { !it.singleCell && it.contains(cell) } }) return BeltRoutePlan(emptyMap(), error = "管线不能穿过设备")
        val visits = undirectedTypes(path, line, sockets, tracks)
            ?: return BeltRoutePlan(emptyMap(), error = "${medium}路径没有形成两个连接方向")
        val planned = linkedMapOf<BeltCell, WorldBeltType>()
        val selfJunctions = linkedMapOf<BeltCell, ModuleKind?>()
        for ((cell, type) in visits) {
            val selfJunction = selfJunctions[cell]
            if (selfJunction != null) {
                if (selfJunction == bridge && !type.straight) {
                    selfJunctions[cell] = junction
                }
                continue
            }
            val previous = planned[cell]
            if (previous == null) {
                planned[cell] = type
                continue
            }
            if (previous.samePath(type)) continue
            val kind = merge(previous, type)
                ?: return BeltRoutePlan(planned, error = "${medium}自身重叠连接冲突")
            planned.remove(cell)
            selfJunctions[cell] = kind
        }
        fun invalid(message: String) = BeltRoutePlan(planned, junctions = selfJunctions, error = message)

        val additions = linkedMapOf<BeltCell, WorldBeltType>()
        val removals = linkedSetOf<BeltCell>()
        val junctions = linkedMapOf<BeltCell, ModuleKind?>().apply { putAll(selfJunctions) }
        val existingJunctions = draft.devices.filter { if (piping) it.pipeHub else it.junction }.associateBy(BeltDevice::center)
        for ((cell, routeType) in planned) {
            val existingDevice = existingJunctions[cell]
            if (existingDevice != null) {
                when (existingDevice.kind) {
                    junction -> continue
                    bridge -> {
                        if (routeType.straight) continue
                        junctions[cell] = junction
                        continue
                    }
                }
            }
            val existing = tracks[cell]
            if (existing == null) {
                additions[cell] = routeType
                continue
            }
            if (existing.samePath(routeType)) continue
            val visitIndexes = visits.mapIndexedNotNull { index, visit -> index.takeIf { visit.first == cell } }
            val atStart = visitIndexes.any { it == 0 }
            val atEnd = visitIndexes.any { it == visits.lastIndex }
            var kind = merge(existing, routeType)
            val oldOnly = existing.connectedEdges().singleOrNull { edge ->
                routeType.connections and edge.mask == 0
            }
            val oldOnlyConnected = oldOnly?.let { edge ->
                tracks[cell.moved(edge)]?.connects(-edge.dx, -edge.dy) == true
            } == true
            if (kind == junction && !oldOnlyConnected && (atStart || atEnd)) kind = null
            if (!autoJunctions && kind == junction) kind = null
            if (kind == null) {
                if (atStart || atEnd || !oldOnlyConnected) additions[cell] = routeType
                else return invalid("${medium}重叠连接冲突")
            } else {
                removals += cell
                junctions[cell] = kind
            }
        }
        for (cell in selfJunctions.keys) {
            additions.remove(cell)
            if (cell in tracks) removals += cell
        }
        if (junctions.keys.any { cell -> draft.devices.any { it.contains(cell) && it != existingJunctions[cell] } }) {
            return BeltRoutePlan(additions, removals, junctions, "桥和分汇流器不能与其他设备重叠")
        }
        return BeltRoutePlan(additions, removals, junctions)
    }
    fun beltPreviewInvalid(cell: BeltCell): Boolean = cell in previewBeltCells && when {
        cell in strokeCells -> wireError != null
        insertionPreview is BeltPlacement.Insert -> placementInvalid
        else -> false
    }
    val disconnectedPlacement by derivedStateOf {
        moving.any { it.kind in warehouseKinds && it.id !in activeWarehouse }
    }
    val placementInvalid by derivedStateOf {
        val moved = moving.mapTo(mutableSetOf()) { it.id }
        val deviceCollision = draft.devices.any { existing ->
            existing.id !in moved && moving.any { candidate ->
                existing.overlaps(candidate) && !(existing.junction && candidate.junction && existing.center == candidate.center)
            }
        } || moving.indices.any { first ->
            (first + 1 until moving.size).any { second -> moving[first].overlaps(moving[second]) }
        }
        val remainingBelts = draft.belts.keys - previewSourceBelts.toSet()
        val beltCollision = moving.any { device -> !device.pipeHub && remainingBelts.any(device::contains) }
        val insertion = insertionPreview
        val previewBeltCollision = previewBelts.orEmpty().keys.any { cell ->
            draft.devices.any { it.id !in moved && !it.junction && !it.pipeHub && it.contains(cell) } || moving.any { !it.pipeHub && it.contains(cell) }
        }
        val existingPipes = draft.pipes.keys - sourcePipes.toSet()
        val pipeCollision = previewPipes.keys.any { it in existingPipes } ||
            devices.any { d -> d.blocksPipe && (previewPipes.keys.any(d::contains) ||
                d.id in moved && !d.pipeHub && existingPipes.any(d::contains)) }
        disconnectedPlacement || pipeCollision || deviceCollision || beltCollision && insertion !is BeltPlacement.Insert || previewBeltCollision
    }
    val placementBlocked by derivedStateOf { placementInvalid }
    val wireError get() = stroke?.let { line ->
        if (piping) return@let pipePlan?.error
        workingDraft.connectionError(line, sockets, cursor)
            ?: routePlan(line, cursor).error
            ?: if (!allowEmptyEndpoints && line.start is BeltTerminal.Free)
                "传送带起点需要已有设备或传送带" else null
    }
    val toolActive get() = wiring || previewCenter != null || selected != null || selecting || hasSelection
    val hasSelection get() = selectedPipes.isNotEmpty() || selection.isNotEmpty() || selectedBelts.isNotEmpty()

    fun saved() = BeltSession(camera, preview, wiring, stroke, cursor, previewGroup, previewBelts,
        previewAnchor, previewSourceBelts, continuous, copyWhileMoving, fixedSource,
        allowEmptyEndpoints, autoJunctions, openInspectorOnSecondClick, piping, previewPipes, sourcePipes)

    fun sync(world: WorldSnapshot) {
        draft = world.toBeltDraft()
        selected = selected?.let { hit ->
            hit.device?.id?.let { id -> draft.devices.find { it.id == id }?.let { BeltHit(device = it) } }
                ?: hit.cell?.takeIf { it in (if (hit.pipe) draft.pipes else draft.belts) }?.let { hit }
        }
        if (selected == null) clearInspector()
        selection = selection.intersect(draft.devices.mapTo(mutableSetOf()) { it.id })
        selectedBelts = selectedBelts.intersect(draft.belts.keys)
        selectedPipes = selectedPipes.intersect(draft.pipes.keys)
    }

    private fun clearInspector() {
        configuring = false
        sourceIndex = null
        outlet = null
    }

    fun openMenu(target: PlannerMenu) {
        menu = if (menu == target) null else target
    }

    fun locateCore() {
        menu = null
        draft.devices.find { it.isCore }?.let { camera = camera.centered(it.center.point) }
    }

    fun undo() { if (canUndo) submit(BeltIntent.Undo) }
    fun redo() { if (canRedo) submit(BeltIntent.Redo) }

    fun resetTools() {
        selected = null
        candidates = emptyList()
        candidateAnchor = null
        candidateAction = BeltCandidateAction.Select
        preview = null
        previewGroup = emptyList()
        previewBelts = null
        previewPipes = emptyMap()
        sourcePipes = emptyList()
        previewAnchor = null
        previewSourceBelts = emptyList()
        cursor = null
        stroke = null
        hover = null
        wiring = false
        piping = false
        menu = null
        clearInspector()
        selecting = false
        reverse = false
        marquee = null
        selection = emptySet()
        selectedBelts = emptySet()
        selectedPipes = emptySet()
        continuous = false
    }

    fun cancel() {
        when {
            previewActive -> {
                preview = null
                previewGroup = emptyList()
                previewBelts = null
                previewPipes = emptyMap()
                sourcePipes = emptyList()
                previewAnchor = null
                previewSourceBelts = emptyList()
                cursor = null
                hover = null
            }
            stroke != null -> {
            stroke = null
            cursor = null
            hover = null
            }
            else -> resetTools()
        }
    }

    fun chooseSource(index: Int, value: String?) {
        Log.i(EDITOR_TAG, "选择核心出口 槽位=$index 来源=${value ?: "清除"}")
        submit(BeltIntent.ChooseSource(index, value))
    }

    fun configure(device: BeltDevice, configuration: WorldConfiguration) {
        submit(BeltIntent.Configure(device.id, configuration))
    }

    fun build(kind: ModuleKind) {
        if (preview?.id?.let { it < 0 } == true && preview?.kind == kind) return
        resetTools()
        val item = BeltDevice(nextPreviewId--, kind, hoverCell ?: camera.center.beltCell())
        preview = if (kind == WarehouseOutlet.kind) snapPreviewRotation(item) else item
    }

    fun move(device: BeltDevice) {
        val keepSelected = selected
        val keepSelecting = selecting
        val keepSelection = selection
        val keepBelts = selectedBelts
        val keepPipes = selectedPipes
        resetTools()
        selected = keepSelected ?: BeltHit(device = device)
        selecting = keepSelecting
        selection = keepSelection
        selectedBelts = keepBelts
        selectedPipes = keepPipes
        preview = device
    }

    private fun startGroupPreview(
        devices: List<BeltDevice>,
        belts: Map<BeltCell, WorldBeltType>,
        sourceBelts: List<BeltCell>,
        pivot: BeltCell? = null,
        pipes: Map<BeltCell, WorldBeltType> = emptyMap(),
        originals: List<BeltCell> = emptyList(),
    ) {
        val points = devices.flatMap { device -> listOf(
            BeltCell(device.box.left, device.box.top),
            BeltCell(device.box.right, device.box.bottom),
        ) } + belts.keys + pipes.keys
        if (points.isEmpty()) return
        val anchor = pivot ?: BeltCell(
            ((points.minOf(BeltCell::x) + points.maxOf(BeltCell::x)) / 2f).roundToInt(),
            ((points.minOf(BeltCell::y) + points.maxOf(BeltCell::y)) / 2f).roundToInt(),
        )
        val keepSelected = selected
        val keepMarquee = selecting
        val keepModules = selection
        val keepBelts = selectedBelts
        val keepPipes = selectedPipes
        resetTools()
        selected = keepSelected
        selecting = keepMarquee
        selection = keepModules
        selectedBelts = keepBelts
        selectedPipes = keepPipes
        previewGroup = devices
        previewBelts = belts
        previewPipes = pipes
        sourcePipes = originals
        previewSourceBelts = sourceBelts
        previewAnchor = anchor
    }

    fun toggleMarquee() {
        if (selecting) {
            selecting = false
            reverse = false
            marquee = null
            dismissCandidates()
        } else {
            resetTools()
            selecting = true
        }
    }

    fun applyMarquee() {
        val (a, b) = marquee ?: return
        val left = min(a.x, b.x).toInt()
        val right = max(a.x, b.x).toInt()
        val top = min(a.y, b.y).toInt()
        val bottom = max(a.y, b.y).toInt()
        fun intersects(x1: Int, y1: Int, x2: Int, y2: Int) = min(x1, x2) <= right && max(x1, x2) >= left &&
            min(y1, y2) <= bottom && max(y1, y2) >= top
        val ids = devices.filter { device ->
            intersects(device.box.left, device.box.top, device.box.right, device.box.bottom)
        }.map { it.id }
        val pipeTiles = draft.pipes.keys.filter { it.x in left..right && it.y in top..bottom }
        selectedPipes = if (reverse) selectedPipes - pipeTiles.toSet() else selectedPipes + pipeTiles
        val beltCells = draft.belts.keys.filter { it.x in left..right && it.y in top..bottom }
        selection = if (reverse) selection - ids.toSet() else selection + ids
        selectedBelts = if (reverse) selectedBelts - beltCells.toSet() else selectedBelts + beltCells
    }

    fun moveSelection(pivot: BeltCell? = null) {
        selected?.device?.let { move(it); return }
        val singleBelt = selected?.cell
        if (singleBelt != null) {
            if (pipeHit) return movePipe(singleBelt, pivot)
            startGroupPreview(
                emptyList(), mapOf(singleBelt to checkNotNull(draft.belts[singleBelt])),
                listOf(singleBelt), pivot,
            )
            return
        }
        val group = draft.devices.filter { !it.isCore && it.id in selection }
        val belts = selectedBelts.associateWith { checkNotNull(draft.belts[it]) }
        val pipes = selectedPipes.associateWith { draft.pipes.getValue(it) }
        startGroupPreview(group, belts, belts.keys.toList(), pivot, pipes, pipes.keys.toList())
    }

    val canDuplicate get() = !previewActive && !wiring && (hasSelection || selected != null) &&
        0L !in selection && selected?.device?.isCore != true

    fun selectedLayout(): WorldLayout? {
        if (!canDuplicate) return null
        val devices = draft.devices.filter { it.id in selection || it.id == selected?.device?.id }
        val cells = selectedBelts + listOfNotNull(selected?.cell.takeUnless { pipeHit })
        val pipes = selectedPipes + listOfNotNull(selected?.cell.takeIf { pipeHit })
        val layout = WorldLayout(
            devices.map { device ->
                WorldModuleAddition(checkNotNull(device.kind), device.center.x, device.center.y,
                    device.turns, device.name, device.configuration)
            },
            cells.map { WorldBelt(it.worldCell(), draft.belts.getValue(it)) },
            pipes = pipes.map { WorldBelt(it.worldCell(), draft.pipes.getValue(it)) },
        )
        return layout.takeIf { it.portable }
    }

    fun copySelection() {
        selectedLayout()?.let(::placeCopy)
    }

    fun placeCopy(layout: WorldLayout) {
        if (!layout.portable) return
        val target = hoverCell ?: camera.center.beltCell()
        resetTools()
        startGroupPreview(
            layout.modules.map {
                BeltDevice(nextPreviewId--, it.kind, BeltCell(it.x, it.y), it.turns, it.configuration, it.name)
            },
            layout.belts.associate { it.cell.beltCell() to it.type },
            emptyList(), pipes = layout.pipes.associate { it.cell.beltCell() to it.type },
        )
        movePreview(target)
    }

    private fun transformGroup(turns: Int, center: BeltCell) {
        val anchor = previewAnchor ?: return
        // 围绕同一个整格锚点旋转，跨越零坐标也不舍入，四次旋转回到原位。
        fun transform(cell: BeltCell) = center + (cell - anchor).rotated(turns)
        previewGroup = previewGroup.map {
            it.copy(
                center = transform(it.center),
                turns = if (it.junction || it.pipeHub) 0 else (it.turns + turns) and 3,
            )
        }
        previewPipes = previewPipes.map { (cell, type) -> transform(cell) to type.rotated(turns) }.toMap()
        previewBelts = previewBelts?.map { (cell, type) -> transform(cell) to type.rotated(turns) }?.toMap()
        previewAnchor = center
    }

    fun movePreview(center: BeltCell) {
        if (previewCenter == center) return
        if (previewGroup.isNotEmpty() || previewBelts != null) transformGroup(0, center)
        else preview = preview?.copy(center = center)?.let(::snapPreviewRotation)
    }

    private fun snapPreviewRotation(device: BeltDevice): BeltDevice {
        if (device.junction || device.pipeHub) return device.copy(turns = 0)
        if (device.kind == WarehouseOutlet.kind) {
            val neighbors = draft.devices.filterNot { it.id == device.id }.mapNotNull(BeltDevice::warehousePart)
            return (0..3).map { device.copy(turns = (device.turns + it) and 3) }.firstOrNull { item ->
                val part = checkNotNull(item.warehousePart())
                neighbors.any(part::attachedTo) && draft.devices.none(item::overlaps)
            } ?: device
        }
        if (device.id >= 0) return device
        val otherSockets = draft.devices.filter { it.id != device.id && (device.singleCell || it.singleCell) }
            .flatMap(BeltDevice::sockets)
        fun score(candidate: BeltDevice): Int = candidate.sockets().sumOf { socket ->
            val belt = (if (socket.pipe) draft.pipes else draft.belts)[socket.outside]
            val beltScore = if (belt?.connects(-socket.outward.x, -socket.outward.y) == true) 2 else 0
            val deviceScore = if (otherSockets.any { it.pipe == socket.pipe && it.cell == socket.outside && it.outside == socket.cell }) 1 else 0
            beltScore + deviceScore
        }
        val candidates = (0..3).map { turns -> device.copy(turns = turns) }
        val best = candidates.maxWithOrNull(compareBy<BeltDevice>({ score(it) }, { it.turns == device.turns }))
        return best?.takeIf { score(it) > 0 } ?: device
    }

    fun rotate() {
        when {
            previewGroup.isNotEmpty() || previewBelts != null -> transformGroup(1, checkNotNull(previewAnchor))
            preview != null -> preview = preview?.let {
                it.copy(turns = if (it.junction || it.pipeHub) 0 else (it.turns + 1) and 3)
            }
            wiring -> stroke = stroke?.let { it.copy(verticalFirst = !it.verticalFirst) }
        }
    }

    fun confirm(repeat: Boolean = false, copyMoving: Boolean = false) {
        if (previewActive) {
            if (placementInvalid) return
            val device = preview
            val adding = moving.any { it.id < 0 }
            val copy = copyWhileMoving && copyMoving && !adding && moving.none(BeltDevice::isCore)
            val keepSingle = adding && device != null && (repeat || continuous)
            val keepBlueprint = (repeat || continuous) && device == null && sourcePipes.isEmpty() && previewSourceBelts.isEmpty() && (adding || previewBelts != null)
            val templateDevices = moving
            val templatePipes = previewPipes
            val templateBelts = previewBelts.orEmpty()
            val anchor = previewAnchor
            submit(BeltIntent.Place(
                moving, previewBelts.orEmpty(), if (copy) emptyList() else previewSourceBelts, copy,
                previewPipes, if (copy) emptyList() else sourcePipes,
            ))
            preview = null
            previewGroup = emptyList()
            previewBelts = null
            previewPipes = emptyMap()
            sourcePipes = emptyList()
            previewAnchor = null
            previewSourceBelts = emptyList()
            if (keepSingle) preview = device.copy(id = nextPreviewId--)
            if (keepBlueprint) {
                val ids = templateDevices.associate { it.id to nextPreviewId-- }
                previewGroup = templateDevices.map { it.copy(id = ids.getValue(it.id)) }
                previewBelts = templateBelts
                previewPipes = templatePipes
                previewAnchor = anchor
            }
            return
        }
        val line = stroke ?: return
        if (wireError != null) return
        if (piping) {
            submit(BeltIntent.AddPipe(pipePlan ?: return))
            stroke = null
            cursor = null
            hover = null
            return
        }
        val plan = routePlan(line, cursor)
        if (plan.error != null) return
        submit(BeltIntent.AddBelt(plan))
        val path = line.path(sockets, cursor)
        if (!mouse) {
            stroke = null
            cursor = null
            hover = null
            return
        }
        stroke = when (val end = line.end) {
            is BeltTerminal.Port -> null
            is BeltTerminal.Belt -> null
            is BeltTerminal.Free -> BeltStroke(BeltTerminal.Belt(end.cell), verticalFirst = line.verticalFirst)
            null -> BeltStroke(BeltTerminal.Belt(path.last()), verticalFirst = line.verticalFirst)
        }
        cursor = when (val start = stroke?.start) {
            is BeltTerminal.Belt -> start.cell
            is BeltTerminal.Free -> start.cell
            else -> null
        }
        hover = null
    }

    fun removeSelection() {
        val ids = (selection + listOfNotNull(selected?.device?.id) + moving.map { it.id }) - draft.devices.single { it.isCore }.id
        val cells = selectedBelts + listOfNotNull(selected?.cell.takeUnless { pipeHit })
        val pipes = selectedPipes + listOfNotNull(selected?.cell.takeIf { pipeHit })
        if (ids.isEmpty() && cells.isEmpty() && pipes.isEmpty()) return
        submit(BeltIntent.Remove(ids.filterTo(mutableSetOf()) { it > 0 }, cells, pipes))
        resetTools()
    }

    fun removeSelectedBelt() {
        val hit = selected ?: return
        val cell = hit.cell ?: return
        if (pipeHit) submit(BeltIntent.Remove(emptySet(), emptySet(), setOf(cell))) else submit(BeltIntent.RemoveBelt(cell))
        resetTools()
    }

    fun removeSelectedBeltComponent() {
        val cell = selected?.cell ?: return
        if (pipeHit) submit(BeltIntent.Remove(emptySet(), emptySet(), draft.pipeComponent(cell))) else submit(BeltIntent.RemoveBeltComponent(cell))
        resetTools()
    }

    fun removeSelectedBeltComponents() {
        val seeds = selectedBelts + listOfNotNull(selected?.cell.takeUnless { pipeHit })
        val pipes = (selectedPipes + listOfNotNull(selected?.cell.takeIf { pipeHit })).flatMapTo(linkedSetOf(), draft::pipeComponent)
        val cells = seeds.flatMapTo(linkedSetOf(), draft::beltComponent)
        if (cells.isEmpty() && pipes.isEmpty()) return
        submit(BeltIntent.Remove(emptySet(), cells, pipes))
        resetTools()
    }

    fun socketAt(point: Offset, radius: Float): BeltSocket? {
        val start = stroke?.start?.portOrNull?.let { sockets[it] }
        val previous = stroke?.corners?.lastOrNull() ?: start?.outside
        return sockets.values.asSequence().filter { socket ->
            socket.pipe == piping && socket != start && ((socket.cell.point - point).getDistance() <= radius ||
                (socket.outside.point - point).getDistance() <= radius)
        }.minByOrNull { socket ->
            val outside = (socket.outside.point - point).getDistanceSquared()
            val inside = (socket.cell.point - point).getDistanceSquared()
            val approach = if (socket.flexible && previous != null) (socket.outside.point - previous.point).getDistance() else 0f
            min(inside, outside) + .01f * outside + .001f * approach
        }
    }

    fun deviceAt(cell: BeltCell) = devices.lastOrNull { it.contains(cell) }

    fun startWiring(pipe: Boolean = false) {
        resetTools()
        piping = pipe
        wiring = true
    }

    fun startWire(socket: BeltSocket) {
        if (wiring && socket.pipe != piping) return
        piping = socket.pipe
        startWire(BeltTerminal.Port(socket.port))
    }

    private fun startWire(terminal: BeltTerminal) {
        startWiring(piping)
        fixedSource = true
        stroke = BeltStroke(start = terminal, verticalFirst = true)
        cursor = when (terminal) {
            is BeltTerminal.Port -> sockets.getValue(terminal.port).outside
            is BeltTerminal.Belt -> terminal.cell
            is BeltTerminal.Free -> terminal.cell
        }
    }

    fun startWireAt(cell: BeltCell): Boolean {
        if (deviceAt(cell)?.let { if (piping) it.blocksPipe else !it.pipeHub } == true) return false
        val terminal = workingDraft.branch(cell) ?: if (allowEmptyEndpoints) BeltTerminal.Free(cell) else return false
        startWire(terminal)
        return true
    }

    // 鼠标指向设备时，优先采用离指针最近的端口，再比较当前折向、长度和弯数。
    private fun routeToDevice(line: BeltStroke, sources: List<BeltTerminal>, device: BeltDevice, cell: BeltCell): BeltStroke? {
        val targets = device.sockets().filter { it.pipe == piping }
        val candidates = buildList {
            for (source in sources) {
                for (target in targets) {
                    if (source.portOrNull == target.port) continue
                    val sourceCell = when (source) {
                        is BeltTerminal.Port -> sockets.getValue(source.port).cell
                        is BeltTerminal.Belt -> source.cell
                        is BeltTerminal.Free -> source.cell
                    }
                    val sourceOutside = when (source) {
                        is BeltTerminal.Port -> sockets.getValue(source.port).outside
                        is BeltTerminal.Belt -> source.cell
                        is BeltTerminal.Free -> source.cell
                    }
                    val direct = sourceCell == target.outside && sourceOutside == target.cell
                    for (vertical in listOf(line.verticalFirst, !line.verticalFirst)) {
                        val candidate = line.copy(start = source, end = BeltTerminal.Port(target.port), verticalFirst = vertical)
                        if (!direct && line.corners.isEmpty()) {
                            val a = sourceOutside
                            val b = target.outside
                            val corner = if (vertical) BeltCell(a.x, b.y) else BeltCell(b.x, a.y)
                            val middle = listOf(a, corner, b)
                            if (devices.any { (if (piping) !it.singleCell else !it.junction && !it.pipeHub) && middle.intersects(it) }) continue
                        }
                        if (piping || workingDraft.connectionError(candidate, sockets) == null) add(candidate)
                    }
                }
            }
        }
        return candidates.minWithOrNull(compareBy(
            { sockets.getValue(checkNotNull(it.end?.portOrNull)).cell.distance(cell) },
            { it.verticalFirst != line.verticalFirst },
            {
                val from = when (val start = it.start) {
                    is BeltTerminal.Port -> sockets.getValue(start.port).outside
                    is BeltTerminal.Belt -> start.cell
                    is BeltTerminal.Free -> start.cell
                }
                from.distance(sockets.getValue(checkNotNull(it.end?.portOrNull)).outside)
            },
            { it.path(sockets).size },
        ))
    }

    fun route(point: Offset, hit: BeltSocket?, addCorner: Boolean, freehand: Boolean) {
        var line = stroke ?: return
        val cell = point.beltCell()
        val firstSocket = line.start.portOrNull?.let(sockets::getValue)
        if (!freehand) {
            val sources = if (fixedSource || line.corners.isNotEmpty() || firstSocket == null) listOf(line.start) else {
                sockets.values.filter { it.pipe == piping && it.port.moduleId == firstSocket.port.moduleId }
                    .map { BeltTerminal.Port(it.port) }
            }
            val device = deviceAt(cell)
            if (device != null && (if (piping) device.blocksPipe else !device.pipeHub) && device.sockets().none { it.cell == cell && it.pipe != piping }) {
                val candidate = routeToDevice(line, sources, device, cell)
                if (candidate != null) {
                    stroke = candidate
                    cursor = sockets.getValue(checkNotNull(candidate.end?.portOrNull)).outside
                    return
                }
            }
            val first = sources.minBy { source ->
                when (source) {
                    is BeltTerminal.Port -> sockets.getValue(source.port).outside.distance(cell)
                    is BeltTerminal.Belt -> source.cell.distance(cell)
                    is BeltTerminal.Free -> source.cell.distance(cell)
                }
            }
            line = line.copy(start = first)
        }
        val startCell = when (val start = line.start) {
            is BeltTerminal.Port -> sockets.getValue(start.port).cell
            is BeltTerminal.Belt -> start.cell
            is BeltTerminal.Free -> start.cell
        }
        val startOutside = when (val start = line.start) {
            is BeltTerminal.Port -> sockets.getValue(start.port).outside
            is BeltTerminal.Belt -> start.cell
            is BeltTerminal.Free -> start.cell
        }
        var target: BeltTerminal? = hit?.takeIf {
            it.pipe == piping && it.port != line.start.portOrNull && it.port in sockets && (it.cell == cell || it.outside == cell)
        }?.let { BeltTerminal.Port(it.port) }
        if (target == null && cell != startOutside && cell != startCell) target = workingDraft.branch(cell)
        if (freehand && addCorner) {
            val end = line.end?.portOrNull?.let { sockets[it] }
            if (end != null && deviceAt(cell)?.id == end.port.moduleId) return
            val goal = when (target) {
                is BeltTerminal.Port -> sockets.getValue(target.port).outside
                is BeltTerminal.Belt -> target.cell
                is BeltTerminal.Free -> target.cell
                null -> cell
            }
            val tail = line.corners.lastOrNull() ?: startOutside
            val vertical = abs(goal.y - tail.y) > abs(goal.x - tail.x)
            var at = tail
            var next = line.copy(end = null)
            while (at != goal) {
                val alongY = at.x == goal.x || vertical && at.y != goal.y
                val previous = at
                at += if (alongY) BeltCell(0, goal.y.compareTo(at.y)) else BeltCell(goal.x.compareTo(at.x), 0)
                val device = deviceAt(at)
                if (device != null && (if (piping) device.blocksPipe else !device.pipeHub)) {
                    val contact = device.sockets().firstOrNull {
                        it.pipe == piping && it.outside == previous && it.port != line.start.portOrNull
                    }
                    next = next.copy(end = contact?.let { BeltTerminal.Port(it.port) })
                    break
                }
                next = next.extend(at, line.start, sockets, true)
            }
            cursor = next.corners.lastOrNull() ?: startOutside
            stroke = if (next.end == null && cursor == goal) next.copy(end = target) else next
        } else {
            val goal = when (target) {
                is BeltTerminal.Port -> sockets.getValue(target.port).outside
                is BeltTerminal.Belt -> target.cell
                is BeltTerminal.Free -> target.cell
                null -> cell
            }
            cursor = goal
            fun obstructed(candidate: BeltStroke): Boolean {
                val path = candidate.path(sockets, goal)
                return devices.any { device ->
                    (if (piping) !device.singleCell else !device.junction && !device.pipeHub) && device.id != line.start.portOrNull?.moduleId &&
                        device.id != target?.portOrNull?.moduleId && path.intersects(device)
                }
            }
            val candidate = line.copy(end = target)
            val alternate = candidate.copy(verticalFirst = !candidate.verticalFirst)
            val routed = if (obstructed(candidate) && !obstructed(alternate)) alternate else candidate
            stroke = when {
                target == null && addCorner -> routed.extend(cell, line.start, sockets, false)
                else -> routed
            }
        }
    }

    private fun hitsAt(point: Offset): List<BeltHit> = buildList {
        val cell = point.beltCell()
        devices.asReversed().filter { it.contains(cell) }.forEach { add(BeltHit(device = it)) }
        if (cell in draft.belts) add(BeltHit(cell = cell))
        if (cell in draft.pipes) add(BeltHit(cell = cell, pipe = true))
    }

    private fun showCandidates(hits: List<BeltHit>, at: BeltCell, action: BeltCandidateAction) {
        candidates = hits
        candidateAnchor = at
        candidateAction = action
    }

    fun dismissCandidates() {
        candidates = emptyList()
        candidateAnchor = null
        candidateAction = BeltCandidateAction.Select
    }

    fun chooseCandidate(hit: BeltHit) {
        val action = candidateAction
        dismissCandidates()
        when (action) {
            BeltCandidateAction.Select -> select(hit)
            BeltCandidateAction.Move -> when {
                hit.device != null -> move(hit.device)
                hit.pipe -> movePipe(requireNotNull(hit.cell))
                hit.cell != null -> startGroupPreview(
                    emptyList(),
                    mapOf(hit.cell to checkNotNull(draft.belts[hit.cell])),
                    listOf(hit.cell),
                )
            }
        }
    }

    private fun movePipe(cell: BeltCell, pivot: BeltCell? = null) =
        startGroupPreview(emptyList(), emptyMap(), emptyList(), pivot, mapOf(cell to draft.pipes.getValue(cell)), listOf(cell))

    fun beginMoveAt(point: Offset, usePivot: Boolean): Boolean {
        val cell = point.beltCell()
        if (selecting) {
            val selectedHit = hitsAt(point).any { hit ->
                hit.device?.id?.let { it in selection } == true ||
                    hit.cell?.let { it in if (hit.pipe) selectedPipes else selectedBelts } == true
            }
            if (!selectedHit) return false
            moveSelection(point.beltCell().takeIf { usePivot })
            return true
        }
        val hits = hitsAt(point)
        if (hits.size > 1) showCandidates(hits, cell, BeltCandidateAction.Move)
        else when (val only = hits.singleOrNull()) {
            null -> return false
            else -> when {
                only.device != null -> move(only.device)
                only.pipe -> movePipe(requireNotNull(only.cell))
                only.cell != null -> startGroupPreview(
                    emptyList(),
                    mapOf(only.cell to checkNotNull(draft.belts[only.cell])),
                    listOf(only.cell),
                )
            }
        }
        return true
    }

    fun select(hit: BeltHit?) {
        dismissCandidates()
        if (selecting && hit != null) {
            hit.device?.let { selection = if (it.id in selection) selection - it.id else selection + it.id }
            hit.cell?.let { cell ->
                if (hit.pipe) {
                    val route = draft.pipeComponent(cell)
                    selectedPipes = if (route.all { it in selectedPipes }) selectedPipes - route else selectedPipes + route
                    return
                }
                val segment = draft.beltComponent(cell)
                selectedBelts = if (segment.all { it in selectedBelts }) selectedBelts - segment else selectedBelts + segment
            }
            return
        }
        if (selecting) return
        clearInspector()
        if (hit == selected && hit != null) {
            if (openInspectorOnSecondClick) configuring = true else selected = null
            return
        }
        selection = emptySet()
        selectedBelts = emptySet()
        selectedPipes = emptySet()
        configuring = false
        selected = hit
    }

    fun tap(point: Offset, hit: BeltSocket?, mouse: Boolean, repeat: Boolean, copyMoving: Boolean = false) {
        if (previewCenter != null) {
            if (mouse) {
                movePreview(point.beltCell())
                confirm(repeat, copyMoving)
            }
            return
        }
        if (wiring) {
            if (stroke == null) {
                if (hit != null) {
                    startWire(hit)
                    fixedSource = hit.outside == point.beltCell()
                } else startWireAt(point.beltCell())
            } else {
                route(point, hit, addCorner = true, freehand = false)
                if (mouse) confirm()
            }
            return
        }
        val hits = hitsAt(point)
        // 只有布线时允许吸附到口外一格，点选时该格属于实际放在那里的物件。
        val device = hits.singleOrNull()?.device
        if (!selecting && device != null) {
            val socket = device.sockets().filter { it.output && it.cell == point.beltCell() }
                .minByOrNull { (it.outside.point - point).getDistanceSquared() }
            if (socket != null && (!device.singleCell || (socket.outside.point - point).getDistance() < .8f)) {
                resetTools()
                selected = BeltHit(device = device)
                if (device.isCore) sourceIndex = socket.port.index else outlet = socket.port
                return
            }
        }
        if (hits.size > 1) showCandidates(hits, point.beltCell(), BeltCandidateAction.Select)
        else select(hits.singleOrNull())
    }
}

private data class WorldMapModule(
    val id: Long,
    val kind: ModuleKind,
    val name: String,
    val x: Int,
    val y: Int,
    val turns: Int,
    val configuration: WorldConfiguration?,
    val coreOwned: Boolean,
)

private data class WorldMapState(
    val modules: List<WorldMapModule>,
    val belts: List<WorldBelt>,
    val pipes: List<WorldBelt>,
    val corePlacement: WorldCorePlacement,
    val coreSources: List<WorldCoreSource>,
    val paused: Boolean,
)

private fun WorldSnapshot.mapState() = WorldMapState(
    modules = modules.map {
        WorldMapModule(it.id, it.kind, it.name, it.x, it.y, it.turns, it.configuration, it.coreOwned)
    },
    belts = belts,
    pipes = pipes,
    corePlacement = corePlacement,
    coreSources = coreSources,
    paused = paused,
)

@Composable
internal fun WorldBeltEditor(
    world: WorldSnapshot,
    commands: WorldCommands,
    bottom: androidx.compose.ui.unit.Dp,
    applyPatch: suspend (WorldPatch) -> WorldPatchResult,
) {
    val editor = rememberSaveable(saver = Saver<BeltEditorState, BeltSession>(
        save = { it.saved() }, restore = { BeltEditorState(it) },
    )) { BeltEditorState(BeltSession()) }
    var projectedMap by remember { mutableStateOf<WorldMapState?>(null) }
    editor.canUndo = world.canUndo
    editor.canRedo = world.canRedo

    fun execute(
        patch: WorldPatch,
        onSuccess: () -> Unit = {},
    ) {
        if (commands.busy) {
            Log.w(EDITOR_TAG, "世界补丁被忙碌状态拒绝")
            commands.report(IllegalStateException("世界正在处理上一项操作"))
            return
        }
        val before = world
        Log.i(EDITOR_TAG, "准备提交世界补丁 修订=${before.revision} 新增模块=${patch.addModules.size} " +
            "移除模块=${patch.removeModules.size} 新增传送带=${patch.addBelts.size} 核心出口=${patch.coreSources.size}")
        commands.run {
            Log.i(EDITOR_TAG, "调用世界补丁 修订=${before.revision}")
            val result = applyPatch(patch)
            Log.i(EDITOR_TAG, "世界补丁成功 修订=${result.snapshot.revision}")
            projectedMap = result.snapshot.mapState()
            editor.sync(result.snapshot)
            onSuccess()
        }
    }

    fun applyHistory(mode: WorldEditMode) {
        execute(WorldPatch(mode = mode)) { editor.resetTools() }
    }

    editor.submit = submit@{ intent ->
        when (intent) {
            BeltIntent.Undo -> applyHistory(WorldEditMode.UNDO)
            BeltIntent.Redo -> applyHistory(WorldEditMode.REDO)
            BeltIntent.RestoreDefault -> {
                // 手动恢复是一笔普通编辑。移除旧模块时会同时解除对应的核心出口引用。
                val replacement = WorldLayout.defaultLayout().placement().copy(
                    mode = WorldEditMode.EDIT,
                    removeModules = world.modules.map { it.id },
                    removePipes = world.pipes.map { it.cell },
                    removeBelts = world.belts.map { it.cell },
                )
                execute(replacement) { editor.resetTools() }
            }
            is BeltIntent.Configure -> execute(
                WorldPatch(configureModules = listOf(WorldModuleConfiguration(intent.moduleId, intent.configuration))),
            )
            is BeltIntent.AddPipe -> execute(WorldPatch(
                addModules = intent.plan.junctions.mapNotNull { (cell, kind) ->
                    kind?.let { WorldModuleAddition(it, cell.x, cell.y, 0) }
                },
                removeModules = editor.draft.devices.filter { it.pipeHub && it.center in intent.plan.junctions }.map { it.id },
                addPipes = intent.plan.belts.map { (cell, type) -> WorldBelt(cell.worldCell(), type) },
                removePipes = intent.plan.removeCells.map(BeltCell::worldCell),
            ))
            is BeltIntent.AddBelt -> {
                val changedCells = intent.plan.junctions.keys
                val replaced = editor.draft.devices.filter { it.junction && it.center in changedCells }
                execute(WorldPatch(
                    addModules = intent.plan.junctions.mapNotNull { (cell, kind) ->
                        kind?.let { WorldModuleAddition(it, cell.x, cell.y, 0) }
                    },
                    removeModules = replaced.map(BeltDevice::id),
                    addBelts = intent.plan.belts.map { (cell, type) -> WorldBelt(cell.worldCell(), type) },
                    removeBelts = intent.plan.removeCells.map(BeltCell::worldCell),
                ))
            }
            is BeltIntent.Place -> {
                val adding = intent.devices.filter { it.id < 0 || intent.copy }
                val moving = intent.devices.filterNot { it in adding }
                val placementDraft = editor.draft.copy(
                    belts = editor.draft.belts - intent.removeBelts.toSet(),
                )
                val insertion = intent.devices.singleOrNull()?.let(placementDraft::beltPlacement)
                val inserted = insertion as? BeltPlacement.Insert
                val insertedBelts = inserted?.paths.orEmpty()
                    .flatMap { it.types().entries }
                    .associate { it.toPair() }
                val moved = moving.filterNot { it.isCore }
                val core = moving.singleOrNull { it.isCore }
                val replacingModules = editor.draft.devices.filter { existing ->
                    existing.id !in intent.devices.map(BeltDevice::id) && existing.junction &&
                        (existing.center in intent.belts || intent.devices.any { it.junction && it.center == existing.center })
                }
                execute(WorldPatch(
                    addModules = adding.map {
                        WorldModuleAddition(
                            kind = checkNotNull(it.kind), x = it.center.x, y = it.center.y,
                            turns = if (it.junction || it.pipeHub) 0 else it.turns,
                            name = it.name, configuration = it.configuration,
                        )
                    },
                    moveModules = moved.map {
                        WorldModuleMove(it.id, it.center.x, it.center.y, if (it.junction || it.pipeHub) 0 else it.turns)
                    },
                    addPipes = intent.pipes.map { (cell, type) -> WorldBelt(cell.worldCell(), type) },
                    removePipes = (intent.removePipes + intent.devices.filter { it.pipeHub && it.center in editor.draft.pipes }
                        .map { it.center }).distinct().map(BeltCell::worldCell),
                    removeModules = replacingModules.map(BeltDevice::id),
                    corePlacement = core?.let { WorldCorePlacement(it.center.x, it.center.y, it.turns) },
                    addBelts = (intent.belts + insertedBelts).map { (cell, type) ->
                        WorldBelt(cell.worldCell(), type)
                    },
                    removeBelts = (intent.removeBelts + inserted?.removeCells.orEmpty())
                        .distinct().map(BeltCell::worldCell),
                ))
            }
            is BeltIntent.RemoveBelt -> execute(WorldPatch(removeBelts = listOf(intent.cell.worldCell())))
            is BeltIntent.RemoveBeltComponent -> execute(
                WorldPatch(removeBeltComponents = listOf(intent.cell.worldCell())),
            )
            is BeltIntent.Remove -> {
                execute(WorldPatch(
                    removePipes = intent.pipes.map(BeltCell::worldCell),
                    removeModules = intent.moduleIds.toList(),
                    removeBelts = intent.cells.map(BeltCell::worldCell),
                ))
            }
            is BeltIntent.ChooseSource -> {
                Log.i(EDITOR_TAG, "分派核心出口 槽位=${intent.index} 来源=${intent.value ?: "清除"}")
                val slots = world.coreSources.associate { it.slot to it.moduleId }
                val current = slots[intent.index]
                val reusable = intent.value?.let { value ->
                    world.modules.firstOrNull { module ->
                        module.coreOwned && module.coreSourceKey() == value
                    }?.id
                }
                if (intent.value == null && current == null ||
                    intent.value != null && reusable != null && reusable == current
                ) {
                    editor.select(null)
                    return@submit
                }
                val add = intent.value != null && reusable == null
                val additions = if (!add) emptyList() else listOf(
                    WorldModuleAddition(
                        kind = coreSourceKind(intent.value),
                        x = -6, y = intent.index * 3,
                        name = coreSourceName(intent.value),
                        coreOwned = true,
                    )
                )
                val targetRef = when {
                    intent.value == null -> null
                    reusable != null -> WorldModuleReference.Existing(reusable)
                    else -> WorldModuleReference.Added(0)
                }
                val oldUsedElsewhere = current != null && (slots.any { (slot, id) -> slot != intent.index && id == current } ||
                    world.modules.any { (it.configuration as? WorldConfiguration.Outlet)?.source == editor.draft.sources[intent.index] })
                val removeOld = current != null && current != reusable &&
                    world.modules.find { it.id == current }?.coreOwned == true && !oldUsedElsewhere
                execute(WorldPatch(
                    addModules = additions,
                    removeModules = if (removeOld) listOf(current) else emptyList(),
                    coreSources = listOf(WorldCoreSourceChange(intent.index, targetRef)),
                ), onSuccess = { editor.select(null) })
            }
        }
    }
    LaunchedEffect(world.revision) {
        val nextMap = world.mapState()
        if (nextMap != projectedMap) {
            editor.sync(world)
            projectedMap = nextMap
        }
    }
    BackHandler(enabled = editor.menu != null || editor.candidates.isNotEmpty() || editor.toolActive) {
        when {
            editor.menu != null -> editor.menu = null
            editor.candidates.isNotEmpty() -> editor.dismissCandidates()
            editor.configuring -> editor.configuring = false
            else -> editor.cancel()
        }
    }
    WorldPlannerWorkbench(editor, world, commands.busy, bottom) {
        execute(WorldPatch(paused = !world.paused))
    }
}
