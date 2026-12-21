package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.parcelize.Parcelize
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.worldInternalPortGroups
import io.github.bszapp.wifitoolbox.contract.world.modules.leftPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.physicalPortIndex
import io.github.bszapp.wifitoolbox.contract.world.modules.physicalPortIndices
import io.github.bszapp.wifitoolbox.contract.world.modules.rightPorts

enum class FlowType(val label: String) {
    INTERFACE("网卡接口"),
    MANAGED("managed控制流"),
    MONITOR("monitor控制流"),
    SCAN("扫描控制流"),
    LOGIC("逻辑流"),
}

@Parcelize
data class ModuleKind(
    val id: String,
    val label: String,
    val panel: Boolean = false,
    val external: Boolean = false,
) : Parcelable

fun ModuleKind.leftPortCount(): Int = worldModuleContract(this).leftPorts.size

fun ModuleKind.rightPortCount(): Int = worldModuleContract(this).rightPorts.size

@Parcelize
data class WorldModule(
    val id: Long, val kind: ModuleKind, val name: String,
    val x: Int, val y: Int, val turns: Int = 0,
    val configuration: WorldConfiguration? = null,
    val coreOwned: Boolean = false,
    // 仅由对应模块向自己的面板报告。物理图和供需管理不读取这些展示值。
    val status: ModuleStatus = ModuleStatus.IDLE,
    val recipe: WorldRecipe? = null,
    val error: String? = null,
) : Parcelable

enum class WorldPortSide { LEFT, RIGHT }

@Parcelize
data class WorldPort(
    val moduleId: Long,
    val side: WorldPortSide,
    val index: Int,
) : Parcelable

@Parcelize
data class WorldCell(val x: Int, val y: Int) : Parcelable

@Parcelize
data class WorldBeltFlow(
    val id: Long,
    val type: FlowType,
    val name: String,
) : Parcelable

@Parcelize
enum class WorldBeltEdge : Parcelable {
    NORTH,
    EAST,
    SOUTH,
    WEST;

    val dx: Int get() = when (this) {
        EAST -> 1
        WEST -> -1
        else -> 0
    }

    val dy: Int get() = when (this) {
        SOUTH -> 1
        NORTH -> -1
        else -> 0
    }

    val mask: Int get() = 1 shl ordinal

    fun opposite(): WorldBeltEdge = entries[(ordinal + 2) and 3]

    fun rotated(turns: Int): WorldBeltEdge = entries[(ordinal + turns) and 3]

    companion object {
        fun fromDelta(dx: Int, dy: Int): WorldBeltEdge? = when {
            dx == 0 && dy == -1 -> NORTH
            dx == 1 && dy == 0 -> EAST
            dx == 0 && dy == 1 -> SOUTH
            dx == -1 && dy == 0 -> WEST
            else -> null
        }
    }
}

@Parcelize
data class WorldBeltType(
    val connections: Int,
) : Parcelable {
    constructor(first: WorldBeltEdge, second: WorldBeltEdge) : this(first.mask or second.mask)

    init {
        require((connections and 0b1111) == connections && Integer.bitCount(connections) == 2) {
            "传送带必须连接两个不同方向"
        }
    }

    val straight: Boolean get() =
        connections == (WorldBeltEdge.NORTH.mask or WorldBeltEdge.SOUTH.mask) ||
            connections == (WorldBeltEdge.EAST.mask or WorldBeltEdge.WEST.mask)

    fun connects(dx: Int, dy: Int): Boolean =
        WorldBeltEdge.fromDelta(dx, dy)?.let { connections and it.mask != 0 } == true

    fun rotated(turns: Int): WorldBeltType = WorldBeltType(
        WorldBeltEdge.entries.fold(0) { result, edge ->
            if (connections and edge.mask == 0) result else result or edge.rotated(turns).mask
        },
    )
}

@Parcelize
data class WorldBelt(
    val cell: WorldCell,
    val type: WorldBeltType,
) : Parcelable

@Parcelize
data class WorldBeltFlows(
    val cell: WorldCell,
    val flows: List<WorldBeltFlow>,
) : Parcelable

sealed interface WorldPhysicalEndpoint : Parcelable {
    @Parcelize
    data class Port(val port: WorldPort) : WorldPhysicalEndpoint

    @Parcelize
    data class Belt(val cell: WorldCell, val lane: Int = 0) : WorldPhysicalEndpoint
}

@Parcelize
data class WorldPhysicalConnection(
    val id: String,
    val first: WorldPhysicalEndpoint,
    val second: WorldPhysicalEndpoint,
) : Parcelable

data class WorldPotentialView(
    val id: String,
    val ports: List<WorldPort>,
    val types: List<FlowType>,
)

@Parcelize
data class WorldCorePlacement(
    val x: Int,
    val y: Int,
    val turns: Int,
) : Parcelable

