package io.github.bszapp.wifitoolbox.ui.world

import android.os.Parcelable
import androidx.compose.ui.geometry.Offset
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldBeltType
import io.github.bszapp.wifitoolbox.contract.world.WorldBeltEdge
import io.github.bszapp.wifitoolbox.contract.world.WorldCell
import io.github.bszapp.wifitoolbox.contract.world.WorldBeltFlow
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.WorldPortSide
import io.github.bszapp.wifitoolbox.contract.world.leftPortCount
import io.github.bszapp.wifitoolbox.contract.world.modules.isLogisticsJunction
import io.github.bszapp.wifitoolbox.contract.world.modules.FilterModule
import io.github.bszapp.wifitoolbox.contract.world.modules.OneWayValveModule
import io.github.bszapp.wifitoolbox.contract.world.modules.physicalPortMultiplier
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.rightPortCount
import kotlinx.parcelize.Parcelize
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

@Parcelize
internal data class BeltCell(val x: Int, val y: Int) : Parcelable {
    val point get() = Offset(x.toFloat(), y.toFloat())
    fun distance(other: BeltCell) = abs(x - other.x) + abs(y - other.y)
    operator fun plus(other: BeltCell) = BeltCell(x + other.x, y + other.y)
    operator fun minus(other: BeltCell) = BeltCell(x - other.x, y - other.y)
    fun toward(other: BeltCell): BeltCell {
        val delta = other - this
        return if (abs(delta.x) >= abs(delta.y)) BeltCell(delta.x.compareTo(0), 0)
        else BeltCell(0, delta.y.compareTo(0))
    }
    fun rotated(turns: Int) = when (turns and 3) {
        1 -> BeltCell(-y, x)
        2 -> BeltCell(-x, -y)
        3 -> BeltCell(y, -x)
        else -> this
    }

    fun edgeTo(other: BeltCell): WorldBeltEdge? =
        WorldBeltEdge.fromDelta(other.x - x, other.y - y)

    fun moved(edge: WorldBeltEdge) = BeltCell(x + edge.dx, y + edge.dy)
}

internal fun BeltCell.worldCell() = WorldCell(x, y)
internal fun WorldCell.beltCell() = BeltCell(x, y)

internal fun Offset.beltCell() = BeltCell(x.roundToInt(), y.roundToInt())

internal data class BeltSocket(
    val port: WorldPort,
    val cell: BeltCell,
    val outward: BeltCell,
    val flexible: Boolean,
) {
    val outside get() = cell + outward
    val output get() = port.side == WorldPortSide.RIGHT
}

