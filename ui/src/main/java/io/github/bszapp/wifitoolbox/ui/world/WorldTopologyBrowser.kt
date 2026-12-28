package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import io.github.bszapp.wifitoolbox.contract.world.modules.WorldModulePortDirection.*
import kotlin.math.*

private enum class Shape { Module, Valve, Potential, Port, Terminal }
private data class Node(
    val key: String, val shape: Shape, val name: String, val caption: String,
    val info: String, val flows: List<WorldBeltFlow> = emptyList(),
)
private data class Link(val from: String, val to: String, val directed: Boolean, val signal: Signal) {
    fun other(key: String) = if (from == key) to else from
}
private class Diagram {
    val nodes = linkedMapOf<String, Node>()
    val links = linkedSetOf<Link>()
    val adjacent = mutableMapOf<String, MutableList<Link>>()
    fun add(node: Node) { nodes[node.key] = node }
    fun connect(from: String, to: String, directed: Boolean, signal: Signal) {
        val edge = Link(from, to, directed, signal)
        if (!links.add(edge)) return
        adjacent.getOrPut(from) { mutableListOf() }.add(edge)
        adjacent.getOrPut(to) { mutableListOf() }.add(edge)
    }
}

private fun WorldCell.at() = "($x,$y)"
private fun WorldPort.pin() = (if (side == WorldPortSide.LEFT) "L" else "R") + (index + 1)
private fun WorldSocketView.pin() = when (direction) {
    INPUT -> "输入"
    OUTPUT -> "输出"
    LINE -> "无向"
} + portId.uppercase()

/** 图上只使用世界给出的电位、阀两端及物理边。无向口保留无箭头线，桥的两路各自成图。 */
private class Topology(val world: WorldSnapshot) {
    private val modules = world.modules.associateBy { it.id }
    private val sockets = world.sockets.associateBy { it.mapPort }
    private val gates = world.valves.associateBy { it.id }
    private val byPort = buildMap { for (p in world.connections) for (port in p.ports) put(port, p) }
    private val byCell = buildMap { for (p in world.connections) for (cell in p.belts) put(cell, p) }
    val network = Diagram()
    val potentials = world.connections.associateBy { it.id }
    private val firstByModule = mutableMapOf<Long, String>()
    private val terminals = mutableMapOf<WorldPort, String>()
    private fun types(module: WorldModule?, port: WorldModulePort): String {
        val contract = module?.let { worldModuleContract(it.kind) } ?: return "未分配"
        if (port.direction == LINE) return "不限类型"
        val types = linkedSetOf<FlowType>()
        for (recipe in contract.recipes) {
            if (port.direction == INPUT) {
                for (need in recipe.requirements) if (need.inputPort == port.id ||
                    need.inputPort == null && contract.inputPorts.size == 1) types += need.type
            } else {
                for ((i, type) in recipe.outputs.withIndex()) {
                    val id = recipe.outputPorts.getOrNull(i)
                    if (id == port.id || id == null && contract.outputPorts.size == 1) types += type
                }
            }
        }
        return types.joinToString("、") { it.label }.ifEmpty { "未指定类型" }
    }
    private fun name(id: Long) = if (id == 0L) "协议核心" else (modules[id]?.name ?: "设备") + "#$id"
    fun portName(port: WorldPort): String {
        val valve = gates[port.moduleId]
        return if (valve != null) (if (valve.mapPort == null) "手动阀" else "自动阀") + "#${valve.id}" +
            if (valve.input == port) "入口" else "出口"
        else "${name(port.moduleId)}/${port.pin()}"
    }

