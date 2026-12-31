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

private enum class Shape { Module, Valve, Potential, Port, Terminal, Belt }
private data class Node(
    val key: String, val shape: Shape, val name: String, val caption: String,
    val info: String, val flows: List<WorldBeltFlow> = emptyList(),
    val valve: ValveEnds? = null,
)
private data class ValveEnds(val input: WorldPotentialView, val output: WorldPotentialView)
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
private fun portLabel(id: String) = when (id) {
    "north" -> "上"
    "south" -> "下"
    "west" -> "左"
    "east" -> "右"
    else -> id.uppercase()
}
private fun WorldSocketView.pin() = when (direction) {
    INPUT -> "输入"
    OUTPUT -> "输出"
    LINE -> "无向"
} + portLabel(portId)

/** 图上只使用世界给出的电位、阀两端及物理边。无向口保留无箭头线，桥的两路各自成图。 */
private class Topology(val world: WorldSnapshot) {
    private val modules = world.modules.associateBy { it.id }
    private val sockets = world.sockets.associateBy { it.mapPort }
    private val gates = world.valves.associateBy { it.id }
    private val byPort = buildMap { for (p in world.connections) for (port in p.ports) put(port, p) }
    private val byCell = buildMap { for (p in world.connections) for (cell in p.belts) put(cell, p) }
    val network = Diagram()
    private val internalPotentials = mutableSetOf<String>()
    val potentials = world.connections.associateBy { it.id }
    private val firstByModule = mutableMapOf<Long, String>()
    private val terminals = mutableMapOf<WorldPort, String>()
    private fun types(module: WorldModule?, port: WorldModulePort): String {
        val contract = module?.let { worldModuleContract(it.kind) } ?: return "未分配"
        if (port.pipe) return "管口网络流"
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
            val caption = if (p.pipes.isNotEmpty()) "${p.pipes.size}节管线" else if (p.belts.isNotEmpty()) "${p.belts.size}节带" else "${p.ports.size}个端口"
            network.add(Node(p.id, Shape.Potential, "电位${p.id}", "$caption，${p.flows.size}条流",
                "${p.ports.size}个端口，${p.belts.size}节带，${p.pipes.size}节管线", p.flows))
        }
        for (v in world.valves) {
            val a = byPort.getValue(v.input)
            val b = byPort.getValue(v.output)
            val socket = sockets[v.mapPort]
            if (socket != null) internalPotentials += byPort.getValue(socket.logical).id
            val key = "V${v.id}"
            val title = if (socket == null) "手动阀#${v.id}" else "自动阀#${v.id}"
            val caption = if (socket == null) v.limit?.let { "每条流限额$it" } ?: "不限需求" else {
                val direction = if (socket.direction == INPUT) "输入" else "输出"
                direction + if (socket.mapPort.moduleId == 0L) socket.portId else socket.mapPort.pin()
            }
            val origin = socket?.let { "${name(it.mapPort.moduleId)}的${it.pin()}${it.cell.at()}" } ?: (v.limit?.let { "每条流限额$it" } ?: "不限需求")
            val output = b.flows.filter { it.owner == v.output }
            network.add(Node(key, Shape.Valve, title, caption, "$origin，${a.id}到${b.id}", output,ValveEnds(a,b)))
            network.connect(a.id, key, true, a.flows.signal())
            network.connect(key, b.id, true, output.signal())
            if (socket == null) firstByModule[v.id] = key
        }
        val groups = world.sockets.groupBy { it.logical.moduleId }
        val assigned = world.sockets.filter { it.mapPort.moduleId == 0L && it.logical.moduleId != 0L }
        for (id in listOf(0L) + modules.keys) {
            if (id in gates) continue
            val module = modules[id]
            val pins = groups[id].orEmpty()
            val at = module?.let { WorldCell(it.x, it.y) } ?: world.corePlacement.let { WorldCell(it.x, it.y) }
            val bridge = module?.kind == LogisticsBridgeModule.kind || module?.kind == PipeBridgeModule.kind
            val sources = assigned.filter { it.logical.moduleId == id }.joinToString("、") { it.portId }
            val parts = if (bridge) pins.groupBy { if (it.outward.dx != 0) "横向" else "纵向" } else mapOf("" to pins)
            for ((lane, part) in parts) {
                val key = "M$id$lane"
                firstByModule.getOrPut(id) { key }
                val label = when {
                    module?.coreOwned == true -> "核心来源" + sources
                    id == 0L -> "已分配${assigned.size}个出口"
                    bridge -> lane + at.at()
                    else -> at.at()
                }
                val info = when {
                    id == 0L -> {
                        val count = world.sockets.count { it.mapPort.moduleId == id }
                        val slots = assigned.joinToString("、") { it.portId }
                        "${at.at()}，${count}个地图口" + if (slots.isEmpty()) "，未分配出口" else "，已分配$slots"
                    }
                    module?.coreOwned == true -> "协议核心出口$sources"
                    else -> "$label，${part.size}个地图口"
                }
                network.add(Node(key, Shape.Module, name(id), label, info))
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
                    val label = tag + portLabel(definition.id)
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

    // 从模块追到外侧电位，从自动阀追到所属逻辑口。经过内侧电位时不串到并列的地图口。
    fun trace(diagram: Diagram, start: String): Set<Link> {
        val result = linkedSetOf<Link>()
        val seen = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        queue.add(start)
        while (queue.isNotEmpty()) {
            val key = queue.removeFirst()
            if (!seen.add(key)) continue
            for (link in diagram.adjacent[key].orEmpty()) {
                val next = link.other(key)
                result.add(link)
                when (diagram.nodes[next]?.shape) {
                    Shape.Port, Shape.Valve, Shape.Terminal, Shape.Belt -> queue.add(next)
                    Shape.Potential -> if (next in internalPotentials) {
                        if (diagram.nodes[key]?.shape == Shape.Valve) {
                            for (branch in diagram.adjacent[next].orEmpty()) {
                                val port = branch.other(next)
                                if (diagram.nodes[port]?.shape == Shape.Port) {
                                    result.add(branch)
                                    queue.add(port)
                                }
                            }
                            if (next != start) seen.add(next)
                        } else queue.add(next)
                    }
                    else -> Unit
                }
            }
        }
        return result
    }

    fun initial(id: Long?, cell: WorldCell?, port: WorldPort?, pipe: Boolean): String? {
        val socket = sockets[port]
        if (socket != null) {
            val gate = gates[socket.external.moduleId]
            if (gate != null) return "V${gate.id}"
        }
        return if (pipe) world.connections.find { cell in it.pipes }?.id else byCell[cell]?.id ?: firstByModule[id]
    }

    // 展开单个电位时显示每条真实物理边，包括模块内合并的口和相邻带格。
    fun physical(p: WorldPotentialView): Diagram {
        val passive = p.ports.mapNotNull { terminals[it] }.filter { pin ->
            network.adjacent[pin].orEmpty().none { it.directed }
        }.toSet()
        val diagram = Diagram()
        for (node in network.nodes.values) if (node.key != p.id) diagram.add(node)
        for (edge in network.links) if (p.id != edge.from && p.id != edge.to) {
            if (edge.to in passive) diagram.connect(edge.to,edge.from,false,edge.signal)
            else diagram.connect(edge.from, edge.to, edge.directed, edge.signal)
        }
        val seeds = linkedSetOf<String>()
        val keys = mutableMapOf<WorldPhysicalEndpoint, String>()
        fun add(endpoint: WorldPhysicalEndpoint, title: String, sub: String) {
            val key = "E${keys.size}"
            keys[endpoint] = key
            val shape = if (endpoint is WorldPhysicalEndpoint.Belt) Shape.Belt else Shape.Terminal
            diagram.add(Node(key, shape, title, sub, "$title，$sub，电位${p.id}", p.flows))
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
                if (link.directed && link.from == owner) {
                    seeds.add(terminal)
                    diagram.connect(owner, terminal, true, link.signal)
                } else diagram.connect(terminal, owner, link.directed, link.signal)
            }
        }
        for (tile in p.pipes) add(WorldPhysicalEndpoint.Belt(tile, 1), "管线", tile.at())
        for (tile in p.belts) add(WorldPhysicalEndpoint.Belt(tile), "传送带", tile.at())
        // 物理边在快照内按端点编号规范化，排序与传输无关。仅为排版从最近的输出端向外分层。
        val neighbors = keys.values.associateWith { mutableListOf<String>() }
        val pairs = world.physicalConnections.mapNotNull { edge ->
            val a = keys[edge.first] ?: return@mapNotNull null
            val b = keys[edge.second] ?: return@mapNotNull null
            neighbors.getValue(a).add(b)
            neighbors.getValue(b).add(a)
            a to b
        }
        if (seeds.isEmpty()) {
            val end = neighbors.entries.firstOrNull { it.value.size == 1 }?.key ?: keys.values.firstOrNull()
            if (end != null) seeds.add(end)
        }
        val distance = seeds.associateWith { 0 }.toMutableMap()
        val pending = ArrayDeque(seeds)
        while (pending.isNotEmpty()) {
            val at = pending.removeFirst()
            for (next in neighbors.getValue(at)) if (next !in distance) {
                distance[next] = distance.getValue(at) + 1
                pending.add(next)
            }
        }
        for ((a,b) in pairs) {
            if (distance.getValue(a) > distance.getValue(b)) diagram.connect(b,a,false,p.flows.signal())
            else diagram.connect(a,b,false,p.flows.signal())
        }
        return diagram
    }
}

private val Node.size: Size get() = when (shape) {
    Shape.Module -> Size(134f, 48f)
    Shape.Port -> {
        val width = when {
            name.length <= 6 && caption == "未分配" -> 84f
            name.length <= 6 && caption.length <= 6 -> 100f
            else -> 136f
        }
        Size(width, 42f + 16f * caption.count { it == '、' })
    }
    Shape.Valve -> Size(if (name.length < 8 && caption.length < 7) 102f else 122f, 38f)
    Shape.Potential -> Size(if (key.length <= 4) 76f else 94f, 34f)
    Shape.Terminal -> Size(130f, 40f)
    Shape.Belt -> Size(64f, 28f)
}
private data class Part(val size: Offset, val points: Map<String,Offset>, val routes: Map<Pair<String,String>,List<Offset>>)
private class Elbow(val from: String, val to: String, val a: Float, val b: Float, var lane: Int = -1)

// 一条拐弯通道可供互不重叠的线段复用。先排外侧支线，内侧线不会绕到它的另一边。
private fun assignLanes(steps: List<Elbow>, layer: Map<String,Int>): Int {
    val occupied = mutableListOf<MutableList<ClosedFloatingPointRange<Float>>>()
    val groups = steps.groupBy { it.from to it.a }.values.sortedBy { group ->
        val first = group.first()
        val forward = layer.getValue(first.from) <= layer.getValue(first.to)
        val delta = if (forward) first.b - first.a else first.a - first.b
        if (delta > 0) -first.a else first.a
    }
    for (group in groups) {
        val lo = group.minOf { min(it.a,it.b) }
        val hi = group.maxOf { max(it.a,it.b) }
        var index = occupied.indexOfFirst { lane -> lane.none { it.start < hi + 7f && it.endInclusive > lo - 7f } }
        if (index < 0) {
            index = occupied.size
            occupied.add(mutableListOf())
        }
        occupied[index].add(lo..hi)
        group.forEach { it.lane = index }
    }
    return occupied.size
}

private class Route(val points: List<Offset>) {
    val bounds = Rect(points.minOf { it.x },points.minOf { it.y },points.maxOf { it.x },points.maxOf { it.y }).inflate(6f)
    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
        for (i in 1 until points.lastIndex) {
            val q = points[i]
            val left = points[i-1] - q
            val right = points[i+1] - q
            val r = minOf(5f, left.getDistance() * .36f, right.getDistance() * .36f)
            val before = q + left * (r / left.getDistance().coerceAtLeast(.001f))
            val after = q + right * (r / right.getDistance().coerceAtLeast(.001f))
            lineTo(before.x,before.y)
            quadraticTo(q.x,q.y,after.x,after.y)
        }
        lineTo(points.last().x,points.last().y)
    }
}

