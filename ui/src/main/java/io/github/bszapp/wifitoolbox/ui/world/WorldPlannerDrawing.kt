package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.*

internal val plannerCellSize = 26.dp

internal enum class Signal(val label: String) { Idle("无数据流"), Flow("有流"), Supplied("有供给") }

internal fun List<WorldBeltFlow>.signal(): Signal = when {
    isEmpty() -> Signal.Idle
    any { it.supplyCount > 0 } -> Signal.Supplied
    else -> Signal.Flow
}

/** 输出只看本阀的公布。外部电位上逆向灌入的流只点亮线路。 */
internal class PlannerSignals(world: WorldSnapshot) {
    val byPort = buildMap { for (p in world.connections) for (port in p.ports) put(port, p) }
    val byPipe = mutableMapOf<BeltCell, Signal>()
    val byCell = mutableMapOf<BeltCell, Signal>()
    private val lamps = mutableMapOf<WorldPort, Signal>()

    init {
        val sockets = world.sockets.associateBy { it.external }
        for (p in world.connections) {
            val active = p.loads.filter { it.supplies > 0 }.groupBy { it.index }
            fun signal(index: Int, output: WorldPort? = null): Signal {
                if (output == null) return when {
                    index in active -> Signal.Supplied
                    p.flows.isNotEmpty() -> Signal.Flow
                    else -> Signal.Idle
                }
                val own = p.flows.filter { it.owner == output }
                return when {
                    own.isEmpty() -> Signal.Idle
                    active[index].orEmpty().any { load -> own.any { it.id == load.flowId } } -> Signal.Supplied
                    else -> Signal.Flow
                }
            }
            p.ports.forEachIndexed { index, port ->
                val socket = sockets[port] ?: return@forEachIndexed
                lamps[socket.mapPort] = signal(index, port.takeIf { socket.direction == WorldModulePortDirection.OUTPUT })
            }
            p.belts.forEachIndexed { i, tile -> byCell[tile.beltCell()] = signal(p.ports.size + i) }
            p.pipes.forEachIndexed { i, tile -> byPipe[tile.beltCell()] = signal(p.ports.size + p.belts.size + i) }
        }
    }
    operator fun get(port: WorldPort) = lamps[port] ?: Signal.Idle
}

internal data class PlannerPaint(
    val paper: Color, val board: Color, val ink: Color, val muted: Color, val line: Color,
    val rim: Color, val accent: Color, val live: Color, val error: Color, val selected: Color,
) {
    fun color(signal: Signal) = when (signal) {
        Signal.Idle -> rim
        Signal.Flow -> accent
        Signal.Supplied -> live
    }
}

// 从当前主题主色偏转色相，让动态取色和深色主题下的供给仍与普通流分开。
private fun readable(tint: Color, paper: Color, background: Color, ink: Color, minimum: Float): Color {
    fun contrast(a: Float, b: Float) = (max(a, b) + .05f) / (min(a, b) + .05f)
    val face = paper.luminance()
    val floor = background.luminance()
    for (i in 0..16) {
        val test = lerp(tint, ink, i / 16f)
        val y = test.luminance()
        if (min(contrast(y, face), contrast(y, floor)) >= minimum) return test
    }
    return ink
}

private fun supplyTint(color: Color, dark: Boolean): Color {
    val r = color.red
    val g = color.green
    val b = color.blue
    val hi = maxOf(r, g, b)
    val span = hi - minOf(r, g, b)
    val hue = when {
        span < .01f -> 0f
        hi == r -> (g - b) / span
        hi == g -> 2 + (b - r) / span
        else -> 4 + (r - g) / span
    }
    val degrees = (hue * 60 + 360) % 360
    // 紫色和蓝色的Monet主色更接近，供给色移至绿色或青色区域。
    val contrastHue = (degrees + if (degrees in 195f..302f) 258f else 128f) % 360
    return Color.hsv(contrastHue, (span / hi.coerceAtLeast(.01f)).coerceIn(.74f, .92f), if (dark) .90f else .6f)
}