    init {
        for (p in world.connections) {
            val caption = if (p.belts.isNotEmpty()) "${p.belts.size}节带" else "${p.ports.size}个端口"
            network.add(Node(p.id, Shape.Potential, "电位${p.id}", "$caption，${p.flows.size}条流",
                "${p.ports.size}个端口，${p.belts.size}节带", p.flows))
        }
        for (v in world.valves) {
            val a = byPort.getValue(v.input)
            val b = byPort.getValue(v.output)
            val socket = sockets[v.mapPort]
            val key = "V${v.id}"
            val title = if (socket == null) "手动阀#${v.id}" else "自动阀#${v.id}"
            val caption = socket?.let { it.pin() + "/" + it.mapPort.pin() } ?: "输入IN/输出OUT"
            val origin = socket?.let { "${name(it.mapPort.moduleId)}的${it.pin()}${it.cell.at()}" } ?: (v.limit?.let { "每条流限额$it" } ?: "不限需求")
            val output = b.flows.filter { it.owner == v.output }
            network.add(Node(key, Shape.Valve, title, caption, "$origin，${a.id}到${b.id}", output))
            network.connect(a.id, key, true, a.flows.signal())
            network.connect(key, b.id, true, output.signal())
            if (socket == null) firstByModule[v.id] = key
        }
        val groups = world.sockets.groupBy { it.logical.moduleId }
        for (id in listOf(0L) + modules.keys) {
            if (id in gates) continue
            val module = modules[id]
            val pins = groups[id].orEmpty()
            val at = module?.let { WorldCell(it.x, it.y) } ?: world.corePlacement.let { WorldCell(it.x, it.y) }
            val bridge = module?.kind == LogisticsBridgeModule.kind
            val parts = if (bridge) pins.groupBy { if (it.outward.dx != 0) "横向" else "纵向" } else mapOf("" to pins)
            for ((lane, part) in parts) {
                val key = "M$id$lane"
                firstByModule.getOrPut(id) { key }
                val label = when {
                    module?.coreOwned == true -> "核心来源"
                    bridge -> lane + at.at()
                    else -> at.at()
                }
                network.add(Node(key, Shape.Module, name(id), label, "$label，${part.size}个地图口"))
                val contract = module?.let { worldModuleContract(it.kind) }
                val definitions = contract?.ports?.associateBy { WorldPort(id, it.side, contract.physicalPortIndex(it.id)) }.orEmpty()
                val logical = part.groupBy { it.logical }.toMutableMap()
                if (module?.coreOwned == true) for (port in definitions.keys) logical.putIfAbsent(port, emptyList())
                for ((port, physical) in logical) {
                    val potential = byPort[port] ?: continue
                    val sample = physical.firstOrNull()
                    val definition = definitions[port] ?: sample?.let { WorldModulePort(it.portId, it.direction, port.side) } ?: continue
                    val direction = definition.direction
                    val type = types(module, definition)
                    val tag = when (direction) { INPUT -> "输入"; OUTPUT -> "输出"; LINE -> "无向" }
                    val label = tag + when (definition.id) {
                        "north" -> "上"
                        "south" -> "下"
                        "west" -> "左"
                        "east" -> "右"
                        else -> definition.id.uppercase()
                    }
                    val pin = "T$id/${port.pin()}"
                    terminals[port] = pin
                    val markers = physical.joinToString("、") { if (it.mapPort.moduleId == 0L) it.portId else it.mapPort.pin() }
                    val info = "${name(id)}的$label，$type，电位${potential.id}" + if (markers.isEmpty()) "" else "，地图口$markers"
                    network.add(Node(pin, Shape.Port, label, type, info, potential.flows))
                    val exit = direction == OUTPUT || direction == LINE && port.side == WorldPortSide.RIGHT
                    val (from, to) = if (exit) key to potential.id else potential.id to key
                    val state = potential.flows.signal()
                    network.connect(from, pin, direction != LINE, state)
                    network.connect(pin, to, direction != LINE, state)
                }
            }
        }
    }

    fun initial(id: Long?, cell: WorldCell?, port: WorldPort?): String? {
        val socket = sockets[port]
        if (socket != null) {
            val gate = gates[socket.external.moduleId]
            if (gate != null) return "V${gate.id}"
        }
        return byCell[cell]?.id ?: firstByModule[id]
    }

    // 展开单个电位时显示每条真实物理边，包括模块内合并的口和相邻带格。
    fun physical(p: WorldPotentialView): Diagram {
        val diagram = Diagram()
        for (node in network.nodes.values) if (node.key != p.id) diagram.add(node)
        for (edge in network.links) if (p.id != edge.from && p.id != edge.to) {
            diagram.connect(edge.from, edge.to, edge.directed, edge.signal)
        }
        val keys = mutableMapOf<WorldPhysicalEndpoint, String>()
        fun add(endpoint: WorldPhysicalEndpoint, title: String, sub: String) {
            val key = "E${keys.size}"
            keys[endpoint] = key
            diagram.add(Node(key, Shape.Terminal, title, sub, "$title，$sub，电位${p.id}", p.flows))
        }
        for (port in p.ports) {
            val socket = sockets[port] ?: sockets[gates[port.moduleId]?.mapPort]
            add(WorldPhysicalEndpoint.Port(port), portName(port), socket?.let { it.pin() + it.cell.at() } ?: port.pin())
        }
        for (port in p.ports) {
            val gate = gates[port.moduleId]
            val owner = if (gate == null) terminals[port] ?: continue else "V${gate.id}"
            val terminal = keys.getValue(WorldPhysicalEndpoint.Port(port))
            for (link in network.adjacent[p.id].orEmpty()) if (link.other(p.id) == owner) {
                if (gate != null && (gate.input == port) != (link.to == owner)) continue
                if (link.from == owner) diagram.connect(owner, terminal, link.directed, link.signal)
                else diagram.connect(terminal, owner, link.directed, link.signal)
            }
        }
        for (tile in p.belts) add(WorldPhysicalEndpoint.Belt(tile), "传送带", tile.at())
        for (edge in world.physicalConnections) {
            val a = keys[edge.first] ?: continue
            val b = keys[edge.second] ?: continue
            diagram.connect(a, b, false, p.flows.signal())
        }
        return diagram
    }
}

