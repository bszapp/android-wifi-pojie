package io.github.bszapp.wifitoolbox.ui.world

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.geometry.Rect
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.FloatingActionButton
import top.yukonga.miuix.kmp.basic.FloatingToolbar
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.window.WindowDialog
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import androidx.compose.ui.input.pointer.pointerInput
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
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.cardManager.CardManagerModule
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionModule
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureModule
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditModule
import kotlin.math.roundToInt

internal enum class PlannerMenu { More, Blueprint, SaveBlueprint, History, Help }

private fun placementGroups(): Map<String, List<ModuleKind>> {
    val logistics = listOf(JunctionModule.kind, LogisticsBridgeModule.kind, PipeJunctionModule.kind, PipeBridgeModule.kind, FilterModule.kind, OneWayValveModule.kind)
    val network = listOf(ScannerModule.kind, CardManagerModule.kind)
    val logic = listOf(LogicGeneratorModule.kind, LogicCalculatorModule.kind, ControlValveModule.kind)
    val functions = listOf(HotspotModule.kind, NetworkAccessModule.kind, NetworkConverterModule.kind, ConnectionModule.kind, CaptureModule.kind, SecurityAuditModule.kind)
    return linkedMapOf("物流" to logistics, "仓库" to warehouseKinds, "网络" to network, "逻辑设备" to logic, "功能设备" to functions)
        .filterValues { it.isNotEmpty() }
}

@Composable
internal fun Caption(
    text: String, modifier: Modifier = Modifier, size: Int = 14, color: Color = plannerPaint().ink,
    bold: Boolean = false, lines: Int = 1, center: Boolean = false,
) {
    BasicText(text, modifier, style = TextStyle(fontSize = size.sp, color = color, lineHeight = (size + 4).sp,
        textAlign = if (center) TextAlign.Center else TextAlign.Start,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal), maxLines = lines, overflow = TextOverflow.Ellipsis)
}

internal fun Modifier.panel(p: PlannerPaint, radius: Dp = 22.dp, elevation: Dp = 4.dp): Modifier {
    val shape = RoundedCornerShape(radius)
    return shadow(elevation, shape, ambientColor = p.ink, spotColor = p.ink).background(p.paper)
        .border(1.dp, p.line, shape)
}

@Composable
internal fun ToolIcon(icon: String, label: String, enabled: Boolean = true, active: Boolean = false,
    size: Dp = 42.dp, tint: Color? = null, onClick: () -> Unit) {
    val p = plannerPaint()
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(size).semantics { contentDescription = label },
        backgroundColor = if (active) p.selected else p.paper, cornerRadius = size / 2, minWidth = size, minHeight = size) {
        PlannerIcon(icon, size * .5f, when {
            !enabled -> p.muted.copy(alpha = .39f)
            active -> p.accent
            else -> tint ?: p.ink
        })
    }
}

