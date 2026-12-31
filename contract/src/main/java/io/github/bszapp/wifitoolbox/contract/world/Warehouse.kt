package io.github.bszapp.wifitoolbox.contract.world

import io.github.bszapp.wifitoolbox.contract.world.modules.*

/** 两端均含在占格内。偶数边的几何中心在锚点左上半格，随锚点一起旋转。 */
data class WorldBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun contains(x: Int, y: Int) = x in left..right && y in top..bottom
    fun overlaps(b: WorldBounds) = left <= b.right && right >= b.left && top <= b.bottom && bottom >= b.top
    fun touches(b: WorldBounds, side: WorldBeltEdge): Boolean = when (side) {
        WorldBeltEdge.NORTH -> top == b.bottom + 1 && left <= b.right && right >= b.left
        WorldBeltEdge.SOUTH -> bottom + 1 == b.top && left <= b.right && right >= b.left
        WorldBeltEdge.WEST -> left == b.right + 1 && top <= b.bottom && bottom >= b.top
        WorldBeltEdge.EAST -> right + 1 == b.left && top <= b.bottom && bottom >= b.top
    }
}

fun WorldModuleMap.bounds(x: Int, y: Int, turns: Int): WorldBounds {
    var a = -width / 2
    var b = -height / 2
    var c = a + width - 1
    var d = b + height - 1
    repeat(if (fixedRotation) 0 else turns and 3) {
        val oldA = a
        val oldC = c
        a = -d
        c = -b
        b = oldA
        d = oldC
    }
    return WorldBounds(x+a, y+b, x+c, y+d)
}

data class WarehousePart(val id: Long, val kind: ModuleKind, val box: WorldBounds, val turns: Int) {
    fun attachedTo(other: WarehousePart) = other.kind != WarehouseOutlet.kind &&
        box.touches(other.box, WorldBeltEdge.NORTH.rotated(turns))
}

/** 先从全部源桩沿基段扩散，再判定取货口，取货口不会充当中继。 */
fun connectedWarehouse(parts: List<WarehousePart>): Set<Long> {
    if (parts.isEmpty()) return emptySet()
    val pending = ArrayDeque(parts.filter { it.kind == WarehouseSource.kind })
    val segments = parts.filter { it.kind == WarehouseSegment.kind }.toMutableList()
    val active = mutableSetOf<Long>()
    while (pending.isNotEmpty()) {
        val current = pending.removeFirst()
        active += current.id
        val iter = segments.iterator()
        while (iter.hasNext()) {
            val segment = iter.next()
            if (WorldBeltEdge.entries.any { current.box.touches(segment.box, it) }) {
                pending.add(segment)
                iter.remove()
            }
        }
    }
    for (part in parts) if (part.kind == WarehouseOutlet.kind &&
        parts.any { it.id in active && part.attachedTo(it) }) active += part.id
    return active
}
