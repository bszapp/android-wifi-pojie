package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import kotlin.math.roundToInt

private val ink = Color(0xff334155)
private val muted = Color(0xff64748b)
private val line = Color(0xffd4dce7)
private val active = Color(0xffe7ecf2)
private val primary = Color(0xff1f7fb3)
private val cancelColor = Color(0xffc23a3a)
private val confirmColor = Color(0xff1c925f)
private val buttonShape = RoundedCornerShape(8.dp)
private const val beltIcon = "item_log_belt_01"

internal enum class PlannerPanel(val label: String, val icon: String) {
    Placement("放置模式", "grid-2x2"), Blueprint("蓝图模式", "drafting-compass"), History("操作历史", "history"),
    Base("基地", "building-2"), Settings("设置", "settings"),
}

@Composable
private fun Caption(
    text: String, modifier: Modifier = Modifier, size: Int = 14, color: Color = ink, bold: Boolean = false,
    lines: Int = 1, center: Boolean = false,
) {
    BasicText(text, modifier, style = TextStyle(
        fontSize = size.sp, color = color, lineHeight = (size + 3).sp,
        textAlign = if (center) TextAlign.Center else TextAlign.Start,
        fontWeight = if (bold) FontWeight.Medium else FontWeight.Normal,
    ), maxLines = lines, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun WorldPlannerWorkbench(
    editor: BeltEditorState, world: WorldSnapshot, busy: Boolean, onBack: () -> Unit, onPause: () -> Unit,
    generate: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xfff5f7fa))) {
        val compact = maxWidth < 820.dp
        val title = if (maxWidth < 410.dp) "终末地" else "终末地编辑器"
        val panel = editor.panel
        LaunchedEffect(compact) { editor.palette = !compact }
        val open = editor.palette
        val panelWidth = minOf(375.dp, maxWidth - 68.dp)
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(48.dp).background(Color.White).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Caption(title, Modifier.weight(1f), 16, bold = true)
                Caption("方块拓扑", Modifier.clickable(enabled = !busy, onClick = onBack).padding(6.dp), 13, muted)
                ToolIcon(if (world.paused) "play-arrow-rounded" else "pause-rounded",
                    if (world.paused) "恢复Tick" else "暂停Tick", enabled = !busy, onClick = onPause)
                val canGenerate = !busy && !editor.generated && editor.previewCenter == null && editor.stroke == null &&
                    (editor.draft.devices.size > 1 || editor.draft.sources.isNotEmpty())
                Caption(if (world.modules.isEmpty()) "生成拓扑" else "追加拓扑",
                    Modifier.clip(buttonShape).background(if (canGenerate) primary else active)
                        .clickable(enabled = canGenerate, onClick = generate).padding(horizontal = 12.dp, vertical = 7.dp),
                    14, if (canGenerate) Color.White else muted)
            }
            Rule()
            Row(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.width(68.dp).fillMaxHeight().background(Color.White).padding(6.dp, 10.dp)) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (item in PlannerPanel.entries.dropLast(1)) RailItem(item, open && panel == item) { editor.openPanel(item) }
                    }
                    Rule()
                    RailItem(PlannerPanel.Settings, open && panel == PlannerPanel.Settings) { editor.openPanel(PlannerPanel.Settings) }
                }
                Spacer(Modifier.fillMaxHeight().width(1.dp).background(line))
                if (!compact && open) LeftDock(editor, panel, panelWidth) {}
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    WorldBeltCanvas(editor, !busy && !editor.configuring && editor.candidates.isEmpty() && !(compact && open))
                    CanvasTools(editor, !open)
                    if (compact && open) LeftDock(editor, panel, panelWidth) { editor.palette = false }
                }
            }
            Rule()
            Row(Modifier.fillMaxWidth().height(28.dp).background(Color(0xffedf2f7)).horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Caption("缩放：${(editor.camera.zoom * 100).roundToInt()}%", Modifier.clickable {
                    editor.camera = editor.camera.copy(zoom = 1f)
                }, 12, muted)
                Caption("设备：${editor.draft.devices.size}", size = 12, color = muted)
                Caption("传送带：${editor.draft.belts.size}", size = 12, color = muted)
                val error = when {
                    editor.placementBlocked -> "设备位置重叠"
                    editor.stroke?.end != null -> editor.wireError
                    else -> null
                }
                if (error != null) Caption(error, size = 12, color = cancelColor)
                if (editor.generated) Caption("已生成拓扑", size = 12, color = confirmColor)
            }
        }
        if (editor.candidates.isNotEmpty()) {
            Box(Modifier.matchParentSize().pointerInput(editor) { detectTapGestures { editor.candidates = emptyList() } },
                contentAlignment = Alignment.Center) {
                Column(Modifier.width(196.dp).heightIn(max = 260.dp).shadow(10.dp, buttonShape).background(Color.White)
                    .border(1.dp, line, buttonShape).padding(4.dp).verticalScroll(rememberScrollState())) {
                    for (hit in editor.candidates) {
                        val name = hit.device?.label ?: "传送带${checkNotNull(hit.pathIndex) + 1}"
                        val image = hit.device?.let { plannerSprite(it.kind) } ?: beltIcon
                        PaletteButton(Modifier.fillMaxWidth(), name, image = image) { editor.select(hit) }
                    }
                }
            }
        }
        WorldPlannerInspector(editor, world.interfaces)
    }
}

