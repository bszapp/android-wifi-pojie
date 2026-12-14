package io.github.bszapp.wifitoolbox.ui.world

import android.os.Parcelable
import androidx.compose.ui.geometry.Offset
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldEdit
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.WorldPortSide
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.leftPortCount
import io.github.bszapp.wifitoolbox.contract.world.modules.SplitterModule
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkKind
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind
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
}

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
) : Parcelable {
    val isCore get() = kind == null
    val splitter get() = kind == SplitterModule.kind
    val label get() = kind?.label ?: "协议核心"
    private val inputs get() = kind?.leftPortCount() ?: 14
    private val outputs get() = kind?.rightPortCount() ?: 6
    val halfWidth get() = when {
        isCore -> 4
        splitter -> 0
        else -> max(1, max(inputs, outputs) / 2)
    }
    val halfHeight get() = when {
        isCore -> 4
        splitter -> 0
        else -> 1
    }
    val radiusX get() = if (turns % 2 == 0) halfWidth else halfHeight
    val radiusY get() = if (turns % 2 == 0) halfHeight else halfWidth

    fun contains(cell: BeltCell): Boolean = abs(center.x - cell.x) <= radiusX &&
        abs(center.y - cell.y) <= radiusY

    fun overlaps(other: BeltDevice): Boolean = id != other.id &&
        abs(center.x - other.center.x) <= radiusX + other.radiusX &&
        abs(center.y - other.center.y) <= radiusY + other.radiusY

    fun nearestOutput(cell: BeltCell) = sockets().filter { it.output || it.flexible }
        .minByOrNull { it.outside.distance(cell) }

    fun sockets(): List<BeltSocket> = buildList {
        fun socket(side: WorldPortSide, index: Int, local: BeltCell, normal: BeltCell) {
            add(BeltSocket(WorldPort(id, side, index), center + local.rotated(turns), normal.rotated(turns), splitter))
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
        } else if (splitter) {
            val origin = BeltCell(0, 0)
            socket(WorldPortSide.LEFT, 0, origin, BeltCell(-1, 0))
            socket(WorldPortSide.LEFT, 1, origin, BeltCell(0, -1))
            socket(WorldPortSide.RIGHT, 0, origin, BeltCell(1, 0))
            socket(WorldPortSide.RIGHT, 1, origin, BeltCell(0, 1))
        } else {
            fun column(index: Int, count: Int) = if (count == 1) 0 else -halfWidth + index * 2 * halfWidth / (count - 1)
            repeat(inputs) { index -> socket(WorldPortSide.LEFT, index, BeltCell(column(index, inputs), -1), BeltCell(0, -1)) }
            repeat(outputs) { index -> socket(WorldPortSide.RIGHT, index, BeltCell(column(index, outputs), 1), BeltCell(0, 1)) }
        }
    }
}