private const val nodeW = 134f
private const val nodeH = 52f
private fun Offset.nodeBox() = Rect(this - Offset(nodeW / 2, nodeH / 2), Size(nodeW, nodeH))

/** 对整张图分层。布局只取决于结构，不随流状态、点选或相机移动变化。 */
private class Chart(diagram: Diagram, val vertical: Boolean) {
    val points = linkedMapOf<String, Offset>()
    val bounds: Rect
    init {
        val pending = diagram.nodes.keys.toMutableSet()
        val run = if (vertical) 90f else 194f
        val gap = if (vertical) nodeW + 18f else nodeH + 26f
        val parts = mutableListOf<List<List<String>>>()
        while (pending.isNotEmpty()) {
            val component = linkedSetOf<String>()
            val queue = ArrayDeque<String>()
            queue.add(pending.first())
            while (queue.isNotEmpty()) {
                val at = queue.removeFirst()
                if (!pending.remove(at)) continue
                component += at
                for (link in diagram.adjacent[at].orEmpty()) {
                    if (link.other(at) in pending) queue.add(link.other(at))
                }
            }
            // 弱连通分量内优先顺着有向流排布，存在环时只为排版选起点，保留所有回边。
            val incoming = component.associateWith { key -> diagram.adjacent[key].orEmpty().count { it.to == key } }.toMutableMap()
            val ranks = mutableMapOf<String, Int>()
            for ((key, count) in incoming) if (count == 0) queue.add(key)
            while (incoming.isNotEmpty()) {
                if (queue.isEmpty()) queue.add(incoming.keys.first())
                val at = queue.removeFirst()
                if (incoming.remove(at) == null) continue
                for (edge in diagram.adjacent[at].orEmpty()) {
                    val next = edge.to
                    if (edge.from != at || next !in incoming) continue
                    ranks[next] = max(ranks[next] ?: 0, (ranks[at] ?: 0) + 1)
                    val count = incoming.getValue(next) - 1
                    incoming[next] = count
                    if (count == 0) queue.add(next)
                }
            }
            // 将没有前驱的短支路靠近它们的接入点。
            for (key in component.sortedByDescending { ranks[it] ?: 0 }) {
                val links = diagram.adjacent[key].orEmpty()
                val next = links.filter { it.from == key }.minOfOrNull { ranks[it.to] ?: 0 } ?: continue
                ranks[key] = max(ranks[key] ?: 0, next - 1)
            }
            val columns = component.groupBy { ranks[it] ?: 0 }.toSortedMap().values.map { it.toMutableList() }
            val order = mutableMapOf<String, Float>()
            // 用相邻列重心调整分叉顺序。每个模块的不同输入、输出仍有各自的终点。
            repeat(4) { pass ->
                val sequence = if (pass % 2 == 0) columns else columns.asReversed()
                order.clear()
                for (column in sequence) {
                    val center = column.associateWith { at ->
                        val neighbors = diagram.adjacent[at].orEmpty().mapNotNull { order[it.other(at)] }
                        if (neighbors.isEmpty()) 0f else neighbors.sum() / neighbors.size
                    }
                    column.sortBy { center.getValue(it) }
                    for ((i, key) in column.withIndex()) order[key] = i - (column.size - 1) / 2f
                }
            }
            parts += columns
        }
        val longest = parts.maxOfOrNull { it.size } ?: 1
        var along = 0f
        var cross = 0f
        var band = 0f
        for (columns in parts.sortedByDescending { it.sumOf(List<String>::size) }) {
            if (along + columns.size > max(6, longest)) {
                cross += band + .75f
                along = 0f
                band = 0f
            }
            val span = columns.maxOf(List<String>::size).toFloat()
            for ((rank, nodes) in columns.withIndex()) for ((i, key) in nodes.withIndex()) {
                val a = (along + rank) * run
                val b = (cross + (span - nodes.size) / 2f + i) * gap
                points[key] = if (vertical) Offset(b, a) else Offset(a, b)
            }
            along += columns.size + .5f
            band = max(band, span)
        }
        bounds = if (points.isEmpty()) Offset.Zero.nodeBox() else Rect(
            points.values.minOf { it.x } - nodeW / 2, points.values.minOf { it.y } - nodeH / 2,
            points.values.maxOf { it.x } + nodeW / 2, points.values.maxOf { it.y } + nodeH / 2,
        )
    }
}