@Parcelize
internal data class BeltDevice(
    val id: Long,
    val kind: ModuleKind?,
    val center: BeltCell,
    val turns: Int = 0,
    val configuration: WorldConfiguration? = kind?.let { worldModuleContract(it).defaultConfiguration },
    val name: String = kind?.label ?: "协议核心",
) : Parcelable {
    val isCore get() = kind == null
    val junction get() = kind?.let { worldModuleContract(it).isLogisticsJunction() } == true
    private val compact get() = kind?.let(::worldModuleContract).let {
        it == FilterModule || it == OneWayValveModule
    }
    val label get() = name
    private val multiplier get() = kind?.let(::worldModuleContract)?.physicalPortMultiplier() ?: 1
    private val inputs get() = (kind?.leftPortCount() ?: 14) * multiplier
    private val outputs get() = (kind?.rightPortCount() ?: 6) * multiplier
    val halfWidth get() = when {
        isCore -> 4
        junction || compact -> 0
        else -> max(1, max(inputs, outputs) / 2)
    }
    val halfHeight get() = when {
        isCore -> 4
        junction || compact -> 0
        else -> 1
    }
    val radiusX get() = if (turns % 2 == 0) halfWidth else halfHeight
    val radiusY get() = if (turns % 2 == 0) halfHeight else halfWidth

    fun contains(cell: BeltCell): Boolean = abs(center.x - cell.x) <= radiusX &&
        abs(center.y - cell.y) <= radiusY

    fun overlaps(other: BeltDevice): Boolean = id != other.id &&
        abs(center.x - other.center.x) <= radiusX + other.radiusX &&
        abs(center.y - other.center.y) <= radiusY + other.radiusY

    fun nearestSocket(cell: BeltCell) = sockets().minByOrNull { it.outside.distance(cell) }

    fun sockets(): List<BeltSocket> = buildList {
        val socketTurns = if (junction) 0 else turns
        fun socket(side: WorldPortSide, index: Int, local: BeltCell, normal: BeltCell) {
            add(BeltSocket(
                WorldPort(id, side, index),
                center + local.rotated(socketTurns),
                normal.rotated(socketTurns),
                junction,
            ))
        }
        if (isCore) {
            for (side in 0..1) {
                val sign = 2 * side - 1
                repeat(3) { row ->
                    socket(WorldPortSide.RIGHT, side * 3 + row, BeltCell(sign * 4, 3 * (row - 1)), BeltCell(sign, 0))
                }
                repeat(7) { column ->
                    socket(WorldPortSide.LEFT, side * 7 + column, BeltCell(column - 3, sign * 4), BeltCell(0, sign))
                }
            }
        } else if (junction) {
            val origin = BeltCell(0, 0)
            socket(WorldPortSide.LEFT, 0, origin, BeltCell(-1, 0))
            socket(WorldPortSide.LEFT, 1, origin, BeltCell(0, -1))
            socket(WorldPortSide.RIGHT, 0, origin, BeltCell(1, 0))
            socket(WorldPortSide.RIGHT, 1, origin, BeltCell(0, 1))
        } else if (compact) {
            val origin = BeltCell(0, 0)
            socket(WorldPortSide.LEFT, 0, origin, BeltCell(0, -1))
            socket(WorldPortSide.RIGHT, 0, origin, BeltCell(0, 1))
        } else {
            fun column(index: Int, count: Int) = if (count == 1) 0 else -halfWidth + index * 2 * halfWidth / (count - 1)
            repeat(inputs) { index -> socket(WorldPortSide.LEFT, index, BeltCell(column(index, inputs), -1), BeltCell(0, -1)) }
            repeat(outputs) { index -> socket(WorldPortSide.RIGHT, index, BeltCell(column(index, outputs), 1), BeltCell(0, 1)) }
        }
    }
}

internal sealed interface BeltTerminal : Parcelable {
    @Parcelize
    data class Port(val port: WorldPort) : BeltTerminal

    @Parcelize
    data class Belt(val cell: BeltCell) : BeltTerminal

    @Parcelize
    data class Free(val cell: BeltCell) : BeltTerminal
}

internal val BeltTerminal.portOrNull get() = (this as? BeltTerminal.Port)?.port

@Parcelize
internal data class BeltStroke(
    val start: BeltTerminal,
    val corners: List<BeltCell> = emptyList(),
    val end: BeltTerminal? = null,
    val verticalFirst: Boolean = true,
) : Parcelable {
    private fun terminalCell(value: BeltTerminal, sockets: Map<WorldPort, BeltSocket>, outside: Boolean): BeltCell = when (value) {
        is BeltTerminal.Port -> sockets.getValue(value.port).let { if (outside) it.outside else it.cell }
        is BeltTerminal.Belt -> value.cell
        is BeltTerminal.Free -> value.cell
    }

    fun extend(cell: BeltCell, first: BeltTerminal, sockets: Map<WorldPort, BeltSocket>, freehand: Boolean): BeltStroke {
        val tail = corners.lastOrNull() ?: terminalCell(first, sockets, true)
        if (cell == tail) return copy(end = null)
        val points = corners.toMutableList()
        if (freehand) {
            var at = tail
            val vertical = abs(cell.y - tail.y) > abs(cell.x - tail.x)
            while (at != cell) {
                val alongY = at.x == cell.x || vertical && at.y != cell.y
                at += if (alongY) BeltCell(0, cell.y.compareTo(at.y)) else BeltCell(cell.x.compareTo(at.x), 0)
            val previous = points.getOrNull(points.lastIndex - 1) ?: terminalCell(first, sockets, true)
                if (at == previous && points.isNotEmpty()) points.removeAt(points.lastIndex) else points.add(at)
            }
        } else {
            points.bendTo(tail, cell, verticalFirst)
            points.appendCorner(cell)
        }
        return copy(corners = points, end = null)
    }

    fun path(sockets: Map<WorldPort, BeltSocket>, cursor: BeltCell? = null): List<BeltCell> {
        val firstOutside = terminalCell(start, sockets, true)
        val destinationOutside = end?.let { terminalCell(it, sockets, true) }
        return buildList {
            add(firstOutside)
            for (point in corners) {
                bendTo(last(), point, verticalFirst)
                appendCorner(point)
            }
            val target = destinationOutside ?: cursor
            if (target != null) {
                bendTo(last(), target, verticalFirst)
                appendCorner(target)
            }
        }
    }
}

