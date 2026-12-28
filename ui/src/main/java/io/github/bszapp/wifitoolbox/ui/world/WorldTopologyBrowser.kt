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
        if (module.kind == ControlValveModule.kind && port.id == "logic") return FlowType.LOGIC.label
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

    // 同一设备上已经合并到同一电位的无向端口合用一个标记。展开后仍按物理口逐一接线。
    fun grouped(source: Diagram): Diagram {
        val result = Diagram()
        val merged = mutableMapOf<String, Pair<String, String>>()
        for (node in source.nodes.values) {
            if (node.shape != Shape.Port) continue
            val links = source.adjacent[node.key].orEmpty()
            if (links.size != 2 || links.any { it.directed }) continue
            val ends = links.mapNotNull { source.nodes[it.other(node.key)] }
            val module = ends.firstOrNull { it.shape == Shape.Module } ?: continue
            val potential = ends.firstOrNull { it.shape == Shape.Potential } ?: continue
            merged[node.key] = module.key to potential.key
        }
        for (node in source.nodes.values) if (node.key !in merged) result.add(node)
        for (edge in source.links) if (edge.from !in merged && edge.to !in merged) {
            result.connect(edge.from,edge.to,edge.directed,edge.signal)
        }
        for ((ends, pins) in merged.keys.groupBy { merged.getValue(it) }) {
            val (module,potential) = ends
            val list = pins.map { source.nodes.getValue(it) }
            val pin = list.first()
            val caption = "无向" + list.joinToString("、") { it.name.removePrefix("无向") }
            val state = pin.flows.signal()
            val device = source.nodes.getValue(module)
            val combined = source.adjacent[module].orEmpty().size == pins.size
            if (combined) {
                result.add(device.copy(caption = if (device.caption.startsWith("(")) caption else device.caption.take(2) + caption,
                    info = device.info + "，" + caption + "，电位" + potential))
                result.connect(potential,module,false,state)
            } else {
                result.add(pin.copy(name = caption, info = list.joinToString("，") { it.info }))
                val exit = source.adjacent[pin.key].orEmpty().any { it.from == module }
                result.connect(if (exit) module else potential,pin.key,false,state)
                result.connect(pin.key,if (exit) potential else module,false,state)
            }
        }
        return result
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

private val Node.size: Size get() = when (shape) {
    Shape.Module -> Size(134f, 48f)
    Shape.Port -> Size(136f, if (caption.length > 11) 60f else 42f)
    Shape.Valve -> Size(116f, 38f)
    Shape.Potential -> Size(88f, 34f)
    Shape.Terminal -> Size(142f, 44f)
}
private fun Node.box(at: Offset) = Rect(at - Offset(size.width, size.height) * .5f, size)
private data class Route(val points: List<Offset>, val bounds: Rect)

/** 实际电位只排一次。长边在途经的每一层占一个窄通道，不让线穿过节点。 */
private class Chart(diagram: Diagram, val vertical: Boolean) {
    val points = linkedMapOf<String, Offset>()
    val paths = mutableMapOf<Pair<String,String>, Route>()
    val bounds: Rect
    private fun axes(a: Float, b: Float) = if (vertical) Offset(b, a) else Offset(a, b)
    private fun Offset.along() = if (vertical) y else x
    private fun Offset.cross() = if (vertical) x else y

    init {
        val sizes = diagram.nodes.mapValues { it.value.size.let { size -> Offset(size.width,size.height) } }
        fun half(key: String) = (sizes[key]?.cross() ?: 4f) * .5f
        val pending = diagram.nodes.keys.toMutableSet()
        val parts = mutableListOf<Pair<Offset,Map<String,Offset>>>()
        val tracks = mutableMapOf<Pair<String,String>,List<String>>()
        var serial = 0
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
            val edges = component.flatMap { key -> diagram.adjacent[key].orEmpty().filter { it.from == key } }
            // 仅为环路选一个排版顺序。箭头始终沿真实的阀输入到输出。
            val incoming = component.associateWith { key -> diagram.adjacent[key].orEmpty().count { it.to == key } }.toMutableMap()
            val ranks = component.associateWith { 0 }.toMutableMap()
            val sorted = mutableListOf<String>()
            for ((key, count) in incoming) if (count == 0) queue.add(key)
            while (incoming.isNotEmpty()) {
                if (queue.isEmpty()) queue.add(incoming.minBy { it.value }.key)
                val at = queue.removeFirst()
                if (incoming.remove(at) == null) continue
                sorted += at
                for (edge in diagram.adjacent[at].orEmpty()) {
                    val next = edge.to
                    if (edge.from != at || next !in incoming) continue
                    ranks[next] = max(ranks.getValue(next), ranks.getValue(at) + 1)
                    val count = incoming.getValue(next) - 1
                    incoming[next] = count
                    if (count == 0) queue.add(next)
                }
            }
            for (key in sorted.asReversed()) {
                val r = ranks.getValue(key)
                val next = diagram.adjacent[key].orEmpty().filter { it.from == key }
                    .map { ranks.getValue(it.to) }.filter { it > r }.minOrNull() ?: continue
                ranks[key] = next - 1
            }
            val columns = List(ranks.values.max() + 1) { mutableListOf<String>() }
            for ((key, rank) in ranks) columns[rank].add(key)
            val neighbors = mutableMapOf<String,MutableList<String>>()
            for (link in edges) {
                val left = ranks.getValue(link.from)
                val right = ranks.getValue(link.to)
                val chain = mutableListOf(link.from)
                for (i in 1 until abs(right-left)) {
                    val virtual = "@${serial++}"
                    columns[left + i * (right-left).sign].add(virtual)
                    chain += virtual
                }
                chain += link.to
                tracks[link.from to link.to] = chain
                for ((a,b) in chain.zipWithNext()) {
                    neighbors.getOrPut(a) { mutableListOf() }.add(b)
                    neighbors.getOrPut(b) { mutableListOf() }.add(a)
                }
            }
            val offsets = mutableMapOf<String,Float>()
            for (col in columns) for ((i,key) in col.withIndex()) offsets[key] = (i - (col.size-1)*.5f) * 56f
            // 双向扫层。把发生碰撞的相邻节点视作一组，按各自宽度平摊位移。
            repeat(12) { pass ->
                val seen = hashSetOf<String>()
                for (column in if (pass % 2 == 0) columns else columns.asReversed()) {
                    val desired = column.associateWith { at ->
                        val linked = neighbors[at].orEmpty().filter { it in seen }.map { offsets.getValue(it) }
                        if (linked.isEmpty()) offsets.getValue(at) else linked.sum() / linked.size
                    }
                    if (pass < 8) column.sortBy { desired.getValue(it) }
                    var prev = 0f
                    val base = FloatArray(column.size)
                    val runs = mutableListOf<Pair<Float,Int>>()
                    for ((i,key) in column.withIndex()) {
                        base[i] = prev + half(key)
                        prev = base[i] + half(key) + if (vertical) 15f else 14f
                        var total = desired.getValue(key) - base[i]
                        var count = 1
                        while (runs.isNotEmpty() && runs.last().first > total / count) {
                            val (mean,n) = runs.removeAt(runs.lastIndex)
                            total += mean * n
                            count += n
                        }
                        runs += total / count to count
                    }
                    var i = 0
                    for ((x,n) in runs) repeat(n) {
                        offsets[column[i]] = x + base[i]
                        i++
                    }
                    seen.addAll(column)
                }
            }
            var a = 0f
            val lo = offsets.minOf { it.value - half(it.key) }
            val hi = offsets.maxOf { it.value + half(it.key) }
            val local = mutableMapOf<String,Offset>()
            for (column in columns) {
                if (column.isEmpty()) continue
                val w = column.maxOf { sizes[it]?.along() ?: 0f }
                for (key in column) local[key] = axes(a + w/2, offsets.getValue(key) - lo)
                a += w + if (vertical) 38f else 52f
            }
            parts += axes(a, hi-lo) to local
        }
        val all = mutableMapOf<String,Offset>()
        val limit = parts.maxOfOrNull { it.first.along() } ?: 0f
        var along = 0f
        var cross = 0f
        var band = 0f
        for ((size,local) in parts.sortedByDescending { it.second.size }) {
            if (along > 0f && along + size.along() > limit) {
                cross += band + 64f
                along = 0f
                band = 0f
            }
            for ((key,at) in local) {
                val pos = at + axes(along,cross)
                all[key] = pos
                if (key in sizes) points[key] = pos
            }
            along += size.along() + 24f
            band = max(band,size.cross())
        }
        val boxes = points.map { (key,at) -> diagram.nodes.getValue(key).box(at) }
        bounds = if (boxes.isEmpty()) Rect(0f,0f,1f,1f) else Rect(boxes.minOf { it.left },boxes.minOf { it.top },
            boxes.maxOf { it.right },boxes.maxOf { it.bottom }).inflate(18f)
        // 线段在层间拐弯。同一源的多个目的地共享出线，所有中继位置只用于绘制。
        val levels = points.entries.groupBy { it.value.along() }.mapValues { (_,entries) ->
            entries.maxOf { sizes.getValue(it.key).along() } * .5f
        }
        // 一个模块的不同端口各占独立接点，只有同一电位的支线共用出线位置。
        val sockets = mutableMapOf<Pair<String,String>,Float>()
        for ((key,pos) in points) {
            if (diagram.nodes[key]?.shape != Shape.Module) continue
            val connected = diagram.adjacent[key].orEmpty().map { it.other(key) }
            for (side in connected.groupBy { points.getValue(it).along() > pos.along() }.values) {
                val span = sizes.getValue(key).cross() - 16f
                val spacing = min(38f, span / max(1,side.size-1))
                for ((i,next) in side.sortedBy { points.getValue(it).cross() }.withIndex()) {
                    sockets[key to next] = (i - (side.size - 1) * .5f) * spacing
                }
            }
        }
        val lanes = mutableMapOf<Pair<Float,Float>,MutableList<Triple<Float,Float,String>>>()
        for ((key,chain) in tracks.entries.sortedByDescending { it.value.size }) {
            val route = mutableListOf<Offset>()
            for (i in 1 until chain.size) {
                val x = all.getValue(chain[i-1]) + axes(0f, if (i == 1) sockets[key] ?: 0f else 0f)
                val y = all.getValue(chain[i]) + axes(0f, if (i == chain.lastIndex) sockets[key.second to key.first] ?: 0f else 0f)
                val dir = if (x.along() <= y.along()) 1f else -1f
                val start = x + axes(dir * (sizes[chain[i-1]]?.along() ?: 0f)/2,0f)
                val end = y + axes((if (x.along() == y.along()) dir else -dir) * (sizes[chain[i]]?.along() ?: 0f)/2,0f)
                if (i == 1) route += start
                if (abs(start.cross()-end.cross()) > .1f || start.along() == end.along()) {
                    val a = x.along() + dir * (levels[x.along()] ?: 0f)
                    val b = y.along() - dir * (levels[y.along()] ?: 0f)
                    val list = lanes.getOrPut(min(a,b) to max(a,b)) { mutableListOf() }
                    val lo = min(x.cross(),y.cross())
                    val hi = max(x.cross(),y.cross())
                    val count = list.count { (l,h,source) -> l < hi && h > lo && source != chain[i-1] }
                    list += Triple(lo,hi,chain[i-1])
                    val turn = if (x.along() == y.along()) a + 16f else
                        (a+b)*.5f + listOf(0f,-6f,6f,-11f,11f)[count % 5]
                    route += axes(turn,x.cross())
                    route += axes(turn,y.cross())
                }
                route += end
            }
            paths[key] = Route(route, Rect(route.minOf { it.x },route.minOf { it.y },route.maxOf { it.x },route.maxOf { it.y }).inflate(6f))
        }
    }
}