private data class Viewport(val position: Offset, val scale: Float) {
    fun transform(pixel: Offset, pan: Offset, ratio: Float): Viewport {
        val next = (scale * ratio).coerceIn(.025f, 3.6f)
        return Viewport(position + pixel / scale - (pixel + pan) / next, next)
    }
}

private fun DrawScope.drawLink(start: Offset, end: Offset, vertical: Boolean, link: Link, p: PlannerPaint, focus: Boolean) {
    val axis = if (vertical) Offset(0f, 1f) else Offset(1f, 0f)
    val dir = if (vertical) (end.y - start.y).sign else (end.x - start.x).sign
    val normal = if (dir == 0f) axis else axis * dir
    val pad = if (vertical) nodeH / 2 else nodeW / 2
    val a = start + normal * pad
    val b = end - normal * pad
    val long = abs(if (vertical) end.y - start.y else end.x - start.x) > if (vertical) 91f else 195f
    val forward = if (dir == 0f) normal * 26f else normal * (if (vertical) 22f else 32f)
    val path = Path().apply {
        moveTo(a.x, a.y)
        if (long) {
            // 跨层回边经节点之间的通道转向，避免穿过中间的节点。
            val x = a + normal * 12f
            val y = b - normal * 12f
            val side = normal.turn(1) * (if (vertical) nodeW * .56f else nodeH * .69f)
            lineTo(x.x, x.y)
            lineTo(x.x + side.x, x.y + side.y)
            lineTo(y.x + side.x, y.y + side.y)
            lineTo(y.x, y.y)
            lineTo(b.x, b.y)
        } else {
            val x = a + forward
            val y = b - forward * (if (dir == 0f) -1f else 1f)
            cubicTo(x.x, x.y, y.x, y.y, b.x, b.y)
        }
    }
    val color = p.color(link.signal)
    val w = if (focus) 3.2f else 2.1f
    val dash = if (link.signal == Signal.Idle) PathEffect.dashPathEffect(floatArrayOf(5f, 4f)) else null
    drawPath(path, p.board, style = Stroke(w + 3f))
    drawPath(path, color, style = Stroke(w, cap = StrokeCap.Round, pathEffect = dash))
    if (link.directed) {
        val base = b - normal * (if (dir == 0f) -9f else 9f)
        val side = normal.turn(1) * 4.8f
        drawPath(Path().apply {
            moveTo(b.x, b.y)
            lineTo(base.x + side.x, base.y + side.y)
            lineTo(base.x - side.x, base.y - side.y)
            close()
        }, color)
    } else {
        drawCircle(color, 3.6f, a)
        drawCircle(color, 3.6f, b)
    }
}