@Composable
internal fun plannerPaint(): PlannerPaint {
    val c = MiuixTheme.colorScheme
    val dark = c.surface.luminance() < .4f
    val ink = lerp(c.onSurface, c.primary, .16f)
    val paper = if (dark) c.surfaceContainerHighest else c.surface
    val board = if (dark) lerp(lerp(c.surface, c.surfaceContainerHighest, .52f), c.primary, .094f) else lerp(c.surface, c.primary, .043f)
    return remember(paper, board, ink, c.primary, c.error, c.tertiaryContainer) {
        val accent = readable(lerp(c.primary, c.onSurface, if (dark) .25f else .12f), paper, board, ink, 4.1f)
        PlannerPaint(paper, board, ink, lerp(paper, ink, if (dark) .76f else .67f),
            lerp(paper, ink, if (dark) .25f else .17f), lerp(board, ink, if (dark) .66f else .48f),
            accent, readable(lerp(supplyTint(c.primary, dark), paper, if (dark) .27f else .06f), paper, board, ink, 3.75f),
            readable(c.error, paper, board, ink, 4.1f), lerp(paper, accent, .16f))
    }
}

internal fun square(center: Offset, side: Float) = Rect(center - Offset(side / 2, side / 2), Size(side, side))

internal fun DrawScope.drawMapGrid(p: PlannerPaint, origin: Offset, unit: Float) {
    drawRect(p.board)
    val stride = if (unit < 8.dp.toPx()) 5 else 1
    val step = unit * stride
    val start = origin - Offset(unit / 2, unit / 2)
    val x0 = start.x - floor(start.x / step) * step
    val y0 = start.y - floor(start.y / step) * step
    val grid = lerp(p.board, p.rim, if (p.board.luminance() < .4f) .23f else .143f)
    val width = (.65f * density).coerceAtLeast(1f)
    var x = x0
    while (x < size.width) {
        drawLine(grid, Offset(x, 0f), Offset(x, size.height), width)
        x += step
    }
    var y = y0
    val dots = if (step / density > 14f) (0..ceil(size.width / step).toInt()).map { Offset(x0 + it * step, 0f) } else emptyList()
    while (y < size.height) {
        drawLine(grid, Offset(0f, y), Offset(size.width, y), width)
        if (dots.isNotEmpty()) withTransform({ translate(0f, y) }) {
            drawPoints(dots, androidx.compose.ui.graphics.PointMode.Points, p.rim, width * 2.2f, StrokeCap.Round, alpha = .42f)
        }
        y += step
    }
}

private fun DrawScope.trace(path: Path, unit: Float, signal: Signal, p: PlannerPaint) {
    val idle = signal == Signal.Idle
    val dash = if (idle) PathEffect.dashPathEffect(floatArrayOf(.14f * unit, .11f * unit)) else null
    val width = unit * when (signal) {
        Signal.Idle -> .074f
        Signal.Flow -> .115f
        Signal.Supplied -> .17f
    }
    drawPath(path, p.paper, style = Stroke(.26f * unit))
    drawPath(path, p.color(signal), style = Stroke(max(width, 1f), pathEffect = dash))
}

private fun DrawScope.segment(a: Offset, b: Offset, unit: Float, signal: Signal, p: PlannerPaint) {
    trace(Path().apply { moveTo(a.x, a.y); lineTo(b.x, b.y) }, unit, signal, p)
}

/** 按两条开边绘制轨道。弯带采用相切的四分之一圆，带面横纹没有方向。 */
internal fun DrawScope.drawNetworkPipe(at: Offset, end: Offset, unit: Float, type: WorldBeltType,
    signal: Signal, p: PlannerPaint, tint: Color?, focus: Offset?) {
    val sides = WorldBeltEdge.entries.filter { type.connects(it.dx, it.dy) }
        .map { Offset(it.dx.toFloat(), it.dy.toFloat()) }
    val a = if (type.straight) sides.first { it.x + it.y < 0f } else sides.first()
    val b = if (type.straight) -a else sides.last()
    val offset = if (type.straight && (end-at).let { it.x + it.y < 0f }) -1f else 1f
    fun line(start: Offset, stop: Offset) = Path().apply {
        val from = start + a * (unit * .5f * offset)
        val to = stop + b * (unit * .5f * offset)
        moveTo(from.x, from.y)
        if (type.straight) lineTo(to.x, to.y) else quadraticTo(start.x, start.y, to.x, to.y)
    }
    val path = line(at, end)
    drawPath(path, tint ?: p.muted, style = Stroke(unit * .34f))
    drawPath(path, if (tint == null) p.paper else lerp(p.paper, tint, .32f), style = Stroke(unit * .285f))
    drawPath(path, p.color(signal), style = Stroke(unit * .13f))
    if (focus != null) {
        val segment = line(focus, focus)
        drawPath(segment, p.accent, style = Stroke(unit * .43f))
        drawPath(segment, lerp(p.paper, p.accent, .33f), style = Stroke(unit * .31f))
        drawPath(segment, p.color(signal), style = Stroke(unit * .13f))
        for (side in listOf(a, b)) {
            val across = Offset(side.y, -side.x) * (.215f * unit)
            val edge = focus + side * (.48f * unit)
            drawLine(p.accent, edge - across, edge + across, unit * .055f)
        }
    }
}