@Composable
internal fun ToolCluster(content: @Composable RowScope.() -> Unit) {
    FloatingToolbar(color = plannerPaint().paper, outSidePadding = PaddingValues(0.dp), cornerRadius = 24.dp,
        shadowElevation = 4.dp, showDivider = true) {
        Row(verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

@Composable
internal fun WorldPlannerWorkbench(editor: BeltEditorState, world: WorldSnapshot, busy: Boolean,
    bottom: Dp = 0.dp, onPause: () -> Unit) {
    val p = plannerPaint()
    val groups = remember { placementGroups() }
    var group by rememberSaveable { mutableStateOf(groups.keys.first()) }
    var browsing by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = browsing) { browsing = false }
    val direction = LocalLayoutDirection.current
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val insets = PaddingValues(start = safe.calculateStartPadding(direction), top = safe.calculateTopPadding(),
        end = safe.calculateEndPadding(direction), bottom = maxOf(bottom, safe.calculateBottomPadding()))
    if (editor.menu == PlannerMenu.Blueprint || editor.menu == PlannerMenu.SaveBlueprint) {
        WorldBlueprintLibrary(editor, insets)
        return
    }
    if (browsing) {
        WorldTopologyBrowser(world, editor.selected?.device?.id, editor.selected?.cell?.worldCell(),
            editor.activeSocket?.port, insets, editor.pipeHit) { browsing = false }
        return
    }
    val browse = { editor.menu = null; browsing = true }
    var confirmRestore by remember(editor) { mutableStateOf(false) }
    WindowDialog(
        show = confirmRestore,
        title = "恢复默认布局",
        summary = "当前地图的设备、管线、传送带和协议核心配置将被默认布局替换。恢复后可以撤销。",
        onDismissRequest = { confirmRestore = false },
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            TextButton(text = "取消", modifier = Modifier.weight(1f), onClick = { confirmRestore = false })
            TextButton(
                text = "确认恢复", modifier = Modifier.weight(1f), enabled = !busy && confirmRestore,
                colors = ButtonDefaults.textButtonColorsPrimary(),
                onClick = {
                    confirmRestore = false
                    editor.submit(BeltIntent.RestoreDefault)
                },
            )
        }
    }
    val kinds = groups.getValue(group)
    BoxWithConstraints(Modifier.fillMaxSize().background(p.board)) {
        val shallow = maxHeight - insets.calculateTopPadding() - insets.calculateBottomPadding() < 500.dp
        val trayHeight = if (shallow) 54.dp else 116.dp
        val blend by animateFloatAsState(if (editor.camera.oblique) 1f else 0f, tween(500), label = "地图透视")
        var bank by remember(editor) { mutableFloatStateOf(0f) }
        val destination = editor.yawTarget
        LaunchedEffect(editor, destination) {
            bank = 0f
            if (destination == null) return@LaunchedEffect
            val from = editor.camera.yaw
            val delta = destination - from
            val turning = kotlin.math.abs(delta) > 45f
            val lift = turning && !editor.camera.oblique && blend == 0f
            animate(0f, 1f, animationSpec = tween(if (turning) 420 else if (blend > 0f) 500 else 210)) { t, _ ->
                if (editor.yawTarget == destination) {
                    editor.camera = editor.camera.copy(yaw = from + delta * t)
                    if (lift) bank = kotlin.math.sin(t * kotlin.math.PI.toFloat()).coerceAtLeast(0f)
                }
            }
            if (editor.yawTarget == destination) {
                editor.camera = editor.camera.copy(yaw = destination % 360f)
                editor.yawTarget = null
            }
        }
        val view = with(LocalDensity.current) {
            val area = Rect(insets.calculateLeftPadding(direction).roundToPx().toFloat(), insets.calculateTopPadding().roundToPx().toFloat(),
                (constraints.maxWidth - insets.calculateRightPadding(direction).roundToPx()).toFloat(),
                (constraints.maxHeight - (insets.calculateBottomPadding() + trayHeight).roundToPx()).coerceAtLeast(insets.calculateTopPadding().roundToPx()).toFloat())
            val size = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
            val camera = editor.camera
            val cell = plannerCellSize.toPx() * camera.zoom
            remember(camera, size, cell, area, bank, blend) {
                PlannerScene3D(camera, size, cell, area, bank, blend)
            }
        }
        WorldBeltCanvas(editor, world, view, !busy && !confirmRestore && editor.menu == null && editor.candidates.isEmpty(),
            plannerShortcuts, kinds, showDeviceNames = true, showDeviceIcons = true)
        Column(Modifier.fillMaxSize().padding(insets)) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val showPauseLabel = maxWidth >= 334.dp
                Row(Modifier.align(Alignment.TopEnd).padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (world.paused && showPauseLabel) Caption("已暂停", Modifier.panel(p).padding(10.dp, 7.dp), 12, p.accent, true)
                    ToolCluster {
                        ToolIcon("undo-2", "撤销", !busy && editor.canUndo) { editor.undo() }
                        ToolIcon("redo-2", "重做", !busy && editor.canRedo) { editor.redo() }
                    }
                    Box(Modifier.panel(p)) { ToolIcon("more", "更多操作", active = editor.menu != null) { editor.openMenu(PlannerMenu.More) } }
                    Box(Modifier.panel(p)) {
                        ToolIcon(if (world.paused) "play-arrow-rounded" else "pause-rounded",
                            if (world.paused) "恢复运行" else "暂停运行", !busy, world.paused, onClick = onPause)
                    }
                }
                if (maxWidth >= 480.dp) SignalLegend(Modifier.align(Alignment.TopStart).padding(10.dp).panel(p).padding(12.dp, 10.dp))
                Row(Modifier.align(Alignment.BottomEnd).padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.panel(p)) {
                        ToolIcon(if (editor.camera.oblique) "grid-2x2" else "cube",
                            if (editor.camera.oblique) "切换俯视" else "切换三维视角", active = editor.camera.oblique) {
                            editor.switchView()
                        }
                    }
                    ToolCluster {
                        ToolIcon("rotate-ccw", "视角左转90度") { editor.turnLeft() }
                        ToolIcon("locate", "定位协议核心") { editor.locateCore() }
                    }
                }
                if (maxWidth < 480.dp && !editor.wiring && !editor.previewActive && !editor.selecting && maxWidth >= 350.dp) {
                    SignalLegend(Modifier.align(Alignment.BottomStart).padding(10.dp).panel(p).padding(9.dp, 10.dp))
                }
                if (maxWidth >= 480.dp || maxWidth < 350.dp) {
                    Caption("${(editor.camera.zoom * 100).roundToInt()}%", Modifier.align(Alignment.BottomStart).padding(10.dp)
                        .panel(p).clickable { editor.camera = editor.camera.copy(zoom = 1f) }.padding(12.dp, 8.dp), 12, p.muted, true)
                }
                PlacementTools(editor, busy)
                view.attachment(editor)?.let { WorldPlannerInspector(editor, world, it - view.activeArea.topLeft, busy, browse) }
                editor.menu?.let { Menu(editor, it, busy, browse) { confirmRestore = true } }
            }
            DeviceBar(editor, groups.keys, group, kinds, shallow) { group = it }
        }
    }
}

