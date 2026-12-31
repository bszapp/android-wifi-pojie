package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.parcelize.Parcelize
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.leftPorts
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.rightPorts

enum class FlowType(val label: String) {
    INTERFACE("网卡接口"),
    MANAGED("managed控制流"),
    MONITOR("monitor控制流"),
    SCAN("扫描控制流"),
    LOGIC("逻辑流"),
    NETWORK("网络流"),
    ANDROID_CONTROL("Android网络控制接口"),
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
    val interfaceInputs: List<String> = emptyList(),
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
    val owner: WorldPort,
    val demandCount: Int,
    val supplyCount: Int,
    val copiedFrom: Long? = null,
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

/** 每个插口都保留地图坐标。logical归模块所有，external是实际参与地图接线的端点。 */
@Parcelize
data class WorldSocketView(
    val mapPort: WorldPort,
    val logical: WorldPort,
    val external: WorldPort,
    val portId: String,
    val direction: WorldModulePortDirection,
    val cell: WorldCell,
    val outward: WorldBeltEdge,
    val pipe: Boolean = false,
) : Parcelable

/** 手动阀沿用模块身份，自动阀关联到唯一的地图口。两侧始终分开参与电位计算。 */
@Parcelize
data class WorldValveView(
    val id: Long,
    val input: WorldPort,
    val output: WorldPort,
    val mapPort: WorldPort?,
    val limit: Int?,
) : Parcelable

/** 下标按所属电位的ports、belts、pipes依次排列。没有记录的分段计数为零。 */
@Parcelize
data class WorldPathLoad(
    val index: Int, val flowId: Long, val demands: Int, val supplies: Int,
) : Parcelable

@Parcelize
data class WorldPotentialView(
    val id: String,
    val ports: List<WorldPort>,
    val belts: List<WorldCell>,
    val flows: List<WorldBeltFlow>,
    val pipes: List<WorldCell> = emptyList(),
    val loads: List<WorldPathLoad> = emptyList(),
) : Parcelable {
    val types get() = flows.map { it.type }.distinct().sorted()
}

@Parcelize
data class WorldCorePlacement(
    val x: Int,
    val y: Int,
    val turns: Int,
) : Parcelable {
    /** 编辑器和物理图共用核心的六个出口及上下两排输入口。 */
    fun sockets(): List<WorldSocketView> = buildList {
        fun socket(side: WorldPortSide, index: Int, dx: Int, dy: Int, edge: WorldBeltEdge) {
            val port = WorldPort(0, side, index)
            val output = side == WorldPortSide.RIGHT
            val cell = when (turns and 3) {
                1 -> WorldCell(x - dy, y + dx)
                2 -> WorldCell(x - dx, y - dy)
                3 -> WorldCell(x + dy, y - dx)
                else -> WorldCell(x + dx, y + dy)
            }
            add(WorldSocketView(port, port, port, (if (output) "P" else "I") + (index + 1),
                if (output) WorldModulePortDirection.OUTPUT else WorldModulePortDirection.INPUT,
                cell, edge.rotated(turns)))
        }
        for (side in 0..1) {
            val sign = 2 * side - 1
            repeat(3) { row ->
                socket(WorldPortSide.RIGHT, side * 3 + row, sign * 4, 3 * (row - 1),
                    if (side == 0) WorldBeltEdge.WEST else WorldBeltEdge.EAST)
            }
            repeat(7) { column ->
                socket(WorldPortSide.LEFT, side * 7 + column, column - 3, sign * 4,
                    if (side == 0) WorldBeltEdge.NORTH else WorldBeltEdge.SOUTH)
            }
        }
    }
}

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
    val sockets: List<WorldSocketView> = emptyList(),
    val valves: List<WorldValveView> = emptyList(),
    val connections: List<WorldPotentialView> = emptyList(),
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val pipes: List<WorldBelt> = emptyList(),
) : Parcelable {
    val errors: Map<Long, String> get() = modules.mapNotNull { module ->
        module.error?.let { module.id to it }
    }.toMap()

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

enum class WorldEditMode { EDIT, UNDO, REDO, RESTORE }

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
    val mode: WorldEditMode = WorldEditMode.EDIT,
    val addPipes: List<WorldBelt> = emptyList(),
    val removePipes: List<WorldCell> = emptyList(),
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
