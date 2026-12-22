package io.github.bszapp.wifitoolbox.contract.world.modules.scanner

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.WorldFlowRequirement
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePort
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.standardNetworkModuleMap

object ScannerModule : WorldModuleContract {
    override val kind = ScannerKind
    override val recipes = listOf(ScannerRecipe)
    override val ports = listOf(ScannerInputPort, ScannerOutputPort)
    override val map = standardNetworkModuleMap("item_port_winder_1", ports)
    override val actions = setOf(ScannerScanAction)
}

val ScannerInputPort = WorldModulePort("managed", WorldModulePortDirection.INPUT)
val ScannerOutputPort = WorldModulePort("scan", WorldModulePortDirection.OUTPUT)

val ScannerKind = ModuleKind("scanner", "扫描控制器")
val ScannerRecipe = WorldRecipe(
    "scanner.scan", ScannerKind,
    requirements = listOf(WorldFlowRequirement(FlowType.MANAGED, maximum = Int.MAX_VALUE)),
    outputs = listOf(FlowType.SCAN),
)
val ScannerScanAction = WorldAction("scanner.scan")