/** 实际电位只排一次。长边在途经的每一层占一个窄通道，不让线穿过节点。 */
private class Chart(diagram: Diagram, val vertical: Boolean, aspect: Float) {
    val points = linkedMapOf<String, Offset>()
    val paths = mutableMapOf<Pair<String,String>, Route>()
    val pins = mutableMapOf<String,MutableList<Pair<Offset,String>>>()
    val bounds: Rect
    private val sizes = diagram.nodes.mapValues { (key,node) ->
        val size = node.size
        val edges = diagram.adjacent[key].orEmpty()
        val inputs = edges.count { it.to == key }
        val count = max(inputs,edges.size-inputs)
        val extra = when (node.shape) {
            Shape.Module -> if (vertical) 24f + 54f*(count-1) else 20f + 28f*(count-1)
            Shape.Potential -> 18f + 13f*(inputs-1)
            else -> 0f
        }
        val span = max(extra,if (vertical) size.width else size.height)
        val hasPins = node.shape == Shape.Module && span >= 165f
        val length = if (vertical) size.height + (if (hasPins) 28f else 0f)
            else size.width + (if (hasPins) 52f else 0f)
        axes(length,span)
    }
    fun box(key: String, at: Offset): Rect {
        val half = sizes.getValue(key) * .5f
        return Rect(at - half, at + half)
    }
    private fun axes(a: Float, b: Float) = if (vertical) Offset(b, a) else Offset(a, b)
    private fun Offset.along() = if (vertical) y else x
    private fun Offset.cross() = if (vertical) x else y