internal fun DrawScope.drawTrack(at: Offset, unit: Float, type: WorldBeltType, signal: Signal, p: PlannerPaint) {
    val turn = when (type.connections) {
        WorldBeltEdge.EAST.mask or WorldBeltEdge.WEST.mask -> 0
        WorldBeltEdge.NORTH.mask or WorldBeltEdge.SOUTH.mask -> 1
        WorldBeltEdge.NORTH.mask or WorldBeltEdge.EAST.mask -> 0
        WorldBeltEdge.EAST.mask or WorldBeltEdge.SOUTH.mask -> 1
        WorldBeltEdge.SOUTH.mask or WorldBeltEdge.WEST.mask -> 2
        else -> 3
    }
    val h = .5f * unit
    withTransform({ translate(at.x, at.y); rotate(turn * 90f, Offset.Zero) }) {
        val track = Path().apply {
            if (type.straight) { moveTo(-h, 0f); lineTo(h, 0f) }
            else arcTo(Rect(0f, -unit, unit, 0f), 180f, -90f, true)
        }
        drawPath(track, p.rim, style = Stroke(unit * .66f))
        drawPath(track, p.line, style = Stroke(unit * .59f))
        drawPath(track, p.board, style = Stroke(unit * .49f))
        if (unit > 12.dp.toPx()) {
            val count = if (type.straight) 5 else 4
            repeat(count) { n ->
                val t = (n + .5f) / count
                val angle = (PI * .5 * t).toFloat()
                val a = if (type.straight) Offset(unit * t - h, 0f) else Offset(h, -h)
                val d = if (type.straight) Offset(0f, 1f) else Offset(-cos(angle), sin(angle))
                val radius = if (type.straight) 0f else h
                drawLine(p.rim, a + d * (radius - unit * .25f), a + d * (radius + unit * .25f),
                    max(1f, unit * .023f), alpha = .65f)
            }
        }
        trace(track, unit, signal, p)
    }
}

private fun DrawScope.housing(rect: Rect, unit: Float, p: PlannerPaint, small: Boolean) {
    val box = rect.deflate(unit * if (small) .038f else .044f)
    val cut = unit * if (small) .078f else .19f
    val path = Path().apply {
        moveTo(box.left + cut, box.top)
        lineTo(box.right - cut, box.top)
        lineTo(box.right, box.top + cut)
        lineTo(box.right, box.bottom - cut)
        lineTo(box.right - cut, box.bottom)
        lineTo(box.left + cut, box.bottom)
        lineTo(box.left, box.bottom - cut)
        lineTo(box.left, box.top + cut)
        close()
    }
    withTransform({ translate(0f, unit * .045f) }) { drawPath(path, p.rim, alpha = .29f) }
    drawPath(path, p.paper)
    drawPath(path, p.rim, style = Stroke(max(1f, unit * .035f), join = StrokeJoin.Round))
    if (small) return
    val inset = box.deflate(cut * 1.1f)
    for (a in listOf(inset.topLeft, inset.topRight, inset.bottomLeft, inset.bottomRight)) {
        drawCircle(p.rim, unit * .04f, a, alpha = .65f)
    }
    for (n in -2..2) {
        val a = box.bottomCenter + Offset(n * .115f * unit, -.075f * unit)
        drawLine(p.rim, a, a - Offset(0f, unit * .08f), max(1f, unit * .026f))
    }
}

