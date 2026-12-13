package io.github.bszapp.wifitoolbox.ui.world

import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.*
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

private const val NODE_WIDTH = 170f
private const val FIRST_PORT = 61f
private const val PORT_SPACING = 34f

private data class Socket(
    val port: WorldPort,
    val output: Boolean,
    val connection: WorldConnection?,
    val caption: String,
)

private class Node(val module: WorldModule, val left: List<Socket>, val right: List<Socket>, val rowOffset: Float) {
    val anchor = Offset(module.x.toFloat(), module.y.toFloat())
    val position = anchor + Offset(0f, rowOffset)
    val height = FIRST_PORT + (max(left.size, right.size).coerceAtLeast(1) - 1) * PORT_SPACING + 22f
    fun bounds(at: Offset) = Rect(at.x, at.y, at.x + NODE_WIDTH, at.y + height)
    fun point(socket: Socket, at: Offset): Offset {
        val index = if (socket.output) right.indexOf(socket) else left.indexOf(socket)
        return at + Offset(if (socket.output) NODE_WIDTH else 0f, FIRST_PORT + index * PORT_SPACING)
    }
}

private fun buildNodes(world: WorldSnapshot): List<Node> {
    val connections = world.connections.flatMap { connection ->
        connection.ports.map { port -> port to connection }
    }.toMap()
    fun sockets(module: WorldModule, output: Boolean): List<Socket> {
        val side = if (output) WorldPortSide.RIGHT else WorldPortSide.LEFT
        val count = if (output) module.kind.rightPortCount() else module.kind.leftPortCount()
        val connected = connections.keys.filter { it.moduleId == module.id && it.side == side }
        val indices = connected.mapTo(mutableSetOf()) { it.index }
        indices.addAll(0 until count)
        return indices.sorted().map { index ->
            val caption = when {
                index < 0 -> "系统映射"
                output -> "输出" + (index + 1)
                else -> "输入" + (index + 1)
            }
            val port = WorldPort(module.id, side, index)
            Socket(port, output, connections[port], caption)
        }
    }
    val nextRow = mutableMapOf<String, Float>()
    return world.modules.map { module ->
        val radio = module.radio
        val offset = if (radio == null) 0f else nextRow[radio] ?: 32f
        Node(module, sockets(module, false), sockets(module, true), offset).also {
            if (radio != null) nextRow[radio] = offset + it.height + 7f
        }
    }
}

private class Cable(val connection: WorldConnection, val points: List<Offset>) {
    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
        points.drop(1).forEach { lineTo(it.x, it.y) }
    }
    val label = points[points.size / 2]
    fun distance(point: Offset): Float = points.zipWithNext().minOf { (a, b) ->
        val d = b - a
        val t = if (d.getDistanceSquared() == 0f) 0f else
            (((point.x - a.x) * d.x + (point.y - a.y) * d.y) / d.getDistanceSquared()).coerceIn(0f, 1f)
        (point - (a + d * t)).getDistance()
    }
}

private fun curve(a: Offset, b: Offset, c: Offset, d: Offset): List<Offset> = (0..24).map { index ->
    val t = index / 24f
    val u = 1f - t
    a * (u*u*u) + b * (3*u*u*t) + c * (3*u*t*t) + d * (t*t*t)
}

private fun nodePosition(node: Node, moving: Pair<Long, Offset>?, nodes: List<Node>): Offset {
    val drag = moving ?: return node.position
    val origin = nodes.firstOrNull { it.module.id == drag.first } ?: return node.position
    if (origin !== node && (node.module.radio == null || origin.module.radio != node.module.radio)) return node.position
    return node.position + drag.second - origin.anchor
}

private fun buildCables(
    connections: List<WorldConnection>,
    nodes: List<Node>,
    moving: Pair<Long, Offset>?,
): List<Cable> {
    val sockets = nodes.flatMap { node ->
        (node.left + node.right).map { socket -> socket.port to (node to socket) }
    }.toMap()
    fun position(node: Node) = nodePosition(node, moving, nodes)
    return connections.flatMap { connection ->
        val outputs = connection.ports.filter { it.side == WorldPortSide.RIGHT }
        val inputs = connection.ports.filter { it.side == WorldPortSide.LEFT }
        outputs.flatMap { output -> inputs.map { input -> output to input } }.mapNotNull { (output, input) ->
            val (from, outputSocket) = sockets[output] ?: return@mapNotNull null
            val (to, inputSocket) = sockets[input] ?: return@mapNotNull null
            val start = from.point(outputSocket, position(from))
            val end = to.point(inputSocket, position(to))
            val points = if (end.x > start.x + 24) {
                val bend = Offset((end.x - start.x) * .55f, 0f)
                curve(start, start + bend, end - bend, end)
            } else {
                val low = max(position(from).y + from.height, position(to).y + to.height) +
                    36f + 10f * from.right.indexOf(outputSocket)
                val middle = Offset((start.x + end.x) * .5f, low)
                curve(start, start + Offset(68f, 0f), Offset(start.x + 64f, low), middle) +
                    curve(middle, Offset(end.x - 64f, low), end - Offset(68f, 0f), end).drop(1)
            }
            Cable(connection, points)
        }
    }
}