    init {
        fun half(key: String) = (sizes[key]?.cross() ?: 4f) * .5f
        val pending = diagram.nodes.keys.toMutableSet()
        val parts = mutableListOf<Part>()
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
            val layer = mutableMapOf<String,Int>()
            for ((i,column) in columns.withIndex()) for (key in column) layer[key] = i
            // 把跨层线拆成相邻两层之间的线段。模块的各个端口不能借用另一端口的出线点。
            val sockets = mutableMapOf<Pair<String,String>,Float>()
            for (key in component) {
                val node = diagram.nodes.getValue(key)
                if (node.shape != Shape.Module && node.shape != Shape.Potential) continue
                val rank = ranks.getValue(key)
                val links = diagram.adjacent[key].orEmpty()
                val sides = links.groupBy { edge ->
                    val path = tracks.getValue(edge.from to edge.to)
                    val next = if (key == edge.from) path[1] else path[path.lastIndex - 1]
                    layer.getValue(next) >= rank
                }
                for (side in sides.values) {
                    // 同一电位向外分支共用起点，汇入的阀可能有不同状态，保留独立接点。
                    val groups = side.groupBy { edge ->
                        if (node.shape == Shape.Potential && edge.from == key) key else edge.other(key)
                    }.values.sortedBy { group ->
                        group.map { edge ->
                            val path = tracks.getValue(edge.from to edge.to)
                            offsets.getValue(if (key == edge.from) path[1] else path[path.lastIndex - 1])
                        }.average()
                    }
                    val spacing = min(if (vertical) 76f else 36f, (half(key)*2 - 18f) / max(1,groups.size-1))
                    for ((i,group) in groups.withIndex()) for (edge in group) {
                        sockets[key to edge.other(key)] = (i - (groups.size-1)*.5f) * spacing
                    }
                }
            }
            val lanes = List(columns.size) { mutableListOf<Elbow>() }
            val pathsHere = linkedMapOf<Pair<String,String>,List<Elbow>>()
            for (edge in edges) {
                val key = edge.from to edge.to
                val chain = tracks.getValue(key)
                pathsHere[key] = chain.zipWithNext { from,to ->
                    val a = offsets.getValue(from) + if (from == edge.from) sockets[key] ?: 0f else 0f
                    val b = offsets.getValue(to) + if (to == edge.to) sockets[edge.to to edge.from] ?: 0f else 0f
                    val elbow = Elbow(from,to,a,b)
                    val left = layer.getValue(from)
                    val right = layer.getValue(to)
                    if (left == right || abs(a-b) > .05f) lanes[min(left,right)].add(elbow)
                    elbow
                }
            }
            val widths = columns.map { column -> column.maxOfOrNull { sizes[it]?.along() ?: 0f } ?: 0f }
            val turnAt = FloatArray(columns.size)
            val local = mutableMapOf<String,Offset>()
            val lo = offsets.minOf { it.value - half(it.key) }
            val hi = offsets.maxOf { it.value + half(it.key) }
            var cursor = 0f
            for ((i,column) in columns.withIndex()) {
                for (key in column) local[key] = axes(cursor + widths[i]/2, offsets.getValue(key) - lo)
                cursor += widths[i]
                val count = assignLanes(lanes[i],layer)
                val gap = max(if (vertical) 34f else 40f, 30f + max(0,count-1)*9f)
                turnAt[i] = cursor + (gap - max(0,count-1)*9f)*.5f
                if (i < columns.lastIndex || count > 0) cursor += gap
            }
            val routes = linkedMapOf<Pair<String,String>,List<Offset>>()
            for ((key,segments) in pathsHere) {
                val route = mutableListOf<Offset>()
                for (step in segments) {
                    val i = layer.getValue(step.from)
                    val j = layer.getValue(step.to)
                    val start = local.getValue(step.from).along() + (if (j >= i) 1f else -1f) * (sizes[step.from]?.along() ?: 0f)/2
                    val end = local.getValue(step.to).along() + (if (i >= j) 1f else -1f) * (sizes[step.to]?.along() ?: 0f)/2
                    if (route.isEmpty()) route += axes(start,step.a-lo)
                    if (step.lane >= 0) {
                        val turn = turnAt[min(i,j)] + step.lane * 9f
                        route += axes(turn,step.a-lo)
                        route += axes(turn,step.b-lo)
                    }
                    route += axes(end, step.b-lo)
                }
                routes[key] = route
            }
            parts += Part(axes(cursor,hi-lo),local,routes)
        }
        // 多个独立电路按可用画布的长宽比排成行或列。只平移整块，不改变图内顺序和连线。
        val panels = parts.sortedByDescending { it.points.size }
        val shortest = panels.maxOfOrNull { it.size.along() } ?: 0f
        val total = panels.sumOf { it.size.along().toDouble() + 48.0 }.toFloat()
        class Band {
            var length = 0f
            var breadth = 0f
            val blocks = mutableListOf<Part>()
        }
        fun pack(limit: Float): List<Band> {
            val rows = mutableListOf<Band>()
            for (part in panels) {
                val size = part.size.along()
                if (rows.isEmpty() || rows.last().length + 48f + size > limit) rows.add(Band())
                val row = rows.last()
                if (row.blocks.isNotEmpty()) row.length += 48f
                row.blocks.add(part)
                row.length += size
                row.breadth = max(row.breadth,part.size.cross())
            }
            return rows
        }
        val bands = (0..16).asSequence().map { pack(shortest + (total-shortest)*it/16f) }.minBy { rows ->
            val length = rows.maxOfOrNull { it.length } ?: 0f
            val breadth = rows.sumOf { it.breadth.toDouble() }.toFloat() + max(0,rows.size-1)*54f
            val extent = axes(length,breadth)
            max(extent.x/aspect,extent.y)
        }
        val widest = bands.maxOfOrNull { it.length } ?: 0f
        var cross = 0f
        for (band in bands) {
            var along = (widest - band.length)*.5f
            for ((size,local,routes) in band.blocks) {
                val shift = axes(along,cross + (band.breadth - size.cross())*.5f)
                for ((key,at) in local) if (key in sizes) points[key] = at + shift
                for ((key,route) in routes) {
                    val line = Route(route.map { it + shift })
                    paths[key] = line
                    fun mark(module: String, pin: String, at: Offset) {
                        if (diagram.nodes[module]?.shape != Shape.Module || sizes.getValue(module).cross() < 165f) return
                        val label = diagram.nodes.getValue(pin).name.removePrefix("输入").removePrefix("输出").removePrefix("无向")
                        pins.getOrPut(module) { mutableListOf() }.add(at to label)
                    }
                    mark(key.first,key.second,line.points.first())
                    mark(key.second,key.first,line.points.last())
                }
                along += size.along() + 48f
            }
            cross += band.breadth + 54f
        }
        val boxes = points.map { (key,at) -> box(key,at) } + paths.values.map { it.bounds }
        bounds = if (boxes.isEmpty()) Rect(0f,0f,1f,1f) else Rect(boxes.minOf { it.left },boxes.minOf { it.top },
            boxes.maxOf { it.right },boxes.maxOf { it.bottom }).inflate(18f)
    }
}

