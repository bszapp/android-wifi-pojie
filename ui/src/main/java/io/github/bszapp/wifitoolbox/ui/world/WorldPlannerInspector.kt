package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection
import io.github.bszapp.wifitoolbox.contract.world.modules.ANDROID_CONTROL_SOURCE
import io.github.bszapp.wifitoolbox.contract.world.modules.warehouseKinds
import io.github.bszapp.wifitoolbox.contract.world.modules.logicCalculator.LogicCalculatorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicGeneratorConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.logicGenerator.LogicMatch
import io.github.bszapp.wifitoolbox.ui.world.modules.ModuleEditorSummary
import io.github.bszapp.wifitoolbox.ui.world.modules.worldModuleUis

// 只依赖场景给出的屏幕坐标。滚动和编辑留在操作层，不随相机倾斜。
@Composable
private fun MapBubble(at: Offset, desiredWidth: Dp, content: @Composable ColumnScope.() -> Unit) {
    val p = plannerPaint()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = minOf(desiredWidth, (maxWidth - 16.dp).coerceAtLeast(1.dp))
        val x = with(LocalDensity.current) { at.x.toDp() }
        val y = with(LocalDensity.current) { at.y.toDp() }
        if (x !in 0.dp..maxWidth || y !in 0.dp..maxHeight) return@BoxWithConstraints
        val gap = (plannerCellSize * .8f).coerceAtMost(maxHeight / 12)
        val above = y > maxHeight / 2
        val left = (x - width / 2).coerceIn(8.dp, (maxWidth - width - 8.dp).coerceAtLeast(8.dp))
        val tip = x.coerceIn(left + width * .09f, left + width * .91f)
        val edge = if (above) y - gap else y + gap
        val available = (if (above) edge else maxHeight - edge) - 6.dp
        val h = available.coerceIn(1.dp, 444.dp)
        Canvas(Modifier.matchParentSize()) {
            val end = Offset(tip.toPx(), edge.toPx())
            drawLine(p.paper, at, end, 4.dp.toPx())
            drawLine(p.accent, at, end, 1.8.dp.toPx())
            drawCircle(p.paper, 4.5.dp.toPx(), at)
            drawCircle(p.accent, 2.8.dp.toPx(), at)
        }
        val align = if (above) Alignment.BottomStart else Alignment.TopStart
        Column(Modifier.align(align).offset(left, if (above) edge - maxHeight else edge)
            .width(width).heightIn(max = h).panel(p, 18.dp, 9.dp)
            .pointerInput(Unit) { detectTapGestures {} }.verticalScroll(rememberScrollState())
            .padding(11.dp, 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp), content = content)
    }
}