private fun MutableList<BeltCell>.bendTo(from: BeltCell, to: BeltCell, vertical: Boolean) {
    if (from.x != to.x && from.y != to.y) {
        appendCorner(if (vertical) BeltCell(from.x, to.y) else BeltCell(to.x, from.y))
    }
}

private fun MutableList<BeltCell>.appendCorner(point: BeltCell) {
    if (lastOrNull() == point) return
    if (size >= 2) {
        val a = this[lastIndex - 1]
        val b = last()
        if ((a.x == b.x && b.x == point.x) || (a.y == b.y && b.y == point.y)) removeAt(lastIndex)
    }
    if (lastOrNull() != point) add(point)
}

internal fun List<BeltCell>.distanceTo(point: Offset): Float = zipWithNext { a, b ->
    val x = point.x.coerceIn(min(a.x, b.x).toFloat(), max(a.x, b.x).toFloat())
    val y = point.y.coerceIn(min(a.y, b.y).toFloat(), max(a.y, b.y).toFloat())
    (point - Offset(x, y)).getDistance()
}.minOrNull() ?: Float.MAX_VALUE

internal fun List<BeltCell>.intersects(device: BeltDevice): Boolean = (1..lastIndex).any { i ->
    val a = this[i - 1]
    val b = this[i]
    val center = device.center
    center.x in (min(a.x, b.x) - device.radiusX)..(max(a.x, b.x) + device.radiusX) &&
        center.y in (min(a.y, b.y) - device.radiusY)..(max(a.y, b.y) + device.radiusY)
}

@Parcelize
internal data class BeltDraft(
    val devices: List<BeltDevice> = listOf(BeltDevice(0L, null, BeltCell(0, 0))),
    val belts: Map<BeltCell, WorldBeltType> = emptyMap(),
    val beltFlows: Map<BeltCell, List<WorldBeltFlow>> = emptyMap(),
    val sources: Map<Int, String> = emptyMap(),
) : Parcelable {
    fun beltComponent(seed: BeltCell): Set<BeltCell> {
        if (seed !in belts) return emptySet()
        val result = linkedSetOf<BeltCell>()
        val pending = ArrayDeque<BeltCell>().apply { add(seed) }
        val steps = listOf(BeltCell(0, -1), BeltCell(1, 0), BeltCell(0, 1), BeltCell(-1, 0))
        result.add(seed)
        while (pending.isNotEmpty()) {
            val cell = pending.removeFirst()
            val type = belts.getValue(cell)
            for (step in steps) {
                val next = cell + step
                val nextType = belts[next] ?: continue
                if (type.connects(step.x, step.y) && nextType.connects(-step.x, -step.y) && result.add(next)) {
                    pending.addLast(next)
                }
            }
        }
        return result
    }

    fun withDevice(device: BeltDevice): BeltDraft {
        return if (devices.none { it.id == device.id }) copy(devices = devices + device)
        else copy(devices = devices.map { if (it.id == device.id) device else it })
    }

    fun remove(ids: Set<Long>, cells: Set<BeltCell>) = copy(
        devices = devices.filterNot { it.id in ids },
        belts = belts - cells,
        beltFlows = beltFlows - cells,
    )

    fun branch(cell: BeltCell): BeltTerminal.Belt? {
        if (devices.any { it.contains(cell) }) return null
        if (cell !in belts) return null
        return BeltTerminal.Belt(cell)
    }

    fun connectionError(
        stroke: BeltStroke,
        sockets: Map<WorldPort, BeltSocket>,
        cursor: BeltCell? = null,
    ): String? {
        val first = stroke.start.portOrNull?.let(sockets::getValue)
        val lastTerminal = stroke.end
        val last = lastTerminal?.portOrNull?.let(sockets::getValue)
        if (lastTerminal != null && stroke.start == lastTerminal) return "请选择另一个端点"
        val path = stroke.path(sockets, cursor)
        if (devices.any {
                !it.junction && it.id != first?.port?.moduleId && it.id != last?.port?.moduleId && path.intersects(it)
            }) {
            return "传送带与设备重叠"
        }
        return null
    }
}

