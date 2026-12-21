package io.github.bszapp.wifitoolbox.ui.world

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.modules.*

@Composable
internal fun rememberPlannerImage(path: String): ImageBitmap {
    val assets = LocalContext.current.assets
    return remember(assets, path) {
        assets.open("industrial-planner/$path").use { stream ->
            requireNotNull(BitmapFactory.decodeStream(stream)).asImageBitmap()
        }
    }
}

// 蓝图本体、设备头像与放置列表沿用原仓库的同名资源。
private val deviceSprites = listOf(
    "item_port_storager_1", "item_port_furnance_1", "item_port_dismantler_1", "item_port_winder_1",
    "item_port_mix_pool_1", "item_port_tools_asm_mc_1", "item_port_liquid_purifier_1",
)

internal fun plannerSprite(kind: ModuleKind?): String = when (kind) {
    null -> "item_port_sp_hub_1"
    JunctionModule.kind -> "item_log_splitter"
    LogisticsBridgeModule.kind -> "item_log_connector"
    FilterModule.kind, OneWayValveModule.kind -> "item_log_admission"
    ControlValveModule.kind -> "item_port_cmpt_mc_1"
    LogicGeneratorModule.kind -> "item_port_magic_spawner_1"
    LogicCalculatorModule.kind -> "item_port_magic_balancer_1"
    else -> deviceSprites[worldModuleKinds.indexOf(kind).mod(deviceSprites.size)]
}

// WorkbenchIcon所使用的Lucide、MDI与Material Symbols路径。许可随资源提供。
private val iconPaths = mapOf(
    "drafting-compass" to "m12.99 6.74l1.93 3.44M19.136 12a10 10 0 0 1-14.271 0M21 21l-2.16-3.84M3 21l8.02-14.26 M10 5a2 2 0 1 0 4 0a2 2 0 1 0 -4 0",
    "square" to "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2Z",
    "package-2" to "M12 3v6m4.76-6a2 2 0 0 1 1.8 1.1l2.23 4.479a2 2 0 0 1 .21.891V19a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V9.472a2 2 0 0 1 .211-.894L5.45 4.1A2 2 0 0 1 7.24 3zM3.054 9.013h17.893",
    "mouse-pointer-2" to "M13.97 15.76a3 3 0 0 1 1.8-1.8l5.71-2.08a1 1 0 0 0-.1-1.8l-17-7a1 1 0 0 0-1.3 1.3l7 17a1 1 0 0 0 1.86-.04z",
    "history" to "M3 12a9 9 0 1 0 9-9a9.75 9.75 0 0 0-6.74 2.74L3 8 M3 3v5h5m4-1v5l4 2",
    "building-2" to "M10 12h4m-4-4h4m0 13v-3a2 2 0 0 0-4 0v3 M6 10H4a2 2 0 0 0-2 2v7a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2V9a2 2 0 0 0-2-2h-2 M6 21V5a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v16",
    "rotate-ccw" to "M3 12a9 9 0 1 0 9-9a9.75 9.75 0 0 0-6.74 2.74L3 8 M3 3v5h5",
    "move" to "M12 2v20m3-3l-3 3l-3-3M19 9l3 3l-3 3M2 12h20M5 9l-3 3l3 3M9 5l3-3l3 3",
    "trash-2" to "M10 11v6m4-6v6m5-11v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6M3 6h18M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2",
    "check" to "M20 6L9 17l-5-5",
    "x" to "M18 6L6 18M6 6l12 12",
    "undo-2" to "M9 14L4 9l5-5 M4 9h10.5a5.5 5.5 0 0 1 5.5 5.5a5.5 5.5 0 0 1-5.5 5.5H11",
    "redo-2" to "m15 14l5-5l-5-5 M20 9H9.5A5.5 5.5 0 0 0 4 14.5A5.5 5.5 0 0 0 9.5 20H13",
    "repeat-2" to "m2 9l3-3l3 3 M13 18H7a2 2 0 0 1-2-2V6m17 9l-3 3l-3-3 M11 6h6a2 2 0 0 1 2 2v10",
    "chevron-down" to "m6 9l6 6l6-6",
    "chevron-right" to "m9 18l6-6l-6-6",
    "copy" to "M10 8h10a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2h-10a2 2 0 0 1 -2 -2v-10a2 2 0 0 1 2 -2Z M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2",
    "grid-2x2" to "M12 3v18m-9-9h18 M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2Z",
    "settings" to "M9.671 4.136a2.34 2.34 0 0 1 4.659 0a2.34 2.34 0 0 0 3.319 1.915a2.34 2.34 0 0 1 2.33 4.033a2.34 2.34 0 0 0 0 3.831a2.34 2.34 0 0 1-2.33 4.033a2.34 2.34 0 0 0-3.319 1.915a2.34 2.34 0 0 1-4.659 0a2.34 2.34 0 0 0-3.32-1.915a2.34 2.34 0 0 1-2.33-4.033a2.34 2.34 0 0 0 0-3.831A2.34 2.34 0 0 1 6.35 6.051a2.34 2.34 0 0 0 3.319-1.915 M9 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0",
    "external-link" to "M15 3h6v6 M10 14L21 3 M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6",
    "maximize" to "M8 3H5a2 2 0 0 0-2 2v3m18 0V5a2 2 0 0 0-2-2h-3M3 16v3a2 2 0 0 0 2 2h3m8 0h3a2 2 0 0 0 2-2v-3",
    "minimize" to "M8 3v3a2 2 0 0 1-2 2H3m18 0h-3a2 2 0 0 1-2-2V3M3 16h3a2 2 0 0 1 2 2v3m8 0v-3a2 2 0 0 1 2-2h3",
    "panel-left-open" to "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2Z M9 3v18m5-12l3 3l-3 3",
    "panel-left-close" to "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2Z M9 3v18m7-6l-3-3l3-3",
    "selection" to "M2 4a2 2 0 0 1 2-2h3v2H4v3H2zm20 0v3h-2V4h-3V2h3a2 2 0 0 1 2 2m-2 16v-3h2v3a2 2 0 0 1-2 2h-3v-2zM2 20v-3h2v3h3v2H4a2 2 0 0 1-2-2m8-18h4v2h-4zm0 18h4v2h-4zm10-10h2v4h-2zM2 10h2v4H2z",
    "pause-rounded" to "M16 19q-.825 0-1.412-.587T14 17V7q0-.825.588-1.412T16 5t1.413.588T18 7v10q0 .825-.587 1.413T16 19m-8 0q-.825 0-1.412-.587T6 17V7q0-.825.588-1.412T8 5t1.413.588T10 7v10q0 .825-.587 1.413T8 19",
    "play-arrow-rounded" to "M8 17.175V6.825q0-.425.3-.713t.7-.287q.125 0 .263.037t.262.113l8.15 5.175q.225.15.338.375t.112.475t-.112.475t-.338.375l-8.15 5.175q-.125.075-.262.113T9 18.175q-.4 0-.7-.288t-.3-.712",
)

@Composable
internal fun PlannerIcon(name: String, size: Dp = 20.dp, color: Color = Color(0xff334155)) {
    val icon = remember(name) { PathParser().parsePathString(iconPaths.getValue(name)).toPath() }
    val filled = name == "selection" || name.endsWith("-rounded")
    Canvas(Modifier.size(size)) {
        scale(this.size.width / 24f, pivot = Offset.Zero) {
            drawPath(icon, color, style = if (filled) Fill else Stroke(2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