@Composable
internal fun WorldRouteCanvas(
    world: WorldSnapshot, busy: Boolean, focusAt: Offset?, onFocusHandled: () -> Unit,
    onAdd: (Offset) -> Unit, onModule: (Long) -> Unit, onConnection: (String) -> Unit,
    onConnect: (WorldPort, WorldPort) -> Unit, onMove: (Long, Offset) -> Unit,
) {
    val nodes = remember(world.modules, world.connections) { buildNodes(world) }
    var moving by remember { mutableStateOf<Pair<Long, Offset>?>(null) }
    val cables = remember(world.connections, nodes, moving) { buildCables(world.connections, nodes, moving) }
    var draft by remember { mutableStateOf<Pair<WorldPort, Offset>?>(null) }
    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current.density
    var scale by rememberSaveable { mutableFloatStateOf(1f) }
    var shiftX by rememberSaveable { mutableFloatStateOf(0f) }
    var shiftY by rememberSaveable { mutableFloatStateOf(0f) }
    var framed by rememberSaveable { mutableStateOf(false) }
    fun locate(px: Offset) = (px / density - Offset(shiftX, shiftY)) / scale
    fun fit() {
        if (nodes.isEmpty() || viewSize.width == 0 || viewSize.height == 0) return
        val bounds = nodes.map { it.bounds(it.position) }
        val left = minOf(bounds.minOf { it.left }, cables.minOfOrNull { c -> c.points.minOf { it.x } } ?: Float.MAX_VALUE)
        val top = nodes.minOf { it.anchor.y }
        val right = maxOf(bounds.maxOf { it.right }, cables.maxOfOrNull { c -> c.points.maxOf { it.x } } ?: -Float.MAX_VALUE)
        val bottom = maxOf(bounds.maxOf { it.bottom }, cables.maxOfOrNull { c -> c.points.maxOf { it.y } } ?: -Float.MAX_VALUE)
        val width = viewSize.width / density
        val height = viewSize.height / density
        scale = minOf((width - 32f) / (right - left), (height - 80f) / (bottom - top)).coerceIn(.05f, 1.35f)
        shiftX = (width - (left + right) * scale) / 2
        shiftY = (height - (top + bottom) * scale) / 2
        framed = true
    }
    LaunchedEffect(viewSize) { if (!framed) fit() }
    LaunchedEffect(focusAt) {
        val at = focusAt ?: return@LaunchedEffect
        val left = locate(Offset(0f, 54f * density))
        val right = locate(Offset(viewSize.width.toFloat(), viewSize.height.toFloat()))
        if (at.x < left.x || at.y < left.y || at.x + NODE_WIDTH > right.x || at.y + 100f > right.y) {
            shiftX = viewSize.width / (2f * density) - (at.x + NODE_WIDTH / 2) * scale
            shiftY = viewSize.height / (2f * density) - (at.y + 50f) * scale
        }
        onFocusHandled()
    }
    val latestNodes by rememberUpdatedState(nodes)
    val latestCables by rememberUpdatedState(cables)
    val latestBusy by rememberUpdatedState(busy)
    val connect by rememberUpdatedState(onConnect)
    val move by rememberUpdatedState(onMove)
    val openNode by rememberUpdatedState(onModule)
    val openConnection by rememberUpdatedState(onConnection)
    fun socketAt(point: Offset, inputOnly: Boolean = false): Socket? {
        for (node in latestNodes.asReversed()) {
            val sockets = if (inputOnly) node.left else node.left + node.right
            val at = nodePosition(node, moving, latestNodes)
            val closest = sockets.minByOrNull { (node.point(it, at) - point).getDistanceSquared() }
            if (closest != null && (node.point(closest, at) - point).getDistance() <= (17f / scale).coerceIn(10f, 21f)) return closest
            if (node.bounds(at).contains(point)) return null
        }
        return null
    }
    val colors = MiuixTheme.colorScheme
    val surface = colors.surface.toArgb()
    val card = colors.surfaceContainer.toArgb()
    val ink = colors.onSurface.toArgb()
    val muted = colors.onSurfaceVariantSummary.toArgb()
    val errorColor = colors.error.toArgb()
    val accent = colors.primary.toArgb()
    val outline = colors.outline.toArgb()
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val dash = remember { DashPathEffect(floatArrayOf(6f, 5f), 0f) }
    Box(Modifier.fillMaxSize().clipToBounds()) {
        Canvas(Modifier.fillMaxSize().onSizeChanged { viewSize = it }
            .semantics {
                contentDescription = "路由接线画布"
                customActions = nodes.map { n -> CustomAccessibilityAction(n.module.title()) { onModule(n.module.id); true } } +
                    world.connections.map { connection ->
                        CustomAccessibilityAction("查看连线" + connection.id) {
                            onConnection(connection.id)
                            true
                        }
                    }
            }
            .pointerInput(density) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val start = locate(down.position)
                    val socket = socketAt(start)
                    val node = latestNodes.lastOrNull {
                        it.bounds(it.position).contains(start) || (it.rowOffset == 32f &&
                            Rect(it.anchor, it.position + Offset(NODE_WIDTH, 0f)).contains(start))
                    }
                    var dragged = false
                    var transforming = false
                    var end = start
                    try {
                        do {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.count { it.pressed }
                            if (pressed >= 2) transforming = true
                            if (transforming) {
                                draft = null
                                moving = null
                                if (pressed > 0) {
                                    val center = event.calculateCentroid(useCurrent = false)
                                    if (center != Offset.Unspecified) {
                                        val anchor = locate(center)
                                        scale = (scale * event.calculateZoom()).coerceIn(.05f, 3f)
                                        val pan = (center + event.calculatePan()) / density - anchor * scale
                                        shiftX = pan.x
                                        shiftY = pan.y
                                    }
                                }
                            } else {
                                val touch = event.changes.first()
                                end = locate(touch.position)
                                if ((touch.position - down.position).getDistance() > viewConfiguration.touchSlop) dragged = true
                                if (dragged) when {
                                    socket != null -> if (!latestBusy && socket.output && socket.connection == null) {
                                        draft = socket.port to end
                                    }
                                    node != null -> if (!latestBusy) moving = node.module.id to (node.anchor + end - start)
                                    else -> {
                                        val delta = (touch.position - touch.previousPosition) / density
                                        shiftX += delta.x
                                        shiftY += delta.y
                                    }
                                }
                            }
                            event.changes.forEach { it.consume() }
                        } while (event.changes.any { it.pressed })
                        if (!transforming) {
                            val line = draft
                            val destination = moving
                            when {
                                line != null && !latestBusy -> socketAt(end, true)?.takeIf { it.connection == null }?.let { connect(line.first, it.port) }
                                destination != null && !latestBusy -> move(destination.first, destination.second)
                                !dragged && socket?.connection != null -> openConnection(socket.connection.id)
                                !dragged && node != null -> openNode(node.module.id)
                                !dragged -> latestCables.minByOrNull { it.distance(end) }?.takeIf {
                                    it.distance(end) < 15f / scale || (it.label - end).getDistance() < 18f
                                }?.let { openConnection(it.connection.id) }
                            }
                        }
                    } finally {
                        draft = null
                        moving = null
                    }
                }
            }) {
            val canvas = drawContext.canvas.nativeCanvas
            fun fill(color: Int) {
                paint.style = Paint.Style.FILL
                paint.pathEffect = null
                paint.color = color
            }
            fun label(text: String, x: Float, y: Float, size: Float, color: Int, align: Paint.Align = Paint.Align.LEFT, bold: Boolean = false) {
                fill(color)
                paint.textSize = size
                paint.textAlign = align
                paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                canvas.drawText(text, x, y, paint)
            }
            canvas.drawColor(surface)
            canvas.save()
            canvas.translate(shiftX * density, shiftY * density)
            canvas.scale(scale * density, scale * density)
            val bounds = Rect(locate(Offset.Zero), locate(Offset(size.width, size.height)))
            val grid = if (scale < .45f) 80f else 32f
            fill(outline)
            paint.alpha = 95
            for (i in floor(bounds.left / grid).toInt()..ceil(bounds.right / grid).toInt())
                for (j in floor(bounds.top / grid).toInt()..ceil(bounds.bottom / grid).toInt())
                    canvas.drawCircle(i * grid, j * grid, .9f / scale, paint)
            for (cable in cables) {
                val color = if (cable.connection.types.isEmpty() || cable.connection.readOnly) muted else accent
                fill(color)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.4f
                if (cable.connection.types.isEmpty() || cable.connection.readOnly) paint.pathEffect = dash
                canvas.drawPath(cable.path, paint)
                val end = cable.points.last()
                fill(color)
                val arrow = Path().apply {
                    moveTo(end.x - 7f, end.y); lineTo(end.x - 16f, end.y - 4f); lineTo(end.x - 16f, end.y + 4f); close()
                }
                canvas.drawPath(arrow, paint)
            }
            for (cable in cables) {
                val pos = cable.label
                val text = cable.connection.types.joinToString("+") { it.label }.ifEmpty { "空类型" }
                paint.typeface = Typeface.DEFAULT
                paint.textSize = 11f
                val width = paint.measureText(text) / 2 + 4f
                fill(surface)
                canvas.drawRoundRect(pos.x - width, pos.y - 16f, pos.x + width, pos.y - 1f, 4f, 4f, paint)
                label(text, pos.x, pos.y - 5f, 11f, ink, Paint.Align.CENTER)
            }
            for ((radio, members) in nodes.filter { it.module.radio != null }.groupBy { it.module.radio }) {
                val first = members.first()
                val origin = nodePosition(first, moving, nodes) - Offset(0f, first.rowOffset)
                val last = members.last()
                val bottom = nodePosition(last, moving, nodes).y + last.height
                fill(card)
                canvas.drawRoundRect(origin.x - 9f, origin.y, origin.x + NODE_WIDTH + 9f, bottom + 8f, 14f, 14f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.5f
                paint.color = muted
                canvas.drawRoundRect(origin.x - 9f, origin.y, origin.x + NODE_WIDTH + 9f, bottom + 8f, 14f, 14f, paint)
                label("网卡" + radio, origin.x + 7f, origin.y + 22f, 14f, ink, bold = true)
            }
            for (node in nodes) {
                val at = nodePosition(node, moving, nodes)
                val r = node.bounds(at)
                if (!r.overlaps(bounds)) continue
                fill(card)
                canvas.drawRoundRect(r.left, r.top, r.right, r.bottom, 12f, 12f, paint)
                paint.style = Paint.Style.STROKE
                paint.color = outline
                paint.strokeWidth = 1f
                canvas.drawRoundRect(r.left, r.top, r.right, r.bottom, 12f, 12f, paint)
                label(node.module.title(), r.left + 12f, r.top + 24f, 14f, ink, bold = true)
                val status = node.module.status.label
                val statusColor = when (node.module.status) {
                    ModuleStatus.ERROR, ModuleStatus.BLOCKED -> errorColor
                    ModuleStatus.WORKING -> accent
                    ModuleStatus.IDLE -> muted
                }
                label(status, r.left + 12f, r.top + 42f, 10f, statusColor)
                for (socket in node.left + node.right) {
                    val p = node.point(socket, at)
                    fill(if (socket.connection?.types?.isNotEmpty() == true) accent else surface)
                    canvas.drawCircle(p.x, p.y, 5.5f, paint)
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2f
                    paint.color = if (socket.connection?.types?.isEmpty() == true) muted else accent
                    canvas.drawCircle(p.x, p.y, 5.5f, paint)
                    label(socket.caption, p.x + if (socket.output) -12f else 12f, p.y + 4f, 11f, ink,
                        if (socket.output) Paint.Align.RIGHT else Paint.Align.LEFT)
                }
            }
            draft?.let { (port, end) ->
                val node = nodes.find { it.module.id == port.moduleId }
                val socket = node?.right?.find { it.port == port }
                if (node != null && socket != null) {
                    val start = node.point(socket, node.position)
                    val bend = max(32f, abs(start.x - end.x) * .45f)
                    val path = Path().apply {
                        moveTo(start.x, start.y)
                        cubicTo(start.x + bend, start.y, end.x - bend, end.y, end.x, end.y)
                    }
                    fill(accent); paint.style = Paint.Style.STROKE; paint.strokeWidth = 3f
                    canvas.drawPath(path, paint)
                    canvas.drawCircle(end.x, end.y, 6f, paint)
                }
            }
            canvas.restore()
        }
        Row(Modifier.align(Alignment.TopStart).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(text = "添加模块", enabled = !busy, onClick = {
                var p = locate(Offset(viewSize.width * .5f, viewSize.height * .5f)) - Offset(NODE_WIDTH / 2, 40f)
                while (nodes.any { it.bounds(it.position).inflate(12f).overlaps(Rect(p, p + Offset(NODE_WIDTH, 90f))) }) p += Offset(0f, 112f)
                onAdd(p)
            })
            TextButton(text = "查看全图", onClick = { fit() })
        }
    }
}