/** 草稿保存局部端口身份和用户画出的拐点。移动设备时重新接合两端。 */
@Parcelize
internal data class BeltStroke(
    val start: WorldPort,
    val corners: List<BeltCell> = emptyList(),
    val end: WorldPort? = null,
    val verticalFirst: Boolean = false,
) : Parcelable {
    fun extend(cell: BeltCell, first: BeltSocket, freehand: Boolean): BeltStroke {
        val tail = corners.lastOrNull() ?: first.outside
        if (cell == tail) return copy(end = null)
        val points = corners.toMutableList()
        if (freehand) {
            var at = tail
            val vertical = abs(cell.y - tail.y) > abs(cell.x - tail.x)
            while (at != cell) {
                val alongY = at.x == cell.x || vertical && at.y != cell.y
                at += if (alongY) BeltCell(0, cell.y.compareTo(at.y)) else BeltCell(cell.x.compareTo(at.x), 0)
                val previous = points.getOrNull(points.lastIndex - 1) ?: first.outside
                if (at == previous && points.isNotEmpty()) points.removeAt(points.lastIndex) else points.add(at)
            }
        } else {
            points.bendTo(tail, cell, verticalFirst)
            points.appendCorner(cell)
        }
        return copy(corners = points, end = null)
    }

    fun path(sockets: Map<WorldPort, BeltSocket>, cursor: BeltCell? = null): List<BeltCell> {
        val first = sockets.getValue(start)
        val destination = end?.let(sockets::getValue)
        if (corners.isEmpty() && destination?.cell == first.outside && destination.outside == first.cell) {
            return listOf(first.cell, destination.cell)
        }
        return buildList {
            add(first.cell)
            add(first.outside)
            for (point in corners) {
                bendTo(last(), point, verticalFirst)
                appendCorner(point)
            }
            val target = destination?.outside ?: cursor
            if (target != null) {
                bendTo(last(), target, verticalFirst)
                appendCorner(target)
            }
            if (destination != null) appendCorner(destination.cell)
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
    val belts: List<BeltStroke> = emptyList(),
    // 未分配的出口没有键，空字符串代表系统WiFi管理。
    val sources: Map<Int, String> = emptyMap(),
    val nextId: Long = 1L,
) : Parcelable {
    fun withDevice(device: BeltDevice): BeltDraft {
        if (device.id == nextId) return copy(devices = devices + device, nextId = nextId + 1)
        return copy(devices = devices.map { if (it.id == device.id) device else it })
    }

    fun remove(ids: Set<Long>, indices: Set<Int>) = copy(
        devices = devices.filterNot { it.id in ids },
        belts = belts.filterIndexed { index, belt ->
            index !in indices && belt.start.moduleId !in ids && belt.end?.moduleId !in ids
        },
    )

    // 主带中间格变为分汇流器。返回临时草稿和支路的可用端口，确认前不修改原带。
    fun branch(cell: BeltCell, toward: BeltCell, paths: List<List<BeltCell>>): Pair<BeltDraft, BeltSocket>? {
        if (devices.any { it.contains(cell) }) return null
        val index = paths.indexOfFirst { it.distanceTo(cell.point) == 0f }
        if (index < 0) return null
        val path = paths[index]
        val segment = (1..path.lastIndex).first { i ->
            val a = path[i - 1]
            val b = path[i]
            cell.x in min(a.x, b.x)..max(a.x, b.x) && cell.y in min(a.y, b.y)..max(a.y, b.y)
        }
        val before = path.take(segment)
        val after = path.drop(if (path[segment] == cell) segment + 1 else segment)
        if (before.isEmpty() || after.isEmpty()) return null
        val splitter = BeltDevice(nextId, SplitterModule.kind, cell)
        val sockets = splitter.sockets()
        fun socket(target: BeltCell) = sockets.first { it.outward == cell.toward(target) }
        val inPort = socket(before.last())
        val outPort = socket(after.first())
        val branchPort = sockets.filter { it != inPort && it != outPort }.minByOrNull {
            (it.outside.point - toward.point).getDistanceSquared()
        } ?: return null
        val line = belts[index]
        val left = line.copy(end = inPort.port, corners = before.drop(1))
        val right = line.copy(start = outPort.port, corners = after.dropLast(1))
        val lines = belts.toMutableList()
        lines[index] = left
        lines.add(right)
        return withDevice(splitter).copy(belts = lines) to branchPort
    }

    fun connectionError(stroke: BeltStroke, sockets: Map<WorldPort, BeltSocket>): String? {
        val first = sockets.getValue(stroke.start)
        val last = stroke.end?.let(sockets::getValue) ?: return "请选择另一端的端口"
        if (first.port == last.port) return "请选择另一个端口"
        if (!first.flexible && !last.flexible && first.output == last.output) return "请连接入口与出口"
        if (belts.any { (it.start == first.port && it.end == last.port) || (it.start == last.port && it.end == first.port) }) {
            return "这两个端口已连接"
        }
        val path = stroke.path(sockets)
        if (devices.any { it.id != first.port.moduleId && it.id != last.port.moduleId && path.intersects(it) }) {
            return "传送带与设备重叠"
        }
        return null
    }

    /** 仅提交设备和无向端点。协议核心的入口及传送带中间格只存在于画布。 */
    fun insert(world: WorldSnapshot): WorldEdit.Insert {
        val modules = mutableListOf<WorldEdit.AddModule>()
        val indices = mutableMapOf<Long, Long>()
        val sourceIndices = mutableMapOf<String, Long>()
        val core = devices.single { it.isCore }
        val originX = (world.modules.maxOfOrNull { it.x } ?: -240) + 240
        val minX = devices.minOf { it.center.x } - if (sources.isEmpty()) 0 else 5
        val minY = devices.minOf { it.center.y }
        fun add(
            kind: ModuleKind,
            cell: BeltCell,
            name: String = kind.label,
            configuration: WorldConfiguration? = null,
        ): Long {
            val x = originX + (cell.x - minX) * 52
            var y = (cell.y - minY) * 52
            val height = 96 + max(kind.leftPortCount(), kind.rightPortCount()) * 34
            for (existing in modules.sortedBy { it.y }) {
                if (abs(existing.x - x) >= 216) continue
                val bottom = existing.y + 96 + max(existing.kind.leftPortCount(), existing.kind.rightPortCount()) * 34
                if (y < bottom && y + height > existing.y) y = bottom
            }
            modules.add(WorldEdit.AddModule(kind, x, y, name, configuration))
            return modules.lastIndex.toLong()
        }
        for ((index, source) in sources.toSortedMap()) {
            sourceIndices.getOrPut(source) {
                val cell = BeltCell(core.center.x - 5, core.center.y + index * 3)
                if (source.isEmpty()) add(AndroidNetworkKind, cell)
                else {
                    require(source in world.interfaces) { "网卡${source}已离线，请重新选择出口" }
                    add(NetworkInterfaceKind, cell, source)
                }
            }
        }
        for (device in devices.sortedBy { it.center.y }) {
            val kind = device.kind ?: continue
            indices[device.id] = add(kind, device.center, configuration = device.configuration)
        }
        fun convert(port: WorldPort): WorldPort {
            if (port.moduleId != core.id) return port.copy(moduleId = indices.getValue(port.moduleId))
            val source = requireNotNull(sources[port.index]) { "请先配置协议核心出口${port.index + 1}" }
            return WorldPort(sourceIndices.getValue(source), WorldPortSide.RIGHT, 0)
        }
        val connections = belts.mapNotNull { belt ->
            val ports = listOf(belt.start, checkNotNull(belt.end))
            if (ports.any { it.moduleId == core.id && it.side == WorldPortSide.LEFT }) null
            else ports.map(::convert)
        }.distinctBy { it.toSet() }
        require(modules.isNotEmpty()) { "请先建造设备或配置协议核心出口" }
        return WorldEdit.Insert(modules, connections)
    }
}