private fun DrawScope.lineDevice(kind: ModuleKind, at: Offset, u: Float, turns: Int, p: PlannerPaint,
    lamps: Map<WorldBeltEdge, Signal>) {
    val rect = square(at, u)
    housing(rect, u, p, true)
    val ring = .265f * u
    fun leg(edge: WorldBeltEdge) {
        val a = at + Offset(edge.dx.toFloat(), edge.dy.toFloat()) * (u / 2)
        val signal = lamps[edge] ?: Signal.Idle
        drawLine(p.line, at, a, u * .45f)
        segment(at, a, u, signal, p)
    }
    val bridge = kind == LogisticsBridgeModule.kind || kind == PipeBridgeModule.kind
    if (kind.id == "pipeJunction") {
        for (edge in WorldBeltEdge.entries) leg(edge)
        drawCircle(p.color(lamps.values.maxOrNull() ?: Signal.Idle), u * .32f, at)
        drawCircle(p.paper, u * .21f, at)
        return
    }
    if (bridge || kind == JunctionModule.kind) {
        val horizontal = WorldBeltEdge.EAST.rotated(turns)
        val vertical = WorldBeltEdge.NORTH.rotated(turns)
        leg(vertical)
        leg(vertical.opposite())
        if (bridge) {
            rotate(90f * turns, at) {
                val path = Path().apply {
                    moveTo(at.x - u / 2, at.y)
                    cubicTo(at.x - u * .12f, at.y, at.x - u * .27f, at.y - u * .22f, at.x, at.y - u * .22f)
                    cubicTo(at.x + u * .27f, at.y - u * .22f, at.x + u * .12f, at.y, at.x + u / 2, at.y)
                }
                drawPath(path, p.rim, style = Stroke(u * .36f))
                trace(path, u, lamps[horizontal] ?: Signal.Idle, p)
            }
            return
        }
        leg(horizontal)
        leg(horizontal.opposite())
    } else {
        leg(WorldBeltEdge.NORTH.rotated(turns))
        leg(WorldBeltEdge.SOUTH.rotated(turns))
    }
    drawCircle(p.paper, ring, at)
    drawCircle(p.muted, ring, at, style = Stroke(u * .038f))
    rotate(turns * 90f, at) {
        when (kind) {
            JunctionModule.kind -> drawCircle(p.color(lamps.values.maxOrNull() ?: Signal.Idle), ring * .52f, at)
            OneWayValveModule.kind -> drawPath(Path().apply {
                moveTo(at.x - u * .16f, at.y - u * .12f)
                lineTo(at.x + u * .16f, at.y - u * .12f)
                lineTo(at.x, at.y + u * .17f)
                close()
            }, p.ink)
            else -> for (i in -1..1) {
                val y = at.y + i * .10f * u
                val w = u * (.145f - abs(i) * .04f)
                drawLine(p.ink, Offset(at.x - w, y), Offset(at.x + w, y), u * .052f, StrokeCap.Round)
            }
        }
    }
}

