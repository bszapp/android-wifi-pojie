package io.github.bszapp.wifitoolbox.contract.world.modules

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkModule
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureModule
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionModule
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceModule
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditModule
import io.github.bszapp.wifitoolbox.contract.settings.SettingItem
import io.github.bszapp.wifitoolbox.contract.world.WorldSplitterKind
import io.github.bszapp.wifitoolbox.contract.world.WorldSplitterRecipes

interface WorldModuleContract {
    val kind: ModuleKind
    val recipes: List<WorldRecipe>
    val inputCount: Int
    val outputCount: Int
    val actions: Set<WorldAction>
    fun settings(): List<SettingItem> = emptyList()
}

val worldModuleContracts: List<WorldModuleContract> = listOf(
    AndroidNetworkModule,
    NetworkInterfaceModule,
    CardManagerModule,
    ScannerModule,
    ConnectionModule,
    SecurityAuditModule,
    CaptureModule,
)

val worldModuleKinds: List<ModuleKind> = worldModuleContracts.map(WorldModuleContract::kind).toMutableList().apply {
    add(3, WorldSplitterKind)
}
val worldRecipes: List<WorldRecipe> = worldModuleContracts.flatMap(WorldModuleContract::recipes) + WorldSplitterRecipes
val worldActions: List<WorldAction> = worldModuleContracts.flatMap { it.actions }.distinctBy(WorldAction::id)

private val validateWorldModuleContracts = run {
    require(worldModuleKinds.distinctBy(ModuleKind::id).size == worldModuleKinds.size) { "模块ID重复" }
    require(worldRecipes.distinctBy(WorldRecipe::id).size == worldRecipes.size) { "配方ID重复" }
    require(worldActions.distinctBy(WorldAction::id).size == worldActions.size) { "操作ID重复" }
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