@Composable
internal fun WorldPlannerInspector(editor: BeltEditorState, world: WorldSnapshot, at: Offset,
    busy: Boolean, browse: () -> Unit) {
    if (editor.previewActive || editor.wiring || editor.selecting && editor.candidates.isEmpty()) return
    val p = plannerPaint()
    if (editor.candidates.isNotEmpty()) {
        Box(Modifier.fillMaxSize().pointerInput(editor) { detectTapGestures { editor.dismissCandidates() } })
        MapBubble(at, 204.dp) {
            for (choice in editor.candidates) {
                Row(Modifier.fillMaxWidth().clickable { editor.chooseCandidate(choice) }.padding(7.dp),
                    horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
                    PlannerGlyph(choice.device?.kind, belt = choice.cell != null)
                    Caption(choice.device?.label ?: if (choice.pipe) "管线" else "传送带")
                }
            }
        }
        return
    }
    val hit = editor.selected ?: return
    val cell = hit.cell
    val device = hit.device
    val index = editor.sourceIndex
    val outlet = device?.configuration as? WorldConfiguration.Outlet
    val chooseOutlet = outlet != null && (editor.configuring || editor.activeSocket != null)
    val socket = editor.activeSocket
    val module = world.modules.find { it.id == device?.id }
    val width = when {
        index != null || chooseOutlet -> 234.dp
        cell != null -> 308.dp
        editor.configuring -> 352.dp
        else -> 280.dp
    }
    key(cell, device?.id, socket?.port, editor.configuring) {
        MapBubble(at, width) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PlannerGlyph(device?.kind, belt = cell != null, side = 23.dp)
                Spacer(Modifier.width(7.dp))
                val title = when {
                    cell != null -> if (editor.pipeHit) "管线" else "传送带"
                    chooseOutlet -> "选择取货口来源"
                    index != null -> "选择出口P${index + 1}来源"
                    socket != null -> "${device?.label}出口${socket.label ?: (socket.port.index + 1)}"
                    else -> device?.label.orEmpty()
                }
                Caption(title, Modifier.weight(1f), 14, bold = true)
                if (cell != null) Caption("共${editor.selectedRoute.size}节", Modifier.padding(end = 4.dp), 12, p.muted)
                if (!editor.readOnly) ToolIcon("topology", "查看拓扑结构", size = 34.dp, tint = p.accent, onClick = browse)
                ToolIcon("x", "关闭", size = 34.dp) { editor.select(null) }
            }
            if (editor.readOnly) {
                if (device != null) BlueprintProperties(device)
                return@MapBubble
            }
            when {
                cell != null -> {
                    val lineName = if (editor.pipeHit) "管线" else "传送带"
                    val tile = cell.worldCell()
                    val pipe = editor.pipeHit
                    val net = world.connections.firstOrNull { tile in (if (pipe) it.pipes else it.belts) }
                    val indexInNet = net?.let {
                        it.ports.size + if (pipe) it.belts.size + it.pipes.indexOf(tile) else it.belts.indexOf(tile)
                    }
                    FlowContents(net?.flows.orEmpty(), net?.loads.orEmpty().filter { it.index == indexInNet })
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ToolIcon("move", "移动本块$lineName", !busy, size = 34.dp) { editor.moveSelection() }
                        Action("删除本块$lineName", Modifier.weight(1f), p.error, !busy) { editor.removeSelectedBelt() }
                        Action("删除整条$lineName", Modifier.weight(1f), p.error, !busy) { editor.removeSelectedBeltComponent() }
                    }
                    CopyActions(editor, busy)
                }
                device != null -> {
                    if (socket != null) {
                        val selected = world.sockets.find { it.mapPort == socket.port }
                        val port = selected?.external
                        val net = world.connections.firstOrNull { port in it.ports }
                        val flows = net?.flows.orEmpty().filter {
                            selected?.direction != WorldModulePortDirection.OUTPUT || it.owner == port
                        }
                        FlowContents(flows, net?.loads.orEmpty().filter { it.index == net?.ports?.indexOf(port) })
                    }
                    if (device.kind in warehouseKinds) {
                        val live = device.id in editor.activeWarehouse
                        Caption(if (!live) "未接通源桩" else "已接通源桩", color = if (live) p.accent else p.error)
                        if (outlet != null && !chooseOutlet) Caption("来源，" + outlet.source.sourceLabel())
                    }
                    if (index != null || chooseOutlet) {
                        val sources = listOf(null, "", ANDROID_CONTROL_SOURCE) + world.interfaces.filter(String::isNotEmpty).distinct().sorted()
                        for (source in sources) {
                            val current = (if (index == null) outlet?.source else editor.draft.sources[index]) == source
                            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp))
                                .background(if (current) p.selected else p.paper)
                                .clickable(enabled = !busy) {
                                    if (index == null) editor.configure(device, WorldConfiguration.Outlet(source))
                                    else editor.chooseSource(index, source)
                                }.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Caption(source.sourceLabel(), Modifier.weight(1f), 13, if (current) p.accent else p.ink, current)
                                if (current) PlannerIcon("check", 16.dp, p.accent)
                            }
                        }
                        return@MapBubble
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Action(if (editor.configuring) "收起" else if (device.isCore) "选择出口" else "设备属性",
                            Modifier.weight(1f), p.accent) { editor.configuring = !editor.configuring }
                        Action("移动", Modifier.weight(.7f), p.ink, !busy) { editor.move(device) }
                        if (!device.isCore) Action("删除", Modifier.weight(.7f), p.error, !busy) { editor.removeSelection() }
                    }
                    if (module?.configuration is HotspotConfig && !editor.configuring) {
                        val navigator = io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator.current
                        Action("管理路由器", Modifier.fillMaxWidth(), p.accent, !busy) {
                            navigator.push(io.github.bszapp.wifitoolbox.ui.world.modules.RouterPage(module.id))
                        }
                    }
                    if (!device.isCore && !editor.configuring && socket == null) CopyActions(editor, busy)
                    if (editor.configuring) {
                        if (device.isCore) {
                            for (output in device.sockets().filter(BeltSocket::output)) {
                                val slot = output.port.index
                                Action("P${slot + 1}，${editor.draft.sources[slot].sourceLabel()}", Modifier.fillMaxWidth(), p.ink) {
                                    editor.sourceIndex = slot
                                    editor.configuring = false
                                }
                            }
                        } else if (module != null && !module.kind.external) {
                            val ui = worldModuleUis[module.kind]
                            ui?.EditorPresentation(module)?.let { ModuleEditorSummary(it) }
                            ui?.EditorProperties(module) { if (!busy) editor.configure(device, it) }
                            val recipes = module.kind.recipes
                            if (recipes.isNotEmpty()) Caption("配方", size = 13, color = p.muted, bold = true)
                            for (recipe in recipes) WorldRecipeRow(recipe, active = module.recipe == recipe)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BlueprintProperties(device: BeltDevice) {
    val p = plannerPaint()
    Caption("朝向${device.turns * 90}度", size = 12, color = p.muted)
    fun Set<FlowType>.labels() = joinToString("，") { it.label }.ifEmpty { "未选择类型" }
    when (val config = device.configuration) {
        is NetworkSegment -> {
            Caption(if (config.enabled) "下游网段" else "下游已关闭", bold = true)
            Caption(config.ipv4)
            Caption(config.ipv6, lines = 3)
        }
        is NetworkAccessConfig -> {
            Caption("接口名${config.interfaceName}", bold = true)
        }
        is NetworkConverterConfig -> {
            Caption(if (config.enabled) "下游网段" else "下游已关闭", bold = true)
            Caption("目标UID${config.uid}", bold = true)
            Caption(config.ipv4)
            Caption(config.ipv6, lines = 3)
        }
        is HotspotConfig -> {
            Caption(if (config.fixed) "上游固定IP" else "上游自动分配", bold = true)
            if (config.fixed) {
                if (config.requestedV4.isNotEmpty()) Caption(config.requestedV4)
                if (config.requestedV6.isNotEmpty()) Caption(config.requestedV6, lines = 2)
            }
            for ((i, range) in config.outputs.withIndex()) {
                Caption("输出L${i+1}" + if (range.enabled) "" else "已关闭", bold = true)
                if (range.enabled) {
                    Caption(range.ipv4)
                    Caption(range.ipv6, lines = 2)
                }
            }
            for (ap in config.accessPoints) {
                Caption(ap.input + "，" + ap.ssid + if (ap.segment.enabled) "" else "已关闭", bold = true)
                Caption("${ap.band.title}，信道${ap.channel}，${ap.auth.title}", lines = 2)
                Caption(ap.segment.ipv4)
                Caption(ap.segment.ipv6, lines = 2)
            }
            for (rule in config.forwards)
                Caption("${rule.protocol}${rule.external}转发至${rule.destination}，端口${rule.internalPort}", lines = 3)
        }
        is WorldConfiguration.Filter -> Caption("允许通过，" + config.types.labels(), lines = 4)
        is WorldConfiguration.Valve -> Caption(config.limit?.let { "需求限额$it" } ?: "不限需求")
        is LogicGeneratorConfiguration -> {
            val match = when (config.match) {
                LogicMatch.ANY -> "任意"
                LogicMatch.ALL -> "全部"
                LogicMatch.EXACT -> "严格"
            }
            Caption("${match}匹配，" + config.types.labels(), lines = 4)
        }
        is LogicCalculatorConfiguration -> {
            for ((index, row) in config.rows.withIndex()) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Caption("A${index / 2}", color = p.muted)
                    Caption("B${index % 2}", color = p.muted)
                    Caption(if (row.c) "C1" else "C0", color = if (row.c) p.accent else p.ink, bold = row.c)
                    Caption(if (row.d) "D1" else "D0", color = if (row.d) p.accent else p.ink, bold = row.d)
                }
            }
        }
        else -> Unit
    }
}