@Parcelize
data class WorldSnapshot(
    val revision: Long,
    val modules: List<WorldModule>,
    val belts: List<WorldBelt>,
    val beltFlows: List<WorldBeltFlows>,
    val physicalConnections: List<WorldPhysicalConnection>,
    val corePlacement: WorldCorePlacement,
    val coreSources: List<WorldCoreSource> = emptyList(),
    val interfaces: List<String> = emptyList(),
    val paused: Boolean = false,
) : Parcelable {
    val errors: Map<Long, String> get() = modules.mapNotNull { module ->
        module.error?.let { module.id to it }
    }.toMap()

    /** 供只读界面按电位取得标准端口集合；真实拓扑由逐格传送带和物理连接组成。 */
    val connections: List<WorldPotentialView> get() {
        val adjacent = linkedMapOf<WorldPhysicalEndpoint, MutableSet<WorldPhysicalEndpoint>>()
        fun link(first: WorldPhysicalEndpoint, second: WorldPhysicalEndpoint) {
            adjacent.getOrPut(first) { linkedSetOf() }.add(second)
            adjacent.getOrPut(second) { linkedSetOf() }.add(first)
        }
        physicalConnections.forEach { link(it.first, it.second) }
        modules.forEach { module ->
            val contract = worldModuleContract(module.kind)
            val portsById = buildMap {
                contract.leftPorts.forEachIndexed { index, port ->
                    put(port.id, WorldPhysicalEndpoint.Port(WorldPort(
                        module.id, WorldPortSide.LEFT, contract.physicalPortIndex(index),
                    )))
                }
                contract.rightPorts.forEachIndexed { index, port ->
                    put(port.id, WorldPhysicalEndpoint.Port(WorldPort(
                        module.id, WorldPortSide.RIGHT, contract.physicalPortIndex(index),
                    )))
                }
            }
            contract.leftPorts.indices.forEach { logicalIndex ->
                val endpoints = contract.physicalPortIndices(logicalIndex).map { index ->
                    WorldPhysicalEndpoint.Port(WorldPort(module.id, WorldPortSide.LEFT, index))
                }
                endpoints.drop(1).forEach { link(endpoints.first(), it) }
            }
            contract.rightPorts.indices.forEach { logicalIndex ->
                val endpoints = contract.physicalPortIndices(logicalIndex).map { index ->
                    WorldPhysicalEndpoint.Port(WorldPort(module.id, WorldPortSide.RIGHT, index))
                }
                endpoints.drop(1).forEach { link(endpoints.first(), it) }
            }
            for (group in worldInternalPortGroups(contract)) {
                val endpoints = group.mapNotNull(portsById::get)
                endpoints.firstOrNull()?.let { first -> endpoints.drop(1).forEach { link(first, it) } }
            }
        }
        val flowTypes = beltFlows.associate { item -> item.cell to item.flows.map { it.type }.distinct() }
        val unvisited = adjacent.keys.toMutableSet()
        return buildList {
            for (start in adjacent.keys) {
                if (!unvisited.remove(start)) continue
                val pending = ArrayDeque<WorldPhysicalEndpoint>().apply { add(start) }
                val component = linkedSetOf<WorldPhysicalEndpoint>()
                while (pending.isNotEmpty()) {
                    val endpoint = pending.removeFirst()
                    component.add(endpoint)
                    adjacent[endpoint].orEmpty().forEach { neighbor ->
                        if (unvisited.remove(neighbor)) pending.add(neighbor)
                    }
                }
                val ports = component.filterIsInstance<WorldPhysicalEndpoint.Port>().map { it.port }
                val beltEndpoints = component.filterIsInstance<WorldPhysicalEndpoint.Belt>()
                    .sortedWith(compareBy({ it.cell.x }, { it.cell.y }, WorldPhysicalEndpoint.Belt::lane))
                val beltCells = beltEndpoints.map { it.cell }.distinct()
                add(WorldPotentialView(
                    id = beltEndpoints.joinToString("|") { "${it.cell.x},${it.cell.y}:${it.lane}" }
                        .ifEmpty { ports.joinToString("|") },
                    ports = ports,
                    types = beltCells.flatMap { flowTypes[it].orEmpty() }.distinct().sorted(),
                ))
            }
        }
    }
}

@Parcelize
data class WorldModuleAddition(
    val kind: ModuleKind,
    val x: Int,
    val y: Int,
    val turns: Int = 0,
    val name: String = kind.label,
    val configuration: WorldConfiguration? = null,
    val coreOwned: Boolean = false,
) : Parcelable

@Parcelize
data class WorldModuleMove(val moduleId: Long, val x: Int, val y: Int, val turns: Int) : Parcelable

@Parcelize
data class WorldModuleConfiguration(
    val moduleId: Long,
    val configuration: WorldConfiguration,
) : Parcelable

sealed interface WorldModuleReference : Parcelable {
    @Parcelize
    data class Existing(val moduleId: Long) : WorldModuleReference

    @Parcelize
    data class Added(val index: Int) : WorldModuleReference
}

@Parcelize
data class WorldCoreSource(val slot: Int, val moduleId: Long) : Parcelable

@Parcelize
data class WorldCoreSourceChange(
    val slot: Int,
    val module: WorldModuleReference?,
) : Parcelable

@Parcelize
data class WorldPatch(
    val addModules: List<WorldModuleAddition> = emptyList(),
    val removeModules: List<Long> = emptyList(),
    val moveModules: List<WorldModuleMove> = emptyList(),
    val configureModules: List<WorldModuleConfiguration> = emptyList(),
    val addBelts: List<WorldBelt> = emptyList(),
    val removeBelts: List<WorldCell> = emptyList(),
    val removeBeltComponents: List<WorldCell> = emptyList(),
    val corePlacement: WorldCorePlacement? = null,
    val coreSources: List<WorldCoreSourceChange> = emptyList(),
    val paused: Boolean? = null,
) : Parcelable

@Parcelize
data class WorldPatchResult(
    val addedModuleIds: List<Long>,
    val snapshot: WorldSnapshot,
) : Parcelable

data class WorldModuleChange(
    val moduleId: Long,
    val revision: Long,
)

@Parcelize
data class WorldAction(val id: String) : Parcelable

interface IWorldController {
    val snapshot: StateFlow<WorldSnapshot?>
    val moduleChanges: SharedFlow<WorldModuleChange>
    suspend fun patch(patch: WorldPatch): WorldPatchResult
    suspend fun transact(
        moduleId: Long,
        request: Parcelable,
        attachment: ParcelFileDescriptor? = null,
    ): ParcelFileDescriptor
    suspend fun action(moduleId: Long, action: WorldAction, argument: String = "", value: String = "")
}