internal fun DrawScope.moduleGlyph(kind: ModuleKind?, at: Offset, side: Float, p: PlannerPaint) {
    // 统一的24格图标坐标系，工具栏和地图共用轮廓。
    withTransform({ translate(at.x - side / 2, at.y - side / 2); scale(side / 24, side / 24, Offset.Zero) }) {
        val stroke = Stroke(1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun wire(x: Int, y: Int, a: Int, b: Int, color: Color = p.ink) =
            drawLine(color, Offset(x.toFloat(), y.toFloat()), Offset(a.toFloat(), b.toFloat()), 1.65f, StrokeCap.Round)
        fun frame(x: Int, y: Int, width: Int, height: Int, color: Color = p.ink) = drawRoundRect(
            color, Offset(x.toFloat(), y.toFloat()), Size(width.toFloat(), height.toFloat()), CornerRadius(1.4f), style = stroke)
        fun dot(x: Int, y: Int, radius: Float = 2f) = drawCircle(p.ink, radius, Offset(x.toFloat(), y.toFloat()), style = stroke)
        when (kind?.id) {
            null -> {
                frame(4, 4, 16, 16)
                frame(8, 8, 8, 8, p.accent)
                for (x in 8..16 step 4) {
                    wire(x, 1, x, 4); wire(x, 20, x, 23)
                    wire(1, x, 4, x); wire(20, x, 23, x)
                }
            }
            "logicCalculator" -> {
                frame(3, 2, 18, 20)
                wire(7, 7, 17, 7, p.accent)
                for (x in 7..17 step 5) for (y in 12..17 step 5) wire(x, y, x + 1, y)
            }
            "logicGenerator" -> {
                wire(2, 17, 6, 17); wire(6, 17, 6, 7); wire(6, 7, 13, 7)
                wire(13, 7, 13, 17); wire(13, 17, 19, 17); wire(19, 17, 19, 7); wire(19, 7, 22, 7)
            }
            "scanner" -> {
                dot(12, 12, 9.5f); dot(12, 12, 5f)
                wire(12, 12, 20, 4, p.accent)
            }
            "pipeBridge" -> {
                wire(12, 1, 12, 23); wire(1, 12, 6, 12, p.accent); wire(18, 12, 23, 12, p.accent)
                drawArc(p.accent, 180f, 180f, false, Offset(6f,6f), Size(12f,12f), style = stroke)
            }
            "pipeJunction" -> {
                wire(1, 12, 23, 12); wire(12, 1, 12, 23); dot(12, 12, 6f)
            }
            "warehouseSource" -> {
                frame(3, 3, 18, 18); frame(8, 8, 8, 8, p.accent)
                wire(12, 1, 12, 7); wire(12, 17, 12, 23)
                wire(1, 12, 7, 12); wire(17, 12, 23, 12)
            }
            "warehouseSegment" -> {
                frame(1, 5, 22, 14); frame(8, 8, 8, 8, p.accent)
                wire(2, 12, 8, 12); wire(16, 12, 22, 12)
            }
            "warehouseOutlet" -> {
                frame(1, 4, 22, 9); wire(12, 8, 12, 21, p.accent)
                wire(7, 16, 12, 21, p.accent); wire(17, 16, 12, 21, p.accent)
            }
            "networkAccess", "networkConverter" -> {
                frame(2, 2, 12, 20)
                wire(7, 19, 9, 19)
                val tip = if (kind?.id == "networkAccess") 8 else 22
                val tail = if (tip == 8) 22 else 8
                val wing = if (tip == 8) 12 else 18
                wire(tail, 11, tip, 11, p.accent)
                wire(wing, 7, tip, 11, p.accent)
                wire(wing, 15, tip, 11, p.accent)
            }
            "hotspot" -> {
                frame(2, 14, 20, 7); wire(5, 3, 5, 14); wire(19, 3, 19, 14)
                dot(12, 9, 2f); wire(7, 17, 11, 17, p.accent)
            }
            "connection" -> {
                for (n in 1..3) drawArc(p.ink, 220f, 100f, false, Offset(12f - n * 4.6f, 18f - n * 4.6f),
                    Size(n * 9.2f, n * 9.2f), style = stroke)
                dot(12, 19, 1f)
            }
            "capture" -> {
                frame(2, 4, 20, 16); wire(5, 12, 8, 12); wire(8, 12, 10, 8)
                wire(10, 8, 13, 16); wire(13, 16, 15, 12); wire(15, 12, 19, 12)
            }
            "securityAudit" -> {
                wire(4, 6, 12, 2); wire(12, 2, 20, 6); wire(20, 6, 20, 14)
                wire(20, 14, 12, 22); wire(12, 22, 4, 14); wire(4, 14, 4, 6)
                wire(9, 12, 11, 14, p.accent); wire(11, 14, 15, 9, p.accent)
            }
            "controlValve" -> {
                wire(2, 13, 7, 13); wire(17, 13, 22, 13); wire(12, 3, 12, 8)
                dot(12, 13, 5f); wire(9, 16, 15, 10)
            }
            else -> {
                frame(2, 2, 20, 20); frame(6, 6, 5, 5); frame(13, 13, 5, 5)
                wire(11, 8, 16, 8, p.accent); wire(8, 11, 8, 16, p.accent)
            }
        }
    }
}

@Composable
internal fun PlannerGlyph(kind: ModuleKind?, belt: Boolean = false, side: Dp = 24.dp) {
    val p = plannerPaint()
    Canvas(Modifier.size(side)) {
        when {
            belt -> drawTrack(center, size.width, WorldBeltType(WorldBeltEdge.WEST, WorldBeltEdge.EAST), Signal.Flow, p)
            kind != null && worldModuleContract(kind).map.singleCell -> lineDevice(kind, center, size.width, 1, p, emptyMap())
            else -> moduleGlyph(kind, center, size.width, p)
        }
    }
}

internal fun DrawScope.label(text: String, at: Offset, width: Float, font: Float, tint: Color, measurer: TextMeasurer) {
    if (text.isEmpty() || width <= 0 || font < 5.dp.toPx()) return
    val layout = measurer.measure(text, TextStyle(color = tint, fontSize = font.toSp(), fontWeight = FontWeight.SemiBold),
        softWrap = false, maxLines = 1, overflow = TextOverflow.Ellipsis,
        constraints = Constraints(maxWidth = width.roundToInt().coerceAtLeast(1)))
    drawText(layout, topLeft = at - Offset(layout.size.width / 2f, layout.size.height / 2f))
}

private fun DrawScope.drawSocket(at: Offset, edge: WorldBeltEdge, u: Float, p: PlannerPaint, signal: Signal,
    socket: BeltSocket, hints: Boolean, measurer: TextMeasurer) {
    val axis = Offset(edge.dx.toFloat(), edge.dy.toFloat())
    val end = at + axis * (u / 2)
    if (socket.pipe) {
        val socketCenter = end - axis * (u * .18f)
        drawLine(p.muted, socketCenter, end, u * .34f)
        drawCircle(p.accent, u * .23f, socketCenter)
        drawCircle(p.paper, u * .17f, socketCenter)
        drawCircle(p.color(signal), u * .115f, socketCenter)
        if (hints) socket.label?.let { label(it, at, u * .54f, u * .19f, p.ink, measurer) }
        return
    }
    rotate(edge.ordinal * 90f, end) {
        val body = end - Offset(u * .237f, 0f)
        drawRoundRect(p.paper, body, Size(.474f * u, .215f * u), CornerRadius(.054f * u))
        drawRoundRect(p.rim, body, Size(.474f * u, .215f * u), CornerRadius(.054f * u),
            style = Stroke(max(1f, u * .024f)))
        val lit = p.color(signal)
        if (signal == Signal.Idle) {
            for (n in -1..1) {
                val x = end.x + n * u * .127f
                drawLine(lit, Offset(x - u * .043f, end.y + u * .1f), Offset(x + u * .043f, end.y + u * .1f), u * .068f)
            }
        } else {
            drawRoundRect(lit, end + Offset(-.165f * u, .047f * u), Size(.33f * u, .116f * u), CornerRadius(u * .032f))
            drawLine(lit, end, end + Offset(0f, .1f * u), u * if (signal == Signal.Supplied) .17f else .115f)
        }
        if (hints && socket.direction != WorldModulePortDirection.LINE) {
            val y = if (socket.output) -.052f else .052f
            val point = end + Offset(0f, (.32f + y) * u)
            for (sign in listOf(-1, 1)) drawLine(p.ink, point, point + Offset(.1f * sign, -2 * y) * u,
                max(1f, .046f * u), StrokeCap.Round)
        }
    }
    if (hints && socket.port.moduleId == 0L) return
    val text = socket.label ?: return
    label(text, at - axis * (if (hints) .095f else -.025f) * u, u * .78f, u * .295f, p.muted, measurer)
}

internal fun DrawScope.drawMapDevice(
    device: BeltDevice, at: Offset, u: Float, cameraTurns: Int, p: PlannerPaint, signals: PlannerSignals,
    measurer: TextMeasurer, name: String?, caption: String?, status: ModuleStatus?, icons: Boolean, hints: Boolean,
) {
    val sockets = device.sockets()
    val turns = (if (device.junction) 0 else device.turns) + cameraTurns
    val kind = device.kind
    if (kind != null && device.singleCell) {
        val lamps = sockets.associate { socket ->
            val normal = socket.outward.rotated(cameraTurns)
            checkNotNull(WorldBeltEdge.fromDelta(normal.x, normal.y)) to signals[socket.port]
        }
        lineDevice(kind, at, u, turns, p, lamps)
        return
    }
    val radius = Offset(device.radiusX + .5f, device.radiusY + .5f).turn(cameraTurns) * u
    val extent = Offset(abs(radius.x), abs(radius.y))
    val box = Rect(at - extent, at + extent)
    housing(box, u, p, false)
    if (kind in warehouseKinds) {
        val lamp = if (status == ModuleStatus.WORKING) p.live else p.muted
        val outlet = kind == WarehouseOutlet.kind
        for (sx in listOf(-1f, 1f)) for (sy in listOf(-1f, 1f)) {
            val pos = at + Offset(sx * (extent.x - u * .26f), sy * (extent.y - u * .26f))
            drawCircle(lamp, u * .085f, pos)
        }
        if (outlet) {
            rotate(90f * turns, at) {
                if (name != null) label(name, at - Offset(0f, u * .08f), u * 2.2f, u * .31f, p.ink, measurer)
                else moduleGlyph(kind, at, u * .48f, p)
            }
            val socket = sockets.single()
            val edge = socket.outward.rotated(cameraTurns)
            drawSocket(at, checkNotNull(WorldBeltEdge.fromDelta(edge.x, edge.y)), u, p,
                signals[socket.port], socket, hints, measurer)
            return
        }
    }
    val scale = if (device.isCore) 1.85f else 1f
    val short = min(box.width, box.height)
    val height = min(short, 3 * u * scale)
    val control = kind == ControlValveModule.kind
    if (control) {
        for (socket in sockets) {
            val axis = socket.outward.point.turn(cameraTurns)
            val start = at + (socket.cell - device.center).point.turn(cameraTurns) * u + axis * (.4f * u)
            val joint = at + axis * (.81f * u)
            val path = Path().apply {
                moveTo(start.x, start.y)
                val corner = start - axis * (.59f * u)
                lineTo(corner.x, corner.y)
                lineTo(joint.x, joint.y)
                lineTo(at.x, at.y)
            }
            drawPath(path, p.line, style = Stroke(.28f * u, join = StrokeJoin.Round))
            trace(path, u, signals[socket.port], p)
        }
        drawCircle(p.paper, u * .36f, at)
        drawCircle(p.ink, u * .36f, at, style = Stroke(u * .045f))
        rotate(90f * turns, at) {
            drawLine(p.ink, at + Offset(-.2f, .2f) * u, at + Offset(.2f, -.2f) * u, .065f * u, StrokeCap.Round)
        }
    } else {
        val showCaption = !caption.isNullOrBlank() && u >= 32.dp.toPx()
        val width = box.width - u * .71f
        if (icons) {
            val offset = if (name == null) 0f else if (showCaption) -.40f else -.25f
            moduleGlyph(kind, at + Offset(0f, offset * scale * u), height * .29f, p)
        }
        name?.let {
            val y = if (icons) .49f else if (showCaption) -.13f else 0f
            val font = minOf(.4f * u * scale, width / it.length.coerceAtLeast(1), 22.dp.toPx())
            label(it, at + Offset(0f, u * scale * y), width, font.coerceAtLeast(.26f * u), p.ink, measurer)
        }
        if (showCaption) {
            val tint = when (status) {
                ModuleStatus.ERROR -> p.error
                ModuleStatus.WORKING -> p.live
                ModuleStatus.BLOCKED -> p.accent
                else -> p.muted
            }
            label(caption.orEmpty(), at + Offset(0f, if (icons) .88f * u else .35f * u), width,
                min(.245f * u, 14.dp.toPx()), tint, measurer)
        }
    }
    for (socket in sockets) {
        val center = at + (socket.cell - device.center).point.turn(cameraTurns) * u
        val edge = socket.outward.rotated(cameraTurns)
        drawSocket(center, checkNotNull(WorldBeltEdge.fromDelta(edge.x, edge.y)), u, p,
            signals[socket.port], socket, hints, measurer)
    }
}