private data class Viewport(val position: Offset, val scale: Float) {
    fun transform(pixel: Offset, pan: Offset, ratio: Float): Viewport {
        val next = (scale * ratio).coerceIn(.025f, 3.6f)
        return Viewport(position + pixel / scale - (pixel + pan) / next, next)
    }
}

private fun DrawScope.drawLink(route: Route, link: Link, p: PlannerPaint, focus: Boolean, backdrop: Boolean, tracing: Boolean) {
    val points = route.points
    val a = points.first()
    val b = points.last()
    val incoming = b - points[points.lastIndex-1]
    val normal = incoming / incoming.getDistance().coerceAtLeast(.001f)
    val path = route.path
    val color = if (tracing && !focus) lerp(p.color(link.signal),p.board,.43f) else p.color(link.signal)
    val w = if (focus) 2.8f else 1.75f
    val dash = if (link.signal == Signal.Idle) PathEffect.dashPathEffect(floatArrayOf(5f, 4f)) else null
    if (backdrop) return drawPath(path, p.board, style = Stroke(w + 4.5f))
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

private fun DrawScope.drawNode(box: Rect, node: Node, selected: Boolean, p: PlannerPaint, measurer: TextMeasurer, vertical: Boolean) {
    val at = box.center
    val potential = node.shape == Shape.Potential
    val valve = node.shape == Shape.Valve
    val module = node.shape == Shape.Module
    val pin = node.shape == Shape.Port
    val belt = node.shape == Shape.Belt
    val fill = when {
        module -> lerp(p.paper, p.accent, .23f)
        selected -> lerp(p.paper, p.accent, .13f)
        valve -> lerp(p.paper, p.accent, .055f)
        pin -> lerp(p.paper, p.accent, .11f)
        else -> p.paper
    }
    val edge = if (node.flows.isEmpty()) p.rim else p.color(node.flows.signal())
    val radius = CornerRadius(when { valve -> 18f; belt -> 14f; module -> 9f; potential -> 4f; else -> 6f })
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
    } else if (belt) {
        drawCircle(edge,3.2f,box.centerLeft + Offset(9f,0f))
    } else if (pin) {
        drawCircle(p.accent, 4f, box.centerLeft + Offset(10f, 0f), style = Stroke(2f))
    } else if (!module) drawRoundRect(edge, box.topLeft + Offset(5f, 7f), Size(3f, box.height - 14f), CornerRadius(2f))
    fun line(text: String, y: Float, size: Float, color: Color, bold: Boolean) {
        val layout = measurer.measure(text, TextStyle(color = color, fontSize = size.toSp(),
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal),
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
            constraints = Constraints(maxWidth = box.width.toInt() - if (valve) 34 else if (pin) 21 else 14))
        val center = at + Offset(if (valve) 10f else if (module) 0f else 3f, y)
        drawText(layout, topLeft = center - Offset(layout.size.width / 2f, layout.size.height / 2f))
    }
    if (belt) return line(node.caption,0f,11.8f,p.ink,true)
    val title = node.name
    val sub = when {
        potential -> node.caption.replace("个端口","口").replace("节带","带").replace("条流","流")
        else -> node.caption
    }
    val rows = if (pin) sub.split('、') else listOf(sub)
    line(title, -8f*rows.size, if (valve) 11.7f else 13.2f, p.ink, true)
    for ((i,row) in rows.withIndex()) line(row, 16f*(i+1) - 8f*rows.size, if (valve || potential) 10.6f else 11.4f, p.muted, false)
}