private data class Viewport(val position: Offset, val scale: Float) {
    fun transform(pixel: Offset, pan: Offset, ratio: Float): Viewport {
        val next = (scale * ratio).coerceIn(.025f, 3.6f)
        return Viewport(position + pixel / scale - (pixel + pan) / next, next)
    }
}

private fun DrawScope.drawLink(route: Route, link: Link, p: PlannerPaint, focus: Boolean, backdrop: Boolean) {
    val points = route.points
    val a = points.first()
    val b = points.last()
    val incoming = b - points[points.lastIndex-1]
    val normal = incoming / incoming.getDistance().coerceAtLeast(.001f)
    val path = Path().apply {
        moveTo(a.x, a.y)
        for (i in 1 until points.lastIndex) {
            val q = points[i]
            val left = points[i-1] - q
            val right = points[i+1] - q
            val r = minOf(6f, left.getDistance() * .42f, right.getDistance() * .42f)
            val before = q + left * (r / left.getDistance().coerceAtLeast(.001f))
            val after = q + right * (r / right.getDistance().coerceAtLeast(.001f))
            lineTo(before.x,before.y)
            quadraticTo(q.x,q.y,after.x,after.y)
        }
        lineTo(b.x,b.y)
    }
    val color = p.color(link.signal)
    val w = if (focus) 3f else 1.75f
    val dash = if (link.signal == Signal.Idle) PathEffect.dashPathEffect(floatArrayOf(5f, 4f)) else null
    if (backdrop) return drawPath(path, p.board, style = Stroke(w + 3f))
    drawPath(path, color, style = Stroke(w, cap = StrokeCap.Round, pathEffect = dash))
    if (link.directed) {
        val base = b - normal * 8f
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

private fun DrawScope.drawNode(at: Offset, node: Node, selected: Boolean, p: PlannerPaint, measurer: TextMeasurer, vertical: Boolean) {
    val box = node.box(at)
    val potential = node.shape == Shape.Potential
    val valve = node.shape == Shape.Valve
    val module = node.shape == Shape.Module
    val pin = node.shape == Shape.Port
    val fill = when {
        module -> lerp(p.paper, p.accent, .23f)
        selected -> lerp(p.paper, p.accent, .13f)
        valve -> lerp(p.paper, p.accent, .055f)
        pin -> lerp(p.paper, p.accent, .11f)
        else -> p.paper
    }
    val edge = if (node.flows.isEmpty()) p.rim else p.color(node.flows.signal())
    val radius = CornerRadius(when { valve -> 18f; module -> 9f; potential -> 4f; else -> 6f })
    if (selected) drawRoundRect(p.accent, box.topLeft - Offset(4f, 4f), Size(box.width + 8f, box.height + 8f),
        CornerRadius(radius.x + 4f), style = Stroke(2.4f))
    drawRoundRect(fill, box.topLeft, box.size, radius)
    drawRoundRect(if (module || selected) p.accent else edge, box.topLeft, box.size, radius, style = Stroke(if (selected) 2f else 1.3f))
    if (valve) {
        val pivot = box.centerLeft + Offset(17f, 0f)
        drawCircle(edge, 9f, pivot, style = Stroke(1.4f))
        drawPath(Path().apply {
            val tip = if (vertical) Offset(0f, 1f) else Offset(1f, 0f)
            val a = pivot + tip * 4.5f
            val b = pivot - tip * 3f + tip.turn(1) * 4.5f
            val c = pivot - tip * 3f - tip.turn(1) * 4.5f
            moveTo(a.x, a.y)
            lineTo(b.x, b.y)
            lineTo(c.x, c.y)
            close()
        }, edge)
    } else if (pin) {
        drawCircle(p.accent, 4f, box.centerLeft + Offset(10f, 0f), style = Stroke(2f))
    } else if (!module) drawRoundRect(edge, box.topLeft + Offset(5f, 7f), Size(3f, box.height - 14f), CornerRadius(2f))
    fun line(text: String, y: Float, size: Float, color: Color, bold: Boolean) {
        val layout = measurer.measure(text, TextStyle(color = color, fontSize = size.toSp(),
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal),
            maxLines = if (pin && !bold) 2 else 1, softWrap = pin && !bold, overflow = TextOverflow.Ellipsis,
            constraints = Constraints(maxWidth = box.width.toInt() - if (valve) 34 else if (pin) 21 else 14))
        val center = at + Offset(if (valve) 10f else if (module) 0f else 3f, y)
        drawText(layout, topLeft = center - Offset(layout.size.width / 2f, layout.size.height / 2f))
    }
    val title = when {
        potential -> "电位" + node.key
        else -> node.name
    }
    val sub = when {
        valve -> node.caption.substringAfterLast('/').let { if (it == "输出OUT") "单向阀" else "地图口$it" }
        potential -> node.caption.replace("个端口","口").replace("节带","带").replace("条流","流")
        else -> node.caption
    }
    line(title, if (pin && box.height > 50f) -16f else -8f, if (valve) 11.7f else 13.2f, p.ink, true)
    line(sub, 8f, if (valve || potential) 10.6f else 11.4f, p.muted, false)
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
    val diagram = remember(topology, potential) { topology.grouped(if (potential == null) topology.network else topology.physical(potential)) }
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
        val graph = remember(diagram.nodes.map { it.key to it.value.size }, diagram.links.map { it.from to it.to }, vertical) { Chart(diagram, vertical) }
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
            mutableStateOf(if (anchor == null) framed else Viewport(anchor, if (width < 500.dp) .82f else 1f))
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
                picked = graph.points.entries.firstOrNull { hit in diagram.nodes.getValue(it.key).box(it.value) }?.key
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
                val highlight = mutableSetOf<Link>()
                if (selected != null) {
                    val queue = ArrayDeque<String>()
                    queue.add(selected)
                    val seen = hashSetOf<String>()
                    while (queue.isNotEmpty()) {
                        val key = queue.removeFirst()
                        if (!seen.add(key)) continue
                        for (link in diagram.adjacent[key].orEmpty()) {
                            highlight += link
                            val next = link.other(key)
                            when (diagram.nodes[next]?.shape) {
                                Shape.Port, Shape.Valve -> queue.add(next)
                                else -> Unit
                            }
                        }
                    }
                }
                // 同组边先统一留白再上色，后绘制的分支不会在共用主线上擦出断口。
                for (focus in listOf(false, true)) for (backdrop in listOf(true, false)) {
                    for (link in if (focus) highlight else diagram.links) {
                        if (!focus && link in highlight) continue
                        val route = graph.paths.getValue(link.from to link.to)
                        if (route.bounds.overlaps(visible)) drawLink(route, link, p, focus, backdrop)
                    }
                }
                for ((key, pos) in graph.points) if (pos in visible) {
                    drawNode(pos, diagram.nodes.getValue(key), selected == key, p, measurer, vertical)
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
                                    Caption(node.info, size = 11, color = p.muted, lines = if (details) 10 else 3)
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