@Composable
private fun RailItem(item: PlannerPanel, selected: Boolean, click: () -> Unit) {
    val color = if (selected) ink else muted
    Column(Modifier.fillMaxWidth().height(64.dp).clip(buttonShape).background(if (selected) active else Color.White)
        .border(1.dp, if (selected) line else Color.Transparent, buttonShape).clickable(onClick = click),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        PlannerIcon(item.icon, 24.dp, color)
        Spacer(Modifier.height(4.dp))
        Caption(item.label, Modifier.width(40.dp), 11, color, lines = 2, center = true)
    }
}

@Composable
private fun Rule() = Spacer(Modifier.fillMaxWidth().height(1.dp).background(line))

@Composable
private fun LeftDock(editor: BeltEditorState, panel: PlannerPanel, width: Dp, finish: () -> Unit) {
    Column(Modifier.width(width).fillMaxHeight().background(Color.White).pointerInput(Unit) { detectTapGestures {} }
        .padding(horizontal = 10.dp)) {
        Row(Modifier.height(44.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Caption(panel.label, Modifier.weight(1f), 18, bold = true)
            ToolIcon("panel-left-close", "收起面板") { editor.palette = false }
        }
        Rule()
        key(panel) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 10.dp, end = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                when (panel) {
                    PlannerPanel.Placement -> PlacementPanel(editor, finish)
                    PlannerPanel.Blueprint -> {
                        PaletteButton(Modifier.fillMaxWidth(), "批量选择", "selection", selected = editor.selecting) {
                            editor.toggleMarquee()
                            finish()
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "复制蓝图", "copy", enabled = editor.selection.any { it != 0L }) {
                            editor.copySelection()
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "放置蓝图", "package-2", enabled = editor.clipboard != null) {
                            editor.paste()
                            finish()
                        }
                    }
                    PlannerPanel.History -> {
                        PaletteButton(Modifier.fillMaxWidth(), "撤销", "undo-2", enabled = editor.canUndo) { editor.undo() }
                        PaletteButton(Modifier.fillMaxWidth(), "重做", "redo-2", enabled = editor.canRedo) { editor.redo() }
                    }
                    PlannerPanel.Base -> {
                        val core = editor.draft.devices.single { it.isCore }
                        PaletteButton(Modifier.fillMaxWidth(), core.label, image = plannerSprite(null)) {
                            editor.resetTools()
                            editor.selected = BeltHit(device = core)
                            editor.configuring = true
                            finish()
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "定位协议核心", "building-2") {
                            editor.camera = BeltCamera().centered(core.center.point)
                            finish()
                        }
                    }
                    PlannerPanel.Settings -> {
                        PaletteButton(Modifier.fillMaxWidth(), "连续放置", "repeat-2", selected = editor.continuous) {
                            editor.continuous = !editor.continuous
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "移动时按Ctrl复制", "copy", selected = editor.copyWhileMoving) {
                            editor.copyWhileMoving = !editor.copyWhileMoving
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlacementPanel(editor: BeltEditorState, finish: () -> Unit) {
    Caption("操作")
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PaletteButton(Modifier.weight(1f), "选择", "mouse-pointer-2") {
                editor.resetTools()
                finish()
            }
            PaletteButton(Modifier.weight(1f), "批量选择", "selection", selected = editor.selecting) {
                editor.toggleMarquee()
                finish()
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PaletteButton(Modifier.weight(1f), "铺设传送带", image = beltIcon, selected = editor.wiring) {
                if (editor.wiring) editor.resetTools() else editor.startWiring()
                finish()
            }
            Spacer(Modifier.weight(1f))
        }
    }
    val logistics = listOf(SplitterModule.kind, FilterModule.kind, OneWayValveModule.kind, ControlValveModule.kind)
    val logic = listOf(LogicGeneratorModule.kind, LogicCalculatorModule.kind)
    val others = worldModuleKinds.filterNot { it.external || it in logistics || it in logic }
    for ((label, kinds) in listOf("传送带物流" to logistics, "逻辑设备" to logic, "网络设备" to others)) {
        if (kinds.isEmpty()) continue
        Rule()
        Caption(label)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (pair in kinds.chunked(2)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (kind in pair) {
                        PaletteButton(Modifier.weight(1f), kind.label, image = plannerSprite(kind), selected = editor.preview?.kind == kind) {
                            editor.build(kind)
                            finish()
                        }
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PaletteButton(
    modifier: Modifier, text: String, icon: String? = null, image: String? = null,
    selected: Boolean = false, enabled: Boolean = true, click: () -> Unit,
) {
    BoxWithConstraints(modifier.clip(buttonShape).background(if (selected) active else Color.White)
        .border(1.dp, if (selected) primary else line, buttonShape).clickable(enabled = enabled, onClick = click)) {
        val size = if (maxWidth < 152.dp) 14 else 17
        Row(Modifier.padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (image != null) Image(rememberPlannerImage("device-icons/$image.webp"), null, Modifier.size(24.dp))
            if (icon != null) PlannerIcon(icon, 24.dp, if (enabled) ink else muted)
            Caption(text, size = size, color = if (enabled) ink else muted, lines = 2)
        }
    }
}

@Composable
private fun ToolIcon(
    icon: String, label: String, color: Color = ink, enabled: Boolean = true, floating: Boolean = false,
    selected: Boolean = false, onClick: () -> Unit,
) {
    val shape = if (floating) CircleShape else buttonShape
    Box(Modifier.size(if (floating) 30.dp else 36.dp).clip(shape)
        .background(if (selected) active else Color.White).border(1.dp, if (selected) primary else line, shape)
        .semantics { contentDescription = label }.clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center) {
        PlannerIcon(icon, if (floating) 22.dp else 21.dp, if (enabled) color else muted.copy(alpha = .4f))
    }
}

@Composable
private fun CanvasTools(editor: BeltEditorState, collapsed: Boolean) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val device = editor.selected?.device
        val moving = editor.previewCenter
        val stroke = editor.stroke
        val path = editor.selected?.pathIndex?.let { editor.paths[it] }
        val target = moving ?: editor.cursor ?: device?.center ?: path?.getOrNull(path.size / 2)
        val camera = editor.camera
        val cell = 16.dp * camera.zoom
        val scroll = rememberScrollState()
        if (editor.preview?.id == editor.draft.nextId && !editor.mouse) {
            Row(Modifier.padding(12.dp).shadow(6.dp, CircleShape).background(if (editor.continuous) active else Color.White)
                .border(1.dp, if (editor.continuous) primary else line, CircleShape).clickable { editor.continuous = !editor.continuous }
                .width(104.dp).height(29.dp).padding(horizontal = 9.dp), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Caption("连续放置", size = 11, bold = true)
                PlannerIcon(if (editor.continuous) "check" else "repeat-2", 16.dp)
            }
        }
        if (editor.mouse && (moving != null || editor.wiring)) {
            Column(Modifier.align(Alignment.CenterEnd).padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.End) {
                Caption("中键拖动平移视角", size = 13)
                Caption("滚轮缩放视角", size = 13)
                if (editor.wiring) {
                    Caption(if (stroke == null) "左键确认起点" else "左键确认终点", size = 13)
                    Caption("R切换折向", size = 13)
                } else {
                    Caption("R旋转", size = 13)
                    Caption("左键确认放置", size = 13)
                    if (editor.preview?.id == editor.draft.nextId) Caption("Shift连续放置", size = 13)
                }
            }
        }
        Row(Modifier.align(Alignment.BottomStart).padding(10.dp).horizontalScroll(scroll),
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            ToolIcon("rotate-ccw", "旋转视角") { editor.camera = camera.copy(turns = (camera.turns + 1) and 3) }
            if (collapsed && !editor.toolActive) {
                ToolIcon("selection", "批量选择") { editor.toggleMarquee() }
                Box(Modifier.size(36.dp).clip(buttonShape).background(Color.White).border(1.dp, line, buttonShape)
                    .clickable { editor.startWiring() }, contentAlignment = Alignment.Center) {
                    Image(rememberPlannerImage("device-icons/$beltIcon.webp"), "铺设传送带", Modifier.size(24.dp))
                }
            }
            if (editor.wiring && stroke == null) ToolIcon("x", "结束铺设", cancelColor) { editor.cancel() }
            if (editor.selecting) {
                ToolIcon("x", "取消选择", cancelColor) { editor.resetTools() }
                ToolIcon("selection", "反向框选", selected = editor.reverse) { editor.reverse = !editor.reverse }
                ToolIcon("move", "移动", enabled = editor.selection.isNotEmpty()) { editor.moveSelection() }
                ToolIcon("copy", "复制蓝图", enabled = editor.selection.any { it != 0L }) { editor.copySelection() }
                ToolIcon("trash-2", "删除", cancelColor, enabled = editor.hasSelection) { editor.removeSelection() }
            } else if (editor.clipboard != null && !editor.toolActive) {
                ToolIcon("package-2", "放置蓝图") { editor.paste() }
            }
        }
        if (target == null || editor.mouse && (moving != null || editor.wiring)) return@BoxWithConstraints
        val offset = (target.point - camera.center).turn(camera.turns)
        val focus = editor.preview ?: device
        val radius = if (camera.turns % 2 == 0) focus?.radiusY else focus?.radiusX
        val x = maxWidth / 2 + cell * offset.x
        val y = maxHeight / 2 + cell * (offset.y + (radius ?: 0) + .5f) + 10.dp
        Row(Modifier.layout { measurable, constraints ->
            val row = measurable.measure(constraints)
            val left = (x.roundToPx() - row.width / 2).coerceIn(0, constraints.maxWidth - row.width)
            val top = y.roundToPx().coerceIn(0, (constraints.maxHeight - row.height - 4.dp.roundToPx()).coerceAtLeast(0))
            layout(constraints.maxWidth, constraints.maxHeight) { row.place(left, top) }
        }, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            ToolIcon("x", "取消", cancelColor, floating = true) { editor.cancel() }
            when {
                moving != null || stroke != null -> {
                    if (moving != null && editor.copyWhileMoving && editor.preview?.isCore == false && editor.preview?.id != editor.draft.nextId) {
                        ToolIcon("copy", "复制", floating = true) { editor.confirm(copyMoving = true) }
                    }
                    if (moving != null) ToolIcon("rotate-ccw", "旋转", floating = true) { editor.rotate() }
                    ToolIcon("check", "确认", confirmColor, enabled = !editor.placementBlocked && editor.wireError == null,
                        floating = true) { editor.confirm() }
                }
                else -> {
                    if (device != null) {
                        ToolIcon("settings", "设备属性", floating = true) { editor.configuring = true }
                        ToolIcon("move", "移动", floating = true) { editor.move(device) }
                    }
                    if (device?.isCore != true) ToolIcon("trash-2", "删除", cancelColor, floating = true) { editor.removeSelection() }
                }
            }
        }
    }
}