@Composable
private fun DeviceBar(editor: BeltEditorState, groups: Set<String>, group: String, kinds: List<ModuleKind>,
    shallow: Boolean, select: (String) -> Unit) {
    val p = plannerPaint()
    fun closeMenu() { editor.menu = null; editor.dismissCandidates() }
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp).padding(bottom = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val tabs: @Composable () -> Unit = {
            Row(Modifier.panel(p).horizontalScroll(rememberScrollState()).padding(4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                for (name in groups) {
                    val selected = name == group
                    Box(Modifier.clip(CircleShape).background(if (selected) p.selected else p.paper)
                        .clickable { closeMenu(); select(name) }.height(34.dp).padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center) {
                        Caption(name, size = 13, color = if (selected) p.accent else p.muted, bold = selected)
                    }
                }
            }
        }
        val wire: @Composable () -> Unit = {
            FloatingActionButton(onClick = { if (editor.piping) editor.resetTools() else editor.startWiring(true) },
                modifier = Modifier.size(44.dp).semantics { contentDescription = if (editor.piping) "结束绘制管线" else "绘制管线" },
                minHeight = 44.dp, minWidth = 44.dp, containerColor = if (editor.piping) p.accent else p.paper) {
                LaneIcon(true, if (editor.piping) p.paper else p.accent)
            }
            val belts = editor.wiring && !editor.piping
            FloatingActionButton(onClick = { if (belts) editor.resetTools() else editor.startWiring() },
                modifier = Modifier.size(44.dp).semantics { contentDescription = if (belts) "结束绘制" else "绘制传送带" },
                minHeight = 44.dp, minWidth = 44.dp, containerColor = if (belts) p.accent else p.paper) {
                LaneIcon(false, if (belts) p.paper else p.accent)
            }
        }
        val palette: @Composable () -> Unit = {
            key(group) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (kind in kinds) {
                        val selected = editor.preview?.kind == kind && editor.preview?.id?.let { it < 0L } == true
                        Row(Modifier.panel(p, 15.dp, 2.dp).background(if (selected) p.selected else p.paper)
                            .border(1.dp, if (selected) p.accent else p.line, RoundedCornerShape(15.dp))
                            .clickable { closeMenu(); if (selected) editor.cancel() else editor.build(kind) }
                            .height(if (shallow) 44.dp else 54.dp).padding(horizontal = 13.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PlannerGlyph(kind, side = 26.dp)
                            Caption(kind.label, size = 13, bold = true, color = if (selected) p.accent else p.ink)
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Box(Modifier.weight(1f, fill = !shallow)) { tabs() }
            if (shallow) Box(Modifier.weight(1.3f)) { palette() }
            wire()
        }
        if (!shallow) palette()
    }
}

@Composable
private fun BoxScope.PlacementTools(editor: BeltEditorState, busy: Boolean) {
    val p = plannerPaint()
    val moving = editor.previewActive
    val wire = editor.wiring
    val multi = editor.selecting || editor.hasSelection
    if (!moving && !wire && !multi) return
    val error = when {
        moving && editor.disconnectedPlacement -> if (editor.preview?.kind == WarehouseOutlet.kind)
            "取货口背面需贴合已接通的存取线" else "存取线需接通源桩"
        moving && editor.placementInvalid -> "设备或线路位置冲突"
        wire -> editor.wireError
        else -> null
    }
    val message = error ?: when {
        moving -> if (editor.mouse) "左键放置，R旋转" else "拖动到目标位置"
        wire -> if (editor.stroke == null) "点选起点或拖动铺设" else "点选终点或添加拐点"
        0L in editor.selection -> "选中协议核心，无法复制或保存蓝图"
        !editor.hasSelection -> "长按空地框选，轻点增减选择"
        else -> "已选${editor.selection.size}台，${editor.selectedBelts.size + editor.selectedPipes.size}节"
    }
    val position = Modifier.align(Alignment.BottomCenter).padding(horizontal = 10.dp).padding(bottom = 62.dp).panel(p)
    if (!moving && multi) {
        Column(position.padding(5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Caption(message, Modifier.padding(8.dp, 3.dp), 12, if (0L in editor.selection) p.error else p.muted)
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                ToolIcon("x", "退出批量操作") { editor.resetTools() }
                ToolIcon("selection", "反向框选", active = editor.reverse) { editor.reverse = !editor.reverse }
                ToolIcon("move", "移动", !busy && editor.hasSelection) { editor.moveSelection() }
                ToolIcon("copy", "复制", !busy && editor.canDuplicate) { editor.copySelection() }
                val enabled = !busy && editor.canDuplicate
                Row(Modifier.clip(CircleShape).background(if (enabled) p.selected else p.paper)
                    .clickable(enabled = enabled) { editor.menu = PlannerMenu.SaveBlueprint }
                    .height(40.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Caption("保存蓝图", size = 13, color = if (enabled) p.accent else p.rim, bold = true)
                }
                ToolIcon("trash-2", "删除选择", !busy && editor.hasSelection, tint = p.error) { editor.removeSelection() }
            }
        }
        return
    }
    Row(position.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
        ToolIcon("x", "取消", tint = p.error) { editor.cancel() }
        Caption(message, Modifier.padding(horizontal = 6.dp), 12, if (error != null) p.error else p.muted)
        if (moving || editor.stroke != null) {
            if (editor.preview?.junction != true && editor.preview?.pipeHub != true) ToolIcon(if (wire) "repeat-2" else "rotate-ccw",
                if (wire) "切换折向" else "旋转设备") { editor.rotate() }
            ToolIcon("check", "确认", !busy && error == null, tint = p.accent) { editor.confirm() }
        }
    }
}

@Composable
private fun BoxScope.Menu(editor: BeltEditorState, menu: PlannerMenu, busy: Boolean, browse: () -> Unit,
    requestRestore: () -> Unit) {
    val p = plannerPaint()
    Box(Modifier.matchParentSize().pointerInput(menu) { detectTapGestures { editor.menu = null } })
    Column(Modifier.align(Alignment.TopEnd).padding(top = 58.dp, end = 11.dp, bottom = 8.dp)
        .width(if (menu == PlannerMenu.Help) 254.dp else 196.dp).panel(p, 18.dp, 10.dp)
        .verticalScroll(rememberScrollState()).padding(7.dp)) {
        @Composable fun item(icon: String, label: String, enabled: Boolean = true, click: () -> Unit) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled = enabled) {
                editor.menu = null
                click()
            }.padding(horizontal = 12.dp).height(43.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PlannerIcon(icon, 19.dp, if (enabled) p.accent else p.rim)
                Caption(label, color = if (enabled) p.ink else p.rim)
            }
        }
        if (menu != PlannerMenu.More) item("back", "返回菜单") { editor.menu = PlannerMenu.More }
        when (menu) {
            PlannerMenu.More -> {
                item("selection", if (editor.selecting) "结束批量操作" else "批量操作") {
                    if (editor.selecting) editor.resetTools() else editor.toggleMarquee()
                }
                if (editor.selectedBelts.isNotEmpty() || editor.selectedPipes.isNotEmpty()) item("trash-2", "删除选中整条线路", !busy) { editor.removeSelectedBeltComponents() }
                item("package-2", "蓝图管理") { editor.menu = PlannerMenu.Blueprint }
                item("topology", "拓扑结构", click = browse)
                item("rotate-ccw", "恢复默认布局", !busy, requestRestore)
                Spacer(Modifier.fillMaxWidth().padding(8.dp, 4.dp).height(1.dp).background(p.line))
                item("help", "操作说明") { editor.menu = PlannerMenu.Help }
            }
            PlannerMenu.Blueprint, PlannerMenu.SaveBlueprint -> Unit
            PlannerMenu.History -> {
                item("undo-2", "撤销", !busy && editor.canUndo) { editor.undo() }
                item("redo-2", "重做", !busy && editor.canRedo) { editor.redo() }
            }
            PlannerMenu.Help -> {
                SignalLegend(Modifier.padding(9.dp))
                for (line in listOf("轻点选择，长按拖动设备。单指平移，双指拖动、旋转、缩放。",
                    "切换三维视角保留朝向，双指上下拖动调节俯仰。返回俯视时自动对齐最近的直角。",
                    "点设备放置，点协议核心的出口选择来源。点传送带查看整条线路。",
                    "点击圆规，从端口或已有传送带开始绘制。批量操作时长按空地框选，点选增减设备或线路。",
                    "复制后直接拖动放置。保存蓝图后可在蓝图管理中再次放置。",
                    "在拓扑结构中拖动、缩放，点击节点查看端口和流。")) {
                    Caption(line, Modifier.padding(9.dp, 5.dp), 13, p.muted, lines = 4)
                }
            }
        }
    }
}

@Composable
internal fun SignalLegend(modifier: Modifier = Modifier) {
    val p = plannerPaint()
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (signal in Signal.entries) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Canvas(Modifier.size(13.dp, 10.dp)) {
                    val width = when (signal) { Signal.Idle -> 2f; Signal.Flow -> 3f; Signal.Supplied -> 4.5f }
                    val dash = if (signal == Signal.Idle) PathEffect.dashPathEffect(floatArrayOf(3 * density, 3 * density)) else null
                    drawLine(p.color(signal), Offset(density, center.y), Offset(size.width - density, center.y),
                        width * density, StrokeCap.Round, pathEffect = dash)
                }
                Caption(signal.label, size = 11, color = p.muted, bold = true)
            }
        }
    }
}

