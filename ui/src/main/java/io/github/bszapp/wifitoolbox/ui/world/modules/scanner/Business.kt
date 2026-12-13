package io.github.bszapp.wifitoolbox.ui.world.modules.scanner

import androidx.compose.runtime.Composable
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldModule
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerScanAction
import top.yukonga.miuix.kmp.basic.TextButton

@Composable
internal fun ScannerRouteActions(
    module: WorldModule,
    busy: Boolean,
    submit: (WorldAction, String, String) -> Unit,
) {
    TextButton(text = if (busy) "扫描中" else "扫描", enabled = !busy && module.recipe == ScannerRecipe,
        onClick = { submit(ScannerScanAction, "", "") })
}
