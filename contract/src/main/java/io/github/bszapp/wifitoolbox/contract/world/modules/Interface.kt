package io.github.bszapp.wifitoolbox.contract.world.modules

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldPortSide
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkModule
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureModule
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionModule
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModule
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditModule
import io.github.bszapp.wifitoolbox.contract.settings.SettingItem
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

enum class WorldModulePortDirection { INPUT, OUTPUT, LINE }

@Parcelize
data class WorldModulePort(
    val id: String,
    val direction: WorldModulePortDirection,
    val side: WorldPortSide = if (direction == WorldModulePortDirection.OUTPUT) WorldPortSide.RIGHT else WorldPortSide.LEFT,
) : Parcelable

interface WorldModuleContract {
    val kind: ModuleKind
    val recipes: List<WorldRecipe>
    val ports: List<WorldModulePort>
    val actions: Set<WorldAction>
    val defaultConfiguration: WorldConfiguration? get() = null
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

/** 普通网络设备的一个逻辑端口在地图上展开为三个等价物理端口。 */
const val NETWORK_DEVICE_PORT_MULTIPLIER = 3

fun WorldModuleContract.physicalPortMultiplier(): Int =
    if (this is BuiltinContract) 1 else NETWORK_DEVICE_PORT_MULTIPLIER

fun WorldModuleContract.physicalPortIndex(logicalIndex: Int, copy: Int = 0): Int =
    logicalIndex * physicalPortMultiplier() + copy

fun WorldModuleContract.physicalPortIndices(logicalIndex: Int): IntRange =
    physicalPortIndex(logicalIndex)..physicalPortIndex(logicalIndex, physicalPortMultiplier() - 1)

val worldModuleContracts: List<WorldModuleContract> = listOf(
    AndroidNetworkModule,
    NetworkInterfaceModule,
    CardManagerModule,
    ScannerModule,
    ConnectionModule,
    SecurityAuditModule,
    CaptureModule,
    JunctionModule,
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
