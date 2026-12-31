package io.github.bszapp.wifitoolbox.contract.world.modules

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldBeltEdge
import io.github.bszapp.wifitoolbox.contract.world.WorldPortSide
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkModule
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureModule
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionModule
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModule
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditModule
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorModule
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorModule
import io.github.bszapp.wifitoolbox.contract.settings.SettingItem
import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import org.json.JSONObject

enum class WorldModulePortDirection { INPUT, OUTPUT, LINE }

@Parcelize
data class WorldModulePort(
    val id: String,
    val direction: WorldModulePortDirection,
    val side: WorldPortSide = if (direction == WorldModulePortDirection.OUTPUT) WorldPortSide.RIGHT else WorldPortSide.LEFT,
    val pipe: Boolean = false,
) : Parcelable

/** 地图上的一个物理插口。它通过所在的[WorldModuleMap.ports]条目映射到一个逻辑端口。 */
data class WorldModuleMapSocket(
    val x: Int,
    val y: Int,
    val outward: WorldBeltEdge,
    val flexible: Boolean = false,
    val label: String? = null,
)

/** 模块自己公布给世界和编辑器的地图外观及物理插口声明。 */
data class WorldModuleMap(
    val sprite: String,
    val ports: Map<String, List<WorldModuleMapSocket>>,
    val internalPortGroups: List<List<String>> = emptyList(),
    val fixedRotation: Boolean = false,
    val inlineValve: Boolean = false,
    val width: Int = 1 + 2 * (ports.values.flatten().maxOfOrNull { kotlin.math.abs(it.x) } ?: 0),
    val height: Int = 1 + 2 * (ports.values.flatten().maxOfOrNull { kotlin.math.abs(it.y) } ?: 0),
) {
    val singleCell = width == 1 && height == 1
}

data class WorldMappedSocket(
    val port: WorldModulePort,
    val index: Int,
    val socket: WorldModuleMapSocket,
)

interface WorldModuleContract {
    val kind: ModuleKind
    val recipes: List<WorldRecipe>
    val ports: List<WorldModulePort>
    val map: WorldModuleMap
    val actions: Set<WorldAction>
    val defaultConfiguration: WorldConfiguration? get() = null
    fun encodeConfiguration(configuration: WorldConfiguration): JSONObject? = null
    fun decodeConfiguration(json: JSONObject): WorldConfiguration? = null
    fun settings(): List<SettingItem> = emptyList()
}

val WorldModuleContract.inputPorts: List<WorldModulePort>
    get() = ports.filter { it.direction == WorldModulePortDirection.INPUT }

val WorldModuleContract.outputPorts: List<WorldModulePort>
    get() = ports.filter { it.direction == WorldModulePortDirection.OUTPUT }

val WorldModuleContract.leftPorts: List<WorldModulePort>
    get() = ports.filter { it.side == WorldPortSide.LEFT }

val WorldModuleContract.rightPorts: List<WorldModulePort>
    get() = ports.filter { it.side == WorldPortSide.RIGHT }

fun WorldModuleContract.mappedSockets(side: WorldPortSide? = null): List<WorldMappedSocket> {
    val result = mutableListOf<WorldMappedSocket>()
    val sideIndices = mutableMapOf(WorldPortSide.LEFT to 0, WorldPortSide.RIGHT to 0)
    ports.forEach { port ->
        val sockets = map.ports.getValue(port.id)
        sockets.forEach { socket ->
            val index = sideIndices.getValue(port.side)
            sideIndices[port.side] = index + 1
            if (side == null || side == port.side) result += WorldMappedSocket(port, index, socket)
        }
    }
    return result
}

fun WorldModuleContract.physicalPortIndex(portId: String): Int =
    mappedSockets().first { it.port.id == portId }.index

fun WorldModuleContract.physicalPortIndices(portId: String): List<Int> =
    mappedSockets().filter { it.port.id == portId }.map(WorldMappedSocket::index)

val worldModuleContracts: List<WorldModuleContract> = listOf(
    AndroidNetworkModule,
    AndroidControlModule, NetworkAccessModule, NetworkConverterModule,
    NetworkInterfaceModule,
    CardManagerModule,
    ScannerModule,
    ConnectionModule,
    SecurityAuditModule,
    CaptureModule,
    JunctionModule,
    PipeJunctionModule,
    PipeBridgeModule,
    HotspotModule,
    WarehouseSource, WarehouseSegment, WarehouseOutlet,
    LogisticsBridgeModule,
    FilterModule,
    OneWayValveModule,
    ControlValveModule,
    LogicGeneratorModule,
    LogicCalculatorModule,
)

val worldModuleKinds: List<ModuleKind> = worldModuleContracts.map(WorldModuleContract::kind)
val worldRecipes: List<WorldRecipe> = worldModuleContracts.flatMap(WorldModuleContract::recipes)
val worldActions: List<WorldAction> = worldModuleContracts.flatMap { it.actions }.distinctBy(WorldAction::id)

private val validateWorldModuleContracts = run {
    require(worldModuleKinds.distinctBy(ModuleKind::id).size == worldModuleKinds.size) { "模块ID重复" }
    require(worldRecipes.distinctBy(WorldRecipe::id).size == worldRecipes.size) { "配方ID重复" }
    require(worldActions.distinctBy(WorldAction::id).size == worldActions.size) { "操作ID重复" }
    worldModuleContracts.forEach { contract ->
        require(contract.ports.distinctBy(WorldModulePort::id).size == contract.ports.size) {
            "模块端口ID重复：${contract.kind.id}"
        }
        require(contract.map.ports.keys == contract.ports.mapTo(linkedSetOf(), WorldModulePort::id)) {
            "模块地图插口与逻辑端口不一致：${contract.kind.id}"
        }
        require(contract.map.ports.values.all { it.isNotEmpty() }) {
            "模块逻辑端口没有地图插口：${contract.kind.id}"
        }
        require(contract.map.internalPortGroups.flatten().all { id -> id in contract.map.ports }) {
            "模块内部连通组引用了未知端口：${contract.kind.id}"
        }
    }
    true
}

fun worldModuleContract(kind: ModuleKind): WorldModuleContract =
    worldModuleContracts.single { it.kind == kind }

fun worldModuleSettings(): List<SettingItem> = worldModuleContracts.flatMap(WorldModuleContract::settings)

fun worldModuleKindIndex(kind: ModuleKind): Int =
    worldModuleKinds.indexOf(kind).also { require(it >= 0) { "未注册的模块类型：${kind.id}" } }

fun worldModuleKindAt(index: Int): ModuleKind =
    worldModuleKinds.getOrNull(index) ?: error("无效的模块类型")

fun worldActionIndex(action: WorldAction): Int =
    worldActions.indexOf(action).also { require(it >= 0) { "未注册的模块操作：${action.id}" } }

fun worldActionAt(index: Int): WorldAction =
    worldActions.getOrNull(index) ?: error("未知的模块操作")
