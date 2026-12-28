package io.github.bszapp.wifitoolbox.ui.world

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.settings.WorldBlueprint
import io.github.bszapp.wifitoolbox.contract.settings.WorldLayout
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.WorldCorePlacement
import io.github.bszapp.wifitoolbox.ui.theme.LocalSettingsManager
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField

@Composable
internal fun WorldBlueprintLibrary(editor: BeltEditorState, insets: PaddingValues) {
    val settings = LocalSettingsManager.current.settings.worldBlueprints
    val entries by settings.value.collectAsState()
    val p = plannerPaint()
    val creating = editor.menu == PlannerMenu.SaveBlueprint
    val scroll = rememberLazyListState()
    var viewing by remember { mutableStateOf<WorldBlueprint?>(null) }
    viewing?.let { entry ->
        BlueprintMap(entry, insets, close = { viewing = null }, place = { editor.placeCopy(entry.layout) })
        return
    }
    var editing by remember { mutableStateOf<Int?>(null) }
    val selected = remember(creating) { if (creating) editor.selectedLayout() else null }
    val existing = editing?.let(entries::getOrNull)
    fun back() {
        if (editing != null) editing = null else editor.menu = null
    }
    BackHandler(enabled = editing != null) { back() }
    Box(Modifier.fillMaxSize().background(p.board).padding(insets), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 680.dp).fillMaxSize().padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.panel(p)) { ToolIcon("back", "返回", onClick = ::back) }
                Caption(when {
                    creating -> "保存蓝图"
                    existing != null -> "编辑蓝图"
                    else -> "蓝图管理"
                }, Modifier.weight(1f), 20, bold = true)
                if (!creating && existing == null) {
                    Caption("共${entries.size}张", size = 13, color = p.muted)
                }
            }
            val layout = selected ?: existing?.layout
            when {
                layout != null -> key(editing, creating) {
                    BlueprintForm(layout, existing, ::back) { item ->
                        val index = editing
                        settings.set(if (index == null) listOf(item) + entries else entries.toMutableList().apply {
                            this[index] = item
                        })
                        editing = null
                        editor.menu = PlannerMenu.Blueprint
                    }
                }
                creating -> Caption("请选择协议核心以外的设备或传送带")
                else -> LazyColumn(Modifier.fillMaxWidth().weight(1f), state = scroll, contentPadding = PaddingValues(vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (editor.canDuplicate) item {
                        TextButton(text = "保存当前选择", modifier = Modifier.fillMaxWidth(),
                            onClick = { editor.menu = PlannerMenu.SaveBlueprint })
                    }
                    if (entries.isEmpty()) item {
                        Column(Modifier.fillMaxWidth().panel(p).padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            PlannerIcon("package-2", 38.dp, p.accent)
                            Caption("还没有蓝图", bold = true, size = 17)
                            Caption("在地图上选中设备或传送带，点击保存蓝图。", size = 13,
                                lines = 3, color = p.muted, center = true)
                            if (!editor.canDuplicate) TextButton(text = "去批量选择", onClick = {
                                editor.menu = null
                                if (!editor.selecting) editor.toggleMarquee()
                            })
                        }
                    }
                    itemsIndexed(entries) { index, entry ->
                        Column(Modifier.fillMaxWidth().panel(p, 20.dp, 2.dp).padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth().clickable(onClickLabel = "查看蓝图") { viewing = entry },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                BlueprintPreview(entry.layout, Modifier.size(96.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Caption(entry.name, size = 17, bold = true, lines = 2)
                                    Caption(entry.layout.summary(), size = 12, color = p.accent, lines = 2)
                                    if (entry.description.isNotBlank()) Caption(entry.description, size = 13,
                                        color = p.muted, lines = 3)
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                TextButton(text = "查看", onClick = { viewing = entry }, modifier = Modifier.weight(1f))
                                TextButton(text = "编辑", onClick = { editing = index }, modifier = Modifier.weight(1f))
                                TextButton(text = "放置", modifier = Modifier.weight(1f),
                                    colors = ButtonDefaults.textButtonColorsPrimary(),
                                    onClick = { editor.placeCopy(entry.layout) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BlueprintForm(layout: WorldLayout, existing: WorldBlueprint?, cancel: () -> Unit, save: (WorldBlueprint) -> Unit) {
    val p = plannerPaint()
    var name by rememberSaveable { mutableStateOf(existing?.name.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(existing?.description.orEmpty()) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.fillMaxWidth().panel(p).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BlueprintPreview(layout, Modifier.fillMaxWidth().height(132.dp))
            Caption(layout.summary(), size = 13, color = p.accent, bold = true)
            if (layout.modules.isNotEmpty()) Caption(remember(layout) {
                layout.modules.groupingBy { it.kind.label }.eachCount().entries.joinToString("，") { "${it.key}x${it.value}" }
            }, size = 13, lines = 5, color = p.muted)
            TextField(value = name, onValueChange = { name = it }, label = "蓝图名称", singleLine = true,
                modifier = Modifier.fillMaxWidth())
            TextField(value = description, onValueChange = { description = it }, label = "说明", minLines = 2,
                maxLines = 5, modifier = Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(text = "取消", modifier = Modifier.weight(1f), onClick = cancel)
            TextButton(text = "保存", modifier = Modifier.weight(1f), enabled = name.isNotBlank(),
                colors = ButtonDefaults.textButtonColorsPrimary(),
                onClick = { save(WorldBlueprint(name.trim(), description.trim(), layout)) })
        }
    }
}

private fun WorldLayout.summary() = "${modules.size}台设备，${belts.size}节传送带"

@Composable
private fun BlueprintPreview(layout: WorldLayout, modifier: Modifier) {
    val p = plannerPaint()
    val measurer = rememberTextMeasurer()
    val signals = remember {
        PlannerSignals(WorldSnapshot(0L, emptyList(), emptyList(), emptyList(), emptyList(), WorldCorePlacement(0, 0, 0)))
    }
    val draft = remember(layout) { layout.blueprintDraft() }
    val bounds = remember(draft) { draft.blueprintBounds() }
    Canvas(modifier.background(p.board, RoundedCornerShape(14.dp)).padding(10.dp)) {
        val (low, high) = bounds
        val cell = minOf(size.width / (high.x - low.x + 1), size.height / (high.y - low.y + 1), 46.dp.toPx())
        val origin = center - (low.point + high.point) * (cell / 2f)
        if (cell <= 0f) return@Canvas
        for (belt in layout.belts) {
            drawTrack(origin + belt.cell.beltCell().point * cell, cell, belt.type, Signal.Idle, p)
        }
        for (device in draft.devices) {
            drawMapDevice(device, origin + device.center.point * cell, cell, 0, p, signals, measurer,
                name = null, caption = null, status = null, icons = true, hints = false)
        }
    }
}

private fun WorldLayout.blueprintDraft() = BeltDraft(
    devices = modules.mapIndexed { i, m ->
        BeltDevice(i.toLong() + 1, m.kind, BeltCell(m.x, m.y), m.turns, m.configuration, m.name)
    },
    belts = belts.associate { it.cell.beltCell() to it.type },
)

private fun BeltDraft.blueprintBounds(): Pair<BeltCell, BeltCell> {
    val points = devices.flatMap { device ->
        val radius = BeltCell(device.radiusX, device.radiusY)
        listOf(device.center - radius, device.center + radius)
    } + belts.keys
    return BeltCell(points.minOf { it.x }, points.minOf { it.y }) to BeltCell(points.maxOf { it.x }, points.maxOf { it.y })
}

@Composable
private fun BlueprintMap(entry: WorldBlueprint, insets: PaddingValues, close: () -> Unit, place: () -> Unit) {
    val p = plannerPaint()
    val draft = remember(entry) { entry.layout.blueprintDraft() }
    val (low, high) = remember(draft) { draft.blueprintBounds() }
    val emptyWorld = remember {
        WorldSnapshot(0L, emptyList(), emptyList(), emptyList(), emptyList(), WorldCorePlacement(0, 0, 0))
    }
    val direction = LocalLayoutDirection.current
    BoxWithConstraints(Modifier.fillMaxSize().background(p.board)) {
        val size = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val area = with(LocalDensity.current) {
            Rect(insets.calculateLeftPadding(direction).toPx(), (insets.calculateTopPadding() + 64.dp).toPx(),
                size.width - insets.calculateRightPadding(direction).toPx(),
                size.height - (insets.calculateBottomPadding() + 72.dp).toPx())
        }
        val unit = with(LocalDensity.current) { plannerCellSize.toPx() }
        fun fit(yaw: Float): BeltCamera {
            val sideways = (yaw / 90f).roundToInt() % 2 != 0
            val width = high.x - low.x + 1
            val height = high.y - low.y + 1
            val zoom = minOf(area.width / (if (sideways) height else width),
                area.height / (if (sideways) width else height)) * .9f / unit
            return BeltCamera(zoom = zoom.coerceIn(.001f, 4f), yaw = yaw).centered((low.point + high.point) / 2f)
        }
        val editor = remember(draft, area, unit) { BeltEditorState(BeltSession(camera = fit(0f)), draft) }
        fun back() {
            if (editor.selected != null) editor.select(null) else close()
        }
        BackHandler { back() }
        val target = editor.yawTarget
        LaunchedEffect(editor, target) {
            if (target == null) return@LaunchedEffect
            animate(editor.camera.yaw, target, animationSpec = tween(220)) { angle, _ ->
                if (editor.yawTarget == target) editor.camera = editor.camera.copy(yaw = angle)
            }
            if (editor.yawTarget == target) {
                editor.camera = editor.camera.copy(yaw = target % 360f)
                editor.yawTarget = null
            }
        }
        val camera = editor.camera
        val view = remember(editor, camera, size) {
            PlannerScene3D(camera, size, unit * camera.zoom, area,
                minimumZoom = minOf(.5f, fit(0f).zoom, fit(90f).zoom))
        }
        WorldBeltCanvas(editor, emptyWorld, view, true, plannerShortcuts, emptyList(),
            showDeviceNames = true, showDeviceIcons = true)
        Column(Modifier.fillMaxSize().padding(insets)) {
            Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(Modifier.weight(1f, fill = false).padding(end = 8.dp).panel(p).padding(end = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ToolIcon("back", "返回蓝图库", onClick = close)
                    Caption(entry.name, size = 15, bold = true)
                }
                ToolCluster {
                    ToolIcon("rotate-ccw", "视角左转90度") { editor.turnLeft() }
                    ToolIcon("maximize", "查看全图") {
                        editor.yawTarget = null
                        editor.camera = fit(editor.camera.alignedYaw)
                        editor.select(null)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                view.attachment(editor)?.let {
                    WorldPlannerInspector(editor, emptyWorld, it - area.topLeft, true) {}
                }
            }
            Row(Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ToolCluster {
                    ToolIcon("minus", "缩小") { editor.camera = view.transform(camera, area.center, Offset.Zero, .8f) }
                    Caption("${(camera.zoom * 100).roundToInt()}%", size = 12, color = p.muted)
                    ToolIcon("plus", "放大") { editor.camera = view.transform(camera, area.center, Offset.Zero, 1.25f) }
                }
                TextButton(text = "放置蓝图", modifier = Modifier.weight(1f), onClick = place,
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}