private fun DrawScope.drawNode(at: Offset, node: Node, selected: Boolean, p: PlannerPaint, measurer: TextMeasurer) {
    val box = at.nodeBox()
    val valve = node.shape == Shape.Valve
    val module = node.shape == Shape.Module
    val pin = node.shape == Shape.Port
    val fill = when {
        module -> p.accent
        selected -> lerp(p.paper, p.accent, .13f)
        valve -> lerp(p.paper, p.accent, .055f)
        pin -> lerp(p.paper, p.accent, .11f)
        else -> p.paper
    }
    val edge = if (node.flows.isEmpty()) p.rim else p.color(node.flows.signal())
    val radius = CornerRadius(when { valve -> 26f; module -> 11f; else -> 6f })
    if (selected) drawRoundRect(p.accent, box.topLeft - Offset(4f, 4f), Size(box.width + 8f, box.height + 8f),
        CornerRadius(radius.x + 4f), style = Stroke(2.4f))
    drawRoundRect(fill, box.topLeft, box.size, radius)
    drawRoundRect(if (module || selected) p.accent else edge, box.topLeft, box.size, radius, style = Stroke(if (selected) 2f else 1.3f))
    if (valve) {
        val pivot = box.centerLeft + Offset(17f, 0f)
        drawCircle(edge, 9f, pivot, style = Stroke(1.4f))
        drawPath(Path().apply {
            moveTo(pivot.x - 3f, pivot.y - 5f)
            lineTo(pivot.x + 4f, pivot.y)
            lineTo(pivot.x - 3f, pivot.y + 5f)
            close()
        }, edge)
    } else if (pin) {
        drawCircle(p.accent, 4f, box.centerLeft + Offset(10f, 0f), style = Stroke(2f))
    } else if (!module) drawRoundRect(edge, box.topLeft + Offset(5f, 7f), Size(4f, 38f), CornerRadius(2f))
    fun line(text: String, y: Float, size: Float, color: Color, bold: Boolean) {
        val layout = measurer.measure(text, TextStyle(color = color, fontSize = size.toSp(),
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal),
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
            constraints = Constraints(maxWidth = if (valve) 94 else 111))
        val center = at + Offset(if (valve) 10f else if (module) 0f else 3f, y)
        drawText(layout, topLeft = center - Offset(layout.size.width / 2f, layout.size.height / 2f))
    }
    line(node.name, -9f, 13.6f, if (module) p.paper else p.ink, true)
    line(node.caption, 10f, 11.4f, if (module) p.paper else p.muted, false)
}