@Composable
internal fun WorldTopologyBrowser(world: WorldSnapshot, selectedId: Long?, cell: WorldCell?,
    selectedPort: WorldPort? = null, insets: PaddingValues = PaddingValues(0.dp), pipe: Boolean = false, close: () -> Unit) {
    val topology = remember(world) { Topology(world) }
    val p = plannerPaint()
    val initial = topology.initial(selectedId, cell, selectedPort, pipe)
    var picked by remember { mutableStateOf(initial) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var overview by remember { mutableStateOf<Viewport?>(null) }
    val potential = topology.potentials[expanded]
    val diagram = remember(topology, potential) { topology.grouped(if (potential == null) topology.network else topology.physical(potential)) }
    val selected = picked?.takeIf { it in diagram.nodes }
    val node = diagram.nodes[selected]
    val measurer = rememberTextMeasurer(cacheSize = 240)
    val highlight = remember(diagram,selected) {
        selected?.let { topology.trace(diagram,it) } ?: if (potential != null) {
            diagram.links.filterTo(mutableSetOf()) { it.from.startsWith("E") || it.to.startsWith("E") }
        } else emptySet()
    }
    fun goBack() {
        if (expanded == null) close() else {
            picked = expanded
            expanded = null
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(p.board)) {
        val vertical = maxHeight > maxWidth
        val aspect = (maxWidth.value / (maxHeight.value-140f).coerceAtLeast(1f)).coerceIn(.2f,5f)
        val graph = remember(diagram.nodes.map { it.key to it.value.size }, diagram.links.map { it.from to it.to }, vertical, aspect) {
            Chart(diagram, vertical, aspect)
        }
        // 共用同一个出线点的支线一组绘制。不同组交叉处留白，避免看成电气接点。
        val bundles = remember(diagram,graph,highlight) {
            diagram.links.groupBy { edge ->
                val path = graph.paths.getValue(edge.from to edge.to)
                Triple(edge in highlight,edge.from,path.points.first())
            }.entries.sortedBy { it.key.first }
        }
        val density = androidx.compose.ui.platform.LocalDensity.current
        val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
        val width = maxWidth - insets.calculateLeftPadding(direction) - insets.calculateRightPadding(direction)
        val height = maxHeight - insets.calculateTopPadding() - insets.calculateBottomPadding()
        val center = with(density) { Offset((insets.calculateLeftPadding(direction) + width / 2).toPx(),
            (insets.calculateTopPadding() + height / 2 - 26.dp).toPx()) }
        val framed = Viewport(graph.bounds.center, minOf(1.26f, (width.value - 30f) / graph.bounds.width,
            (height.value - 198f) / graph.bounds.height).coerceAtLeast(.025f))
        var camera by remember(graph.points, width, height, vertical) {
            val anchors = if (potential == null) emptyList() else graph.points.filterKeys { it.startsWith("E") }
                .map { (key,at) -> graph.box(key,at) }
            val focus = when {
                anchors.isNotEmpty() -> {
                    val rect = Rect(anchors.minOf { it.left },anchors.minOf { it.top },
                        anchors.maxOf { it.right },anchors.maxOf { it.bottom })
                    val scale = minOf(1.15f, (width.value - 48f)/rect.width, (height.value - 150f)/rect.height)
                    Viewport(rect.center,scale.coerceAtLeast(.52f))
                }
                overview != null -> overview!!
                selected != null -> {
                    val at = graph.points.getValue(selected)
                    val normal = if (width < 500.dp) .82f else 1f
                    val span = diagram.adjacent[selected].orEmpty().maxOfOrNull { edge ->
                        val key = edge.other(selected)
                        val box = graph.box(key,graph.points.getValue(key))
                        if (vertical) abs(box.center.x - at.x) + box.width/2 else abs(box.center.y - at.y) + box.height/2
                    } ?: 0f
                    val space = if (vertical) width.value - 32f else height.value - 228f
                    val scale = if (selected in graph.pins && span > 0f) (space/(2f*span)).coerceIn(.52f,normal) else normal
                    Viewport(at,scale)
                }
                else -> framed
            }
            mutableStateOf(focus)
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
                picked = graph.points.entries.firstOrNull { hit in graph.box(it.key,it.value) }?.key
            }
        }.pointerInput(graph, center, factorPx) {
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
                for ((group,links) in bundles) {
                    val focus = group.first
                    for (backdrop in listOf(true,false)) for (link in links) {
                        val route = graph.paths.getValue(link.from to link.to)
                        if (route.bounds.overlaps(visible)) drawLink(route, link, p, focus, backdrop, highlight.isNotEmpty())
                    }
                }
                for ((key, pos) in graph.points) {
                    val box = graph.box(key,pos)
                    if (!box.overlaps(visible)) continue
                    drawNode(box, diagram.nodes.getValue(key), selected == key, p, measurer, vertical)
                    for ((pin,name) in graph.pins[key].orEmpty()) {
                        val direction = if (vertical) Offset(0f,(box.center.y-pin.y).sign) else Offset((box.center.x-pin.x).sign,0f)
                        val at = pin + direction * if (vertical) 10f else 17f
                        val layout = measurer.measure(name,TextStyle(color = p.muted,fontSize = 10f.toSp()),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, constraints = Constraints(maxWidth = 32))
                        drawText(layout,topLeft = at - Offset(layout.size.width/2f, layout.size.height/2f))
                    }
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
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Caption("${graph.points.size}个节点，${diagram.links.size}条连线",
                        Modifier.weight(1f,fill = false).panel(p).padding(10.dp,7.dp),11,p.muted)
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
                                        if (potential == null) overview = camera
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
                            node.valve?.let { ends ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    for ((input,side) in listOf(true to ends.input, false to ends.output)) {
                                        val flows = if (input) side.flows else node.flows
                                        val tint = p.color(flows.signal())
                                        val key = if (side.id in diagram.nodes) side.id else
                                            diagram.adjacent[node.key]?.find { (it.to == node.key) == input }?.other(node.key)
                                        Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                                            .background(lerp(p.paper,tint,.11f)).clickable(enabled = key != null) {
                                                if (key != null) {
                                                    picked = key
                                                    camera = Viewport(graph.points.getValue(key),maxOf(.9f,camera.scale))
                                                }
                                            }.padding(9.dp,6.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Canvas(Modifier.size(7.dp)) { drawCircle(tint) }
                                                Caption((if (input) "入口电位" else "本阀输出至") + side.id, size = 12, bold = true)
                                            }
                                            Caption("${flows.size}流，需求${flows.sumOf { it.demandCount }}，供给${flows.sumOf { it.supplyCount }}",
                                                size = 11, color = p.muted, lines = 2)
                                        }
                                    }
                                }
                            }
                            if (details && node.shape != Shape.Module) {
                                if (node.valve != null) Caption("本阀输出",size = 12,bold = true)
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
