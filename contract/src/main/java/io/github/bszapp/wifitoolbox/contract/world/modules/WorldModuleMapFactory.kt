package io.github.bszapp.wifitoolbox.contract.world.modules

import io.github.bszapp.wifitoolbox.contract.world.WorldBeltEdge
import io.github.bszapp.wifitoolbox.contract.world.WorldPortSide
import kotlin.math.max

/** 普通网络设备的标准外观。每个逻辑端口在所在边展开成三个等价地图插口。 */
fun standardNetworkModuleMap(
    sprite: String,
    ports: List<WorldModulePort>,
): WorldModuleMap = standardModuleMap(sprite, ports, copiesPerPort = 3)

fun standardModuleMap(
    sprite: String,
    ports: List<WorldModulePort>,
    copiesPerPort: Int = 1,
): WorldModuleMap {
    require(copiesPerPort > 0)
    val counts = WorldPortSide.entries.associateWith { side ->
        ports.count { it.side == side } * copiesPerPort
    }
    val halfWidth = max(1, counts.values.maxOrNull()?.div(2) ?: 1)
    val seen = mutableMapOf(WorldPortSide.LEFT to 0, WorldPortSide.RIGHT to 0)
    fun column(index: Int, count: Int): Int =
        if (count == 1) 0 else -halfWidth + index * 2 * halfWidth / (count - 1)
    val mapped = linkedMapOf<String, List<WorldModuleMapSocket>>()
    ports.forEach { port ->
        mapped[port.id] = List(copiesPerPort) {
            val index = seen.getValue(port.side)
            seen[port.side] = index + 1
            val left = port.side == WorldPortSide.LEFT
            WorldModuleMapSocket(
                x = column(index, counts.getValue(port.side)),
                y = if (left) -1 else 1,
                outward = if (left) WorldBeltEdge.NORTH else WorldBeltEdge.SOUTH,
            )
        }
    }
    return WorldModuleMap(sprite, mapped)
}
