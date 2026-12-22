package io.github.bszapp.wifitoolbox.ui.world

import android.view.KeyEvent
import androidx.compose.foundation.Image
import androidx.compose.foundation.focusable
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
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
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorModule
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorModule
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

private enum class PlacementGroup { Logistics, Logic, Network }

private fun placementGroups(): Map<PlacementGroup, Pair<String, List<io.github.bszapp.wifitoolbox.contract.world.ModuleKind>>> {
    val logistics = listOf(
        JunctionModule.kind, LogisticsBridgeModule.kind,
        FilterModule.kind, OneWayValveModule.kind, ControlValveModule.kind,
    )
    val logic = listOf(LogicGeneratorModule.kind, LogicCalculatorModule.kind)
    val others = worldModuleKinds.filterNot { it.external || it in logistics || it in logic }
    return linkedMapOf(
        PlacementGroup.Logistics to ("传送带物流" to logistics),
        PlacementGroup.Logic to ("逻辑设备" to logic),
        PlacementGroup.Network to ("网络设备" to others),
    )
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
    editor: BeltEditorState, world: WorldSnapshot, busy: Boolean, onPause: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Color(0xfff5f7fa))) {
        val shortcutStore = rememberPlannerShortcutStore()
        var placementGroup by rememberSaveable { mutableStateOf(PlacementGroup.Logistics) }
        var showShortcutSettings by rememberSaveable { mutableStateOf(false) }
        val groups = remember { placementGroups() }
        val numericKinds = groups.getValue(placementGroup).second
        val workbenchWidth = maxWidth
        val workbenchHeight = maxHeight
        val compact = maxWidth < 820.dp
        val title = if (maxWidth < 410.dp) "终末地" else "终末地编辑器"
        val panel = editor.panel
        LaunchedEffect(compact) { editor.palette = !compact }
        val open = editor.palette
        val panelWidth = minOf(375.dp, maxWidth - 68.dp)
        var showDeviceNames by rememberSaveable { mutableStateOf(true) }
        var showDeviceIcons by rememberSaveable { mutableStateOf(false) }
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(48.dp).background(Color.White).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Caption(title, Modifier.weight(1f), 16, bold = true)
                ToolIcon(if (world.paused) "play-arrow-rounded" else "pause-rounded",
                    if (world.paused) "恢复Tick" else "暂停Tick", enabled = !busy, onClick = onPause)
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
                if (!compact && open) LeftDock(
                    editor, panel, panelWidth, placementGroup, { placementGroup = it },
                    { showShortcutSettings = true }, {},
                    showDeviceNames, { showDeviceNames = !showDeviceNames },
                    showDeviceIcons, { showDeviceIcons = !showDeviceIcons },
                )
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    WorldBeltCanvas(
                        editor, world, !busy && !editor.configuring && editor.candidates.isEmpty() &&
                            !(compact && open) && !showShortcutSettings,
                        shortcutStore.bindings, numericKinds, showDeviceNames, showDeviceIcons,
                    )
                    CanvasTools(editor, !open)
                    if (compact && open) LeftDock(
                        editor, panel, panelWidth, placementGroup, { placementGroup = it },
                        { showShortcutSettings = true }, { editor.palette = false },
                        showDeviceNames, { showDeviceNames = !showDeviceNames },
                        showDeviceIcons, { showDeviceIcons = !showDeviceIcons },
                    )
                }
            }
            Rule()
            Row(Modifier.fillMaxWidth().height(28.dp).background(Color(0xffedf2f7)).horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Caption("缩放：${(editor.camera.zoom * 100).roundToInt()}%", Modifier.clickable {
                    editor.camera = editor.camera.copy(zoom = 1f)
                }, 12, muted)
                Caption("设备：${world.modules.size}", size = 12, color = muted)
                Caption("传送带：${editor.draft.belts.size}节", size = 12, color = muted)
                val error = when {
                    editor.placementInvalid -> "设备或线路位置冲突"
                    editor.stroke != null -> editor.wireError
                    else -> null
                }
                if (error != null) Caption(error, size = 12, color = cancelColor)
            }
        }
        if (editor.candidates.isNotEmpty()) {
            Box(Modifier.matchParentSize().pointerInput(editor) { detectTapGestures { editor.dismissCandidates() } }) {
                val anchor = editor.candidateAnchor ?: editor.camera.center.beltCell()
                val relative = (anchor.point - editor.camera.center).turn(editor.camera.turns)
                val cell = 16.dp * editor.camera.zoom
                val canvasLeft = 69.dp + if (!compact && open) panelWidth else 0.dp
                val canvasTop = 49.dp
                val canvasWidth = workbenchWidth - canvasLeft
                val canvasHeight = workbenchHeight - 78.dp
                val left = (canvasLeft + canvasWidth / 2 + cell * relative.x)
                    .coerceIn(4.dp, (workbenchWidth - 200.dp).coerceAtLeast(4.dp))
                val top = (canvasTop + canvasHeight / 2 + cell * relative.y)
                    .coerceIn(4.dp, (workbenchHeight - 264.dp).coerceAtLeast(4.dp))
                Column(Modifier.offset(left, top).width(196.dp).heightIn(max = 260.dp)
                    .shadow(10.dp, buttonShape).background(Color.White)
                    .border(1.dp, line, buttonShape).padding(4.dp).verticalScroll(rememberScrollState())) {
                    for (hit in editor.candidates) {
                        val name = hit.device?.label ?: hit.cell?.let { "传送带${it.x},${it.y}" }.orEmpty()
                        val image = hit.device?.let { plannerSprite(it.kind) } ?: beltIcon
                        PaletteButton(Modifier.fillMaxWidth(), name, image = image) { editor.chooseCandidate(hit) }
                    }
                }
            }
        }
        WorldPlannerInspector(editor, world, busy)
        if (showShortcutSettings) ShortcutSettings(shortcutStore) { showShortcutSettings = false }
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
private fun LeftDock(
    editor: BeltEditorState,
    panel: PlannerPanel,
    width: Dp,
    placementGroup: PlacementGroup,
    selectPlacementGroup: (PlacementGroup) -> Unit,
    openShortcuts: () -> Unit,
    finish: () -> Unit,
    showDeviceNames: Boolean,
    toggleDeviceNames: () -> Unit,
    showDeviceIcons: Boolean,
    toggleDeviceIcons: () -> Unit,
) {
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
                    PlannerPanel.Placement -> PlacementPanel(editor, placementGroup, selectPlacementGroup, finish)
                    PlannerPanel.Blueprint -> {
                        PaletteButton(Modifier.fillMaxWidth(), "批量选择", "selection", selected = editor.selecting) {
                            editor.toggleMarquee()
                            finish()
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "复制蓝图", "copy", enabled = editor.hasSelection && editor.selection.none { it == 0L }) {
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
                        PaletteButton(Modifier.fillMaxWidth(), "单设备连续放置", "repeat-2", selected = editor.continuous) {
                            editor.continuous = !editor.continuous
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "移动时按Ctrl复制", "copy", selected = editor.copyWhileMoving) {
                            editor.copyWhileMoving = !editor.copyWhileMoving
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "长按空白处框选", "selection", selected = editor.immediateMarquee) {
                            editor.immediateMarquee = !editor.immediateMarquee
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "允许空白传送带起点", image = beltIcon,
                            selected = editor.allowEmptyEndpoints) {
                            editor.allowEmptyEndpoints = !editor.allowEmptyEndpoints
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "自动创建分汇流器", "grid-2x2",
                            selected = editor.autoJunctions) {
                            editor.autoJunctions = !editor.autoJunctions
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "再次点击打开属性", "settings",
                            selected = editor.openInspectorOnSecondClick) {
                            editor.openInspectorOnSecondClick = !editor.openInspectorOnSecondClick
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "显示设备名称", "settings", selected = showDeviceNames) {
                            toggleDeviceNames()
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "显示设备头像", "settings", selected = showDeviceIcons) {
                            toggleDeviceIcons()
                        }
                        PaletteButton(Modifier.fillMaxWidth(), "快捷键", "settings") { openShortcuts() }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlacementPanel(
    editor: BeltEditorState,
    selectedGroup: PlacementGroup,
    selectGroup: (PlacementGroup) -> Unit,
    finish: () -> Unit,
) {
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
    for ((group, description) in placementGroups()) {
        val (label, kinds) = description
        if (kinds.isEmpty()) continue
        Rule()
        Caption(
            label,
            Modifier.fillMaxWidth().clip(buttonShape).background(if (group == selectedGroup) active else Color.Transparent)
                .clickable { selectGroup(group) }.padding(6.dp),
            bold = group == selectedGroup,
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (pair in kinds.chunked(2)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (kind in pair) {
                        val index = kinds.indexOf(kind)
                        val slot = if (index == 9) 0 else index + 1
                        val title = if (group == selectedGroup && index < 10) "$slot${kind.label}" else kind.label
                        PaletteButton(Modifier.weight(1f), title, image = plannerSprite(kind), selected = editor.preview?.kind == kind) {
                            selectGroup(group)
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
        val rotatable = moving != null && (editor.previewGroup.isNotEmpty() || editor.preview?.junction != true)
        val stroke = editor.stroke
        val target = moving ?: editor.cursor ?: device?.center ?: editor.selected?.cell
        val camera = editor.camera
        val cell = 16.dp * camera.zoom
        val scroll = rememberScrollState()
        if (editor.preview?.id?.let { it < 0 } == true && !editor.mouse) {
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
                } else if (rotatable) {
                    Caption("R旋转", size = 13)
                    Caption("左键确认放置", size = 13)
                    if (editor.preview?.id?.let { it < 0 } == true) Caption("Shift连续放置", size = 13)
                } else {
                    Caption("左键确认放置", size = 13)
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
            if (editor.selecting || editor.hasSelection) {
                ToolIcon("x", "取消选择", cancelColor) { editor.resetTools() }
                if (editor.selecting) ToolIcon("selection", "反向框选", selected = editor.reverse) {
                    editor.reverse = !editor.reverse
                }
                ToolIcon("move", "移动", enabled = editor.hasSelection) { editor.moveSelection() }
                ToolIcon("copy", "复制蓝图", enabled = editor.hasSelection && editor.selection.none { it == 0L }) { editor.copySelection() }
                ToolIcon("trash-2", "整段收纳", cancelColor, enabled = editor.selectedBelts.isNotEmpty()) {
                    editor.removeSelectedBeltComponents()
                }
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
                    if (moving != null && editor.copyWhileMoving && editor.canCopyMoving) {
                        ToolIcon("copy", "复制", floating = true) { editor.confirm(copyMoving = true) }
                    }
                    if (rotatable) ToolIcon("rotate-ccw", "旋转", floating = true) { editor.rotate() }
                    ToolIcon("check", "确认", confirmColor, enabled = !editor.placementBlocked && editor.wireError == null,
                        floating = true) { editor.confirm() }
                }
                else -> {
                    if (device != null) {
                        ToolIcon("settings", "设备属性", floating = true) { editor.configuring = true }
                        ToolIcon("move", "移动", floating = true) { editor.move(device) }
                    } else if (editor.selected?.cell != null) {
                        ToolIcon("settings", "传送带属性", floating = true) { editor.configuring = true }
                        ToolIcon("move", "移动", floating = true) { editor.moveSelection() }
                    }
                    if (device?.isCore != true) ToolIcon("trash-2", "删除", cancelColor, floating = true) { editor.removeSelection() }
                }
            }
        }
    }
}

@Composable
private fun ShortcutSettings(store: PlannerShortcutStore, close: () -> Unit) {
    var waiting by remember { mutableStateOf<PlannerShortcut?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = .38f)).focusRequester(focus)
            .onPreviewKeyEvent { event ->
                val action = waiting
                if (action != null && event.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                    store.set(action, shortcutToken(event.nativeKeyEvent))
                    waiting = null
                    true
                } else false
            }.focusable(),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.matchParentSize().clickable(onClick = close))
        Column(
            Modifier.padding(12.dp).widthIn(max = 420.dp).fillMaxWidth().heightIn(max = 620.dp)
                .shadow(18.dp, buttonShape).background(Color.White).border(1.dp, line, buttonShape)
                .padding(12.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Caption("快捷键设置", Modifier.weight(1f), 17, bold = true)
                ToolIcon("x", "关闭", onClick = close)
            }
            PlannerShortcut.entries.forEach { action ->
                val selected = waiting == action
                Row(
                    Modifier.fillMaxWidth().clip(buttonShape).background(if (selected) active else Color.White)
                        .border(1.dp, if (selected) primary else line, buttonShape)
                        .clickable { waiting = action }.padding(horizontal = 10.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Caption(action.label, Modifier.weight(1f), bold = selected)
                    Caption(if (selected) "请按下新快捷键" else shortcutLabel(store.bindings.getValue(action)), color = muted)
                }
            }
        }
    }
}
