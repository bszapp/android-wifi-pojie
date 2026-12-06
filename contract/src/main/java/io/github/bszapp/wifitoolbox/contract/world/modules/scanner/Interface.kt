package io.github.bszapp.wifitoolbox.contract.world.modules.scanner

import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModuleContract

object ScannerModule : WorldModuleContract {
    override val kind = ScannerKind
    override val recipes = listOf(ScannerRecipe)
    override val inputCount = Int.MAX_VALUE
    override val outputCount = Int.MAX_VALUE
    override val actions = setOf(ScannerScanAction)
}

val ScannerKind = ModuleKind("scanner", "扫描控制器")
val ScannerRecipe = WorldRecipe(
    "scanner.scan", ScannerKind, FlowType.MANAGED,
    maximum = Int.MAX_VALUE, output = FlowType.SCAN,
)
val ScannerScanAction = WorldAction("scanner.scan")