@Composable
internal fun WorldTopologyBrowser(world: WorldSnapshot, selectedId: Long?, cell: WorldCell?,
    selectedPort: WorldPort? = null, insets: PaddingValues = PaddingValues(0.dp), close: () -> Unit) {
    val topology = remember(world) { Topology(world) }
    val p = plannerPaint()
    val initial = topology.initial(selectedId, cell, selectedPort)
    var picked by remember { mutableStateOf(initial) }
    var expanded by remember { mutableStateOf<String?>(null) }
    val potential = topology.potentials[expanded]
    val diagram = remember(topology, potential) { if (potential == null) topology.network else topology.physical(potential) }
    val selected = picked?.takeIf { it in diagram.nodes }
    val node = diagram.nodes[selected]
    val measurer = rememberTextMeasurer(cacheSize = 120)
    fun goBack() {
        if (expanded == null) close() else {
            picked = expanded
            expanded = null
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(p.board)) {
        val vertical = maxHeight > maxWidth
        val graph = remember(diagram.nodes.keys.toList(), diagram.links.map { it.from to it.to }, vertical) { Chart(diagram, vertical) }
        val density = androidx.compose.ui.platform.LocalDensity.current
        val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
        val width = maxWidth - insets.calculateLeftPadding(direction) - insets.calculateRightPadding(direction)
        val height = maxHeight - insets.calculateTopPadding() - insets.calculateBottomPadding()
        val center = with(density) { Offset((insets.calculateLeftPadding(direction) + width / 2).toPx(),
            (insets.calculateTopPadding() + height / 2 - 26.dp).toPx()) }
        val framed = Viewport(graph.bounds.center, minOf(1.26f, (width.value - 30f) / graph.bounds.width,
            (height.value - 198f) / graph.bounds.height).coerceAtLeast(.025f))
        var camera by remember(graph.points, width, height, vertical) {
            val anchor = if (potential != null) graph.points["E0"] else graph.points[selected]
            mutableStateOf(if (anchor == null) framed else Viewport(anchor, if (width < 500.dp) .77f else 1f))
        }
        val factorPx = density.density
        fun zoom(point: Offset, pan: Offset, factor: Float) {
            camera = camera.transform((point - center) / factorPx, pan / factorPx, factor)
        }
        Canvas(Modifier.fillMaxSize().clipToBounds().semantics {
            contentDescription = "只读拓扑图，${graph.points.size}个节点，${diagram.links.size}条连线"
        }.pointerInput(graph.points, center, factorPx) {
            detectTransformGestures { at, pan, ratio, _ -> zoom(at, pan, ratio) }
        }.pointerInput(graph.points, center, factorPx) {
            detectTapGestures(onDoubleTap = { at ->
                val hit = camera.position + (at - center) / (factorPx * camera.scale)
                camera = if (camera.scale > 1.4f) framed else Viewport(hit, 1.45f)
            }) { at ->
                val hit = camera.position + (at - center) / (factorPx * camera.scale)
                picked = graph.points.entries.firstOrNull { hit in it.value.nodeBox() }?.key
            }
        }.pointerInput(center, factorPx) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type != PointerEventType.Scroll) continue
                    val pointer = event.changes.firstOrNull() ?: continue
                    zoom(pointer.position, Offset.Zero, 1.15f.pow(-pointer.scrollDelta.y))
                    pointer.consume()
                }
            }
        }) {
            val unit = factorPx * camera.scale
            val origin = center - camera.position * unit
            drawMapGrid(p, origin, 24f * unit.coerceAtLeast(.8f * factorPx))
            val visible = Rect(-origin / unit, (Offset(size.width, size.height) - origin) / unit).inflate(86f)
            withTransform({ translate(origin.x, origin.y); scale(unit, unit, Offset.Zero) }) {
                for (link in diagram.links) {
                    val a = graph.points.getValue(link.from)
                    val b = graph.points.getValue(link.to)
                    if (max(a.x, b.x) < visible.left || min(a.x, b.x) > visible.right ||
                        max(a.y, b.y) < visible.top || min(a.y, b.y) > visible.bottom) continue
                    drawLink(a, b, vertical, link, p, selected == link.from || selected == link.to)
                }
                for ((key, pos) in graph.points) if (pos in visible) {
                    drawNode(pos, diagram.nodes.getValue(key), selected == key, p, measurer)
                }
            }
        }
        Box(Modifier.fillMaxSize().padding(insets).padding(10.dp)) {
            Row(Modifier.align(Alignment.TopStart).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToolCluster {
                    ToolIcon("back", "返回", onClick = ::goBack)
                    Caption(if (potential == null) "拓扑结构" else "${potential.id}物理连线", Modifier.padding(end = 14.dp), 14, bold = true)
                }
                Spacer(Modifier.weight(1f))
                if (width >= 680.dp) SignalLegend(Modifier.panel(p).padding(12.dp, 9.dp))
                ToolCluster {
                    ToolIcon("locate", "定位选中节点", selected != null, size = 39.dp) {
                        selected?.let { camera = Viewport(graph.points.getValue(it), 1.15f) }
                    }
                    Caption("查看全图", Modifier.clickable { camera = framed }.padding(10.dp, 10.dp), 13, p.accent, true)
                }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Caption("${graph.points.size}个节点，${diagram.links.size}条连线", Modifier.weight(1f), 11, p.muted)
                    ToolCluster {
                        ToolIcon("minus", "缩小", size = 36.dp) { zoom(center, Offset.Zero, .8f) }
                        Caption("${(camera.scale * 100).roundToInt()}%", Modifier.clickable { camera = framed }.padding(4.dp), 12, p.muted)
                        ToolIcon("plus", "放大", size = 36.dp) { zoom(center, Offset.Zero, 1.25f) }
                        ToolIcon("maximize", "适应画布", size = 36.dp) { camera = framed }
                    }
                }
                if (node != null) {
                    key(node.key) {
                        var details by remember { mutableStateOf(false) }
                        Column(Modifier.widthIn(max = 540.dp).fillMaxWidth().panel(p, 16.dp)
                            .heightIn(max = maxOf(60.dp, height * .34f)).verticalScroll(rememberScrollState()).padding(10.dp, 7.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Column(Modifier.weight(1f).clickable { details = !details }) {
                                    Caption(node.name, size = 14, bold = true)
                                    Caption(node.info, size = 11, color = p.muted, lines = 2)
                                }
                                if (node.shape == Shape.Potential) {
                                    Caption("展开连线", Modifier.clip(RoundedCornerShape(10.dp)).clickable {
                                        expanded = node.key
                                        picked = null
                                    }.background(p.selected).padding(9.dp, 8.dp), 12, p.accent, true)
                                }
                                ToolIcon("locate", "以此为中心", size = 34.dp) {
                                    camera = Viewport(graph.points.getValue(node.key), maxOf(1f, camera.scale))
                                }
                                if (node.shape != Shape.Module) ToolIcon("chevron-down", "查看流", active = details, size = 34.dp) { details = !details }
                                ToolIcon("x", "取消选择", size = 34.dp) { picked = null }
                            }
                            if (details && node.shape != Shape.Module) {
                                FlowContents(node.flows)
                                for (flow in node.flows) {
                                    val copy = flow.copiedFrom?.let { "，复制自#$it" }.orEmpty()
                                    Caption("流#${flow.id}来自${topology.portName(flow.owner)}$copy", size = 12, color = p.muted, lines = 2)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