@Composable
private fun CopyActions(editor: BeltEditorState, busy: Boolean) {
    val p = plannerPaint()
    val enabled = !busy && editor.canDuplicate
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Action("复制", Modifier.weight(1f), p.ink, enabled) { editor.copySelection() }
        Action("保存蓝图", Modifier.weight(1f), p.accent, enabled) { editor.menu = PlannerMenu.SaveBlueprint }
    }
}

private fun String?.sourceLabel() = when (this) {
    null -> "未选择"
    "" -> "系统WiFi管理"
    ANDROID_CONTROL_SOURCE -> "Android网络控制"
    else -> this
}

@Composable
private fun Action(label: String, modifier: Modifier, color: Color, enabled: Boolean = true, click: () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(color.copy(alpha = .085f))
        .clickable(enabled = enabled, onClick = click).heightIn(min = 38.dp).padding(4.dp),
        contentAlignment = Alignment.Center) {
        Caption(label, size = 12, color = if (enabled) color else plannerPaint().rim, bold = true, lines = 2, center = true)
    }
}

@Composable
internal fun FlowContents(flows: List<WorldBeltFlow>, loads: List<WorldPathLoad>? = null) {
    val p = plannerPaint()
    Column(Modifier.fillMaxWidth().background(p.board, RoundedCornerShape(12.dp)).padding(9.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (flows.isEmpty()) Caption("暂无数据流", size = 12, color = p.muted)
        for (flow in flows) {
            val local = loads?.firstOrNull { it.flowId == flow.id }
            val supplied = if (loads == null) flow.supplyCount else local?.supplies ?: 0
            val tint = if (supplied > 0) p.live else p.accent
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.width(4.dp).height(30.dp).background(tint, CircleShape))
                Column(Modifier.weight(1f)) {
                    Caption(flow.name.ifBlank { flow.type.label }, size = 13, bold = true, lines = 2)
                    Caption("${flow.type.label}#${flow.id}", size = 11, color = p.muted)
                    if (loads != null) Caption("本段需求${local?.demands ?: 0}，供给$supplied", size = 12, color = tint, bold = true)
                    Caption("整体需求${flow.demandCount}，供给${flow.supplyCount}", size = 12, color = p.muted)
                }
            }
        }
    }
}