@Composable
private fun LaneIcon(pipe: Boolean, ink: Color) {
    Canvas(Modifier.size(29.dp)) {
        val u = size.width / 32f
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(u * 1.8f)
        fun at(x: Float, y: Float) = Offset(x * u, y * u)
        fun line(a: Offset, b: Offset) = drawLine(ink, a, b, 1.8f * u, StrokeCap.Round)
        if (pipe) {
            val a = at(8f, 20f)
            val b = at(24f, 12f)
            val r = at(4.6f, 7f)
            drawOval(ink, a - r, Size(2 * r.x, 2 * r.y), style = stroke)
            drawOval(ink, a - r * .52f, Size(1.04f * r.x, 1.04f * r.y), style = stroke)
            for (sign in listOf(-1f, 1f)) {
                val d = at(1.4f, 6.7f) * sign
                line(a + d, b + d)
            }
            for (c in listOf(b, b - at(4f, -2f))) {
                drawArc(ink, -72f, 154f, false, c - r, Size(2 * r.x, 2 * r.y), style = stroke)
            }
        } else {
            val a = at(6f, 22f)
            val b = at(21f, 14.5f)
            val depth = at(6f, 3.5f)
            val top = at(-.8f, -3.4f)
            for (c in listOf(a + depth, b + depth)) {
                drawCircle(ink, u * 3.4f, c, style = stroke)
                drawCircle(ink, u, c)
            }
            line(a + depth + top, b + depth + top)
            line(a + depth - top, b + depth - top)
            line(a + top, b + top)
            for (i in 0..4) {
                val c = a + top + (b - a) * (i / 4f)
                line(c, c + depth)
            }
            drawArc(ink, 104f, 152f, false, a - at(3.4f, 3.4f), Size(6.8f*u, 6.8f*u), style = stroke)
            line(a - top, a - top + depth)
        }
    }
}
