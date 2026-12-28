package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.*
import kotlin.math.*

private const val tau = 6.2831853f
private fun radial(angle: Float, r: Float) = Offset(cos(angle) * r, sin(angle) * r)
private fun Offset.unit() = this / getDistance().coerceAtLeast(.0001f)
private fun contour(points: List<Offset>, loop: Boolean = true) = Path().apply {
    moveTo(points[0].x, points[0].y)
    for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
    if (loop) close()
}

/** 坐标和高度以地图格为单位，轴向剖面、圆截面管和转动部件都在投影前生成。 */
internal class PlannerModels(
    scope: DrawScope,
    private val scene: PlannerScene3D,
    private val p: PlannerPaint,
    private val signals: PlannerSignals,
    private val measurer: TextMeasurer,
    private val angle: Float,
) : DrawScope by scope {
    private val u = scene.cell
    private val detail = u >= 38.dp.toPx()
    private val close = u >= 76.dp.toPx()
    private val dark = p.board.luminance() < .4f
    private val light = if (dark) p.ink else p.paper
    private val shade = if (dark) p.board else p.ink
    private val steel = lerp(p.paper, p.ink, if (dark) .31f else .25f)
    private val graphite = lerp(p.board, p.ink, if (dark) .145f else .73f)
    private val ceramic = lerp(p.paper, p.accent, .085f)
    private val inkEdge = lerp(p.muted, p.ink, .47f)
    private val glass = lerp(p.paper, p.accent, .38f)
    private val segments = if (close) 40 else if (detail) 24 else 14
    private var origin = Offset.Zero
    private fun screen(a: Offset, z: Float) = scene.vertex(origin + a * u, z)
    private fun thick(value: Float) = max(.75f, u * value)
    private fun line(a: Offset, b: Offset, z: Float, color: Color, width: Float) {
        drawLine(color, screen(a, z), screen(b, z), thick(width), StrokeCap.Round)
    }
    private fun ring(center: Offset, r: Float, n: Int = segments, phase: Float = 0f) =
        List(n) { center + radial(phase + tau * it / n, r) }
    private fun plate(center: Offset, w: Float, h: Float, cut: Float = .04f): List<Offset> {
        val x = w * .5f
        val y = h * .5f
        val bevel = minOf(x, y, cut)
        return listOf(Offset(-x + bevel, -y), Offset(x - bevel, -y), Offset(x, -y + bevel), Offset(x, y - bevel),
            Offset(x - bevel, y), Offset(-x + bevel, y), Offset(-x, y - bevel), Offset(-x, -y + bevel)).map { center + it }
    }

    /** 凸轮廓按高度挤出。面法线决定明暗，背面不参与不透明材质的绘制。 */
    private fun solid(base: List<Offset>, bottom: Float, top: Float, color: Color, upper: List<Offset> = base,
        transparent: Boolean = false, rim: Boolean = true) {
        val low = base.map { screen(it, bottom) }
        val high = upper.map { screen(it, top) }
        val path = Path()
        for (i in base.indices) {
            val j = (i + 1) % base.size
            val d = low[j] - low[i]
            val height = high[i] - low[i]
            if (d.x * height.y - d.y * height.x < 0f && !transparent) continue
            val normal = (base[j] - base[i]).unit().turn(3)
            val luminosity = (.44f - normal.x * .38f - normal.y * .26f).coerceIn(0f, 1f)
            val tint = if (transparent) lerp(glass, light, luminosity).copy(alpha = if (d.x > 0) .06f else .20f)
                else lerp(lerp(color, shade, .51f), lerp(color, light, .4f), luminosity)
            path.reset()
            path.moveTo(low[i].x, low[i].y)
            path.lineTo(low[j].x, low[j].y)
            path.lineTo(high[j].x, high[j].y)
            path.lineTo(high[i].x, high[i].y)
            path.close()
            drawPath(path, tint)
            if (!transparent && rim && base.size <= 12 && (high[i] - low[i]).getDistance() > thick(.08f)) {
                drawLine(inkEdge, low[i], high[i], thick(.011f))
                drawLine(inkEdge, low[i], low[j], thick(.014f))
            }
            if (transparent && d.x <= 0f && i % max(1, base.size / 7) == 0) {
                drawLine(light, low[i], high[i], thick(.012f), alpha = .56f)
            }
        }
        val lid = contour(high)
        val box = lid.getBounds()
        if (transparent) {
            drawPath(lid, Brush.linearGradient(0f to glass.copy(alpha = .19f), .23f to light.copy(alpha = .08f),
                .24f to light.copy(alpha = .29f), .31f to light.copy(alpha = .09f), .33f to light.copy(alpha = .24f),
                .35f to glass.copy(alpha = .038f), .74f to glass.copy(alpha = .05f), 1f to light.copy(alpha = .28f),
                start = box.topLeft, end = box.bottomRight))
            drawPath(lid, glass, alpha = .72f, style = Stroke(thick(.022f), join = StrokeJoin.Round))
            drawPath(lid, light, alpha = .7f, style = Stroke(thick(.009f), join = StrokeJoin.Round))
        } else {
            drawPath(lid, Brush.linearGradient(listOf(lerp(color, light, .14f), color, lerp(color, shade, .09f)),
                start = box.topLeft, end = box.bottomRight))
            if (rim) drawPath(lid, inkEdge, alpha = .84f, style = Stroke(thick(.015f), join = StrokeJoin.Round))
        }
    }

    private fun disc(at: Offset, r: Float, bottom: Float, top: Float, tint: Color, n: Int = segments) =
        solid(ring(at, r, n), bottom, top, tint, rim = r > .12f)

    private fun luminous(points: List<Offset>, color: Color, width: Float, idle: Boolean = false) {
        val path = contour(points, false)
        val dash = if (idle) PathEffect.dashPathEffect(floatArrayOf(.13f * u, .095f * u)) else null
        if (!idle) drawPath(path, color, alpha = .23f, style = Stroke(thick(width * 2.3f), cap = StrokeCap.Round))
        drawPath(path, color, style = Stroke(thick(width), cap = StrokeCap.Butt, join = StrokeJoin.Round, pathEffect = dash))
        if (!idle && detail) drawPath(path, light, alpha = .43f, style = Stroke(thick(width * .22f)))
    }

    private fun arc(at: Offset, radius: Float, z: Float, start: Float, angle: Float, width: Float, color: Color) {
        val n = max(4, (segments * abs(angle) / tau).roundToInt())
        drawPath(contour(List(n + 1) { screen(at + radial(start + angle * it / n, radius), z) }, false), color,
            style = Stroke(thick(width), cap = StrokeCap.Round))
    }

    /** 每个采样点使用与切线垂直的圆截面。先画背壁，再画流芯，最后封上透光前壁和金属箍。 */
    private fun pipe(points: List<Offset>, height: Float, r: Float, state: Signal, collars: Boolean = false,
        rise: (Float) -> Float = { 0f }) {
        val last = points.lastIndex
        val z = FloatArray(points.size) { height + rise(it.toFloat() / last) }
        val normals = points.indices.map { i -> (points[min(i + 1, last)] - points[max(i - 1, 0)]).unit().turn(1) }
        val n = if (close) 20 else if (detail) 14 else 8
        fun section(i: Int, radius: Float, center: Offset = points[i]): List<Offset> = List(n) { side ->
            val theta = tau * side / n
            screen(center + normals[i] * (cos(theta) * radius), z[i] + sin(theta) * radius)
        }
        val shape = points.indices.map { section(it, r) }
        val tint = p.color(state)
        val shadow = contour(points.map { screen(it, .01f) }, false)
        drawPath(shadow, shade, alpha = .19f, style = Stroke(thick(r * 2.25f)))
        val shell = Path()
        fun skin(a: List<Offset>, b: List<Offset>, isGlass: Boolean, front: Boolean) {
            for (j in 0 until n) {
                val k = (j + 1) % n
                val along = b[j] - a[j]
                val across = a[k] - a[j]
                val near = along.x * across.y - along.y * across.x < 0f
                if (front != near) continue
                val phase = (j + .5f) * tau / n
                val lit = (.45f + .42f * sin(phase) - .24f * cos(phase)).coerceIn(.02f, .98f)
                val surface = if (!isGlass) lerp(graphite, light, lit * lit) else if (front) {
                    lerp(glass, light, lit).copy(alpha = .08f + .12f * lit + if (lit > .9f) .24f else 0f)
                } else lerp(p.board, steel, .11f + .65f * lit)
                shell.reset()
                shell.moveTo(a[j].x, a[j].y)
                shell.lineTo(b[j].x, b[j].y)
                shell.lineTo(b[k].x, b[k].y)
                shell.lineTo(a[k].x, a[k].y)
                shell.close()
                drawPath(shell, surface)
            }
        }
        for (i in 0 until last) skin(shape[i], shape[i + 1], true, false)
        val core = points.indices.map { screen(points[it], z[it]) }
        drawPath(contour(core, false), p.paper, alpha = .84f, style = Stroke(thick(r * 1.27f), join = StrokeJoin.Round))
        luminous(core, tint, r * when (state) { Signal.Idle -> .30f; Signal.Flow -> .66f; Signal.Supplied -> .93f }, state == Signal.Idle)
        for (i in 0 until last) skin(shape[i], shape[i + 1], true, true)
        for (sign in listOf(-1f, 1f)) {
            val edge = points.indices.map { screen(points[it] + normals[it] * (r * .85f * sign), z[it] + .48f * r) }
            drawPath(contour(edge, false), if (sign > 0f) light else steel, alpha = .73f, style = Stroke(thick(.019f)))
        }
        if (collars) for (i in listOf(0, last)) {
            val step = normals[i].turn(if (i == 0) 3 else 1) * (r * .31f)
            val ring = section(i, r * 1.17f)
            val lip = section(i, r * 1.17f, points[i] + step)
            skin(ring, lip, false, true)
            drawPath(contour(lip), graphite, alpha = .72f, style = Stroke(thick(.013f)))
            if (detail) drawPath(contour(ring), light, alpha = .65f, style = Stroke(thick(.012f)))
        }
    }

    // 与俯视轨道同宽。每个截面独立确定法线，弯道两端与相邻直带严格相切。
    private fun conveyor(
        state: Signal, divisions: Int, slats: Int,
        center: (Float) -> Offset, normal: (Float) -> Offset, rise: (Float) -> Float = { 0f },
    ) {
        val n = divisions
        val path = List(n + 1) { center(it.toFloat() / n) }
        val sides = List(n + 1) { normal(it.toFloat() / n) }
        val z = FloatArray(n + 1) { railHeight + rise(it.toFloat() / n) }
        fun edge(side: Float, height: Float) = List(n + 1) { i -> screen(path[i] + sides[i] * side, z[i] + height) }
        fun strip(a: List<Offset>, b: List<Offset>, tint: Color) {
            drawPath(contour(a + b.asReversed()), tint)
        }
        fun outline(a: List<Offset>, tint: Color, width: Float) {
            drawPath(contour(a, false), tint, style = Stroke(thick(width), join = StrokeJoin.Round))
        }
        val bottom = edge(-.33f, -.15f)
        val front = edge(.33f, -.15f)
        strip(bottom, front, shade)
        val surfaceA = edge(-.33f, 0f)
        val surfaceB = edge(.33f, 0f)
        strip(bottom, surfaceA, graphite)
        strip(front, surfaceB, graphite)
        for (i in listOf(0,n)) drawPath(contour(listOf(bottom[i],front[i],surfaceB[i],surfaceA[i])), steel)
        strip(surfaceA, surfaceB, lerp(p.paper, p.ink, .29f))
        for (i in 0 until slats) {
            val t = (i + .5f) / slats
            val a = center(t)
            val side = normal(t) * .263f
            val h = railHeight + rise(t)
            val l = screen(a - side, h)
            val r = screen(a + side, h)
            drawLine(graphite, l, r, thick(.056f))
            drawLine(steel, l, r, thick(.036f))
            if (detail) line(a - side,a + side,h + .014f,light,.012f)
        }
        strip(edge(-.118f, .016f), edge(.118f, .016f), p.paper)
        val size = when (state) { Signal.Idle -> .039f; Signal.Flow -> .061f; Signal.Supplied -> .091f }
        if (state == Signal.Idle) {
            for (i in 0 until slats) {
                val a = (i + .17f) / slats
                val b = (i + .83f) / slats
                drawLine(p.rim, screen(center(a), railHeight + rise(a) + .018f),
                    screen(center(b), railHeight + rise(b) + .018f), thick(size * 2))
            }
        } else strip(edge(-size, .018f), edge(size, .018f), p.color(state))
        for (sign in listOf(-1f, 1f)) {
            val outer = edge(.33f * sign, .048f)
            val inner = edge(.263f * sign, .048f)
            strip(edge(.263f * sign, 0f), inner, graphite)
            strip(edge(.33f * sign, 0f), outer, steel)
            strip(inner, outer, ceramic)
            outline(outer, inkEdge, .018f)
            outline(inner, p.muted, .012f)
        }
    }

    private fun straight(a: Offset, b: Offset, signal: Signal, rise: ((Float) -> Float)? = null) {
        val axis = b - a
        val side = axis.unit().turn(1)
        conveyor(signal, if (rise == null) 1 else 16, (axis.getDistance() * 5).roundToInt().coerceAtLeast(2),
            { a + axis * it }, { side }, rise ?: { 0f })
    }

    fun belt(tile: BeltCell, type: WorldBeltType, signal: Signal) {
        origin = scene.position(tile)
        val sides = WorldBeltEdge.entries.filter { type.connects(it.dx, it.dy) }.map { Offset(it.dx.toFloat(), it.dy.toFloat()) }
        val a = sides.first()
        val b = sides.last()
        if (type.straight) return straight(a * .5f, b * .5f, signal)
        val corner = (a + b) * .5f
        fun normal(t: Float) = -(b * cos(t * tau * .25f) + a * sin(t * tau * .25f))
        conveyor(signal, if (close) 16 else 8, 4, { corner + normal(it) * .5f }, ::normal)
    }

    private fun rotor(at: Offset, radius: Float, z: Float, phase: Float, tint: Color, blades: Int = 7) {
        disc(at, radius, z, z + .052f, graphite)
        arc(at, radius * .89f, z + .056f, 0f, tau, .025f, steel)
        val bladesTop = z + .094f
        for (i in 0 until blades) {
            val theta = phase + tau * i / blades
            val points = listOf(radial(theta, radius * .24f), radial(theta + .4f, radius * .83f),
                radial(theta + .4f + tau * .43f / blades, radius * .79f), radial(theta + tau * .55f / blades, radius * .23f))
            solid(points.map { it + at }, z + .056f, bladesTop, lerp(steel, tint, .36f), rim = detail)
        }
        disc(at, radius * .32f, z + .065f, bladesTop + .035f, ceramic, 12)
        disc(at, radius * .16f, bladesTop + .035f, bladesTop + .05f, tint, 10)
    }

    private fun smallDevice(device: BeltDevice, phase: Float) {
        val ports = device.sockets()
        fun normal(socket: BeltSocket) = socket.outward.point.turn(scene.camera.turns)
        val center = Offset.Zero
        if (device.kind == LogisticsBridgeModule.kind) {
            val horizontal = ports.first { it.outward.x != 0 }
            val vertical = ports.first { it.outward.y != 0 }
            val x = normal(horizontal)
            val y = normal(vertical)
            straight(y * -.5f, y * .5f, signals[vertical.port])
            for (dir in listOf(-1, 1)) {
                for (side in listOf(-1, 1)) {
                    val foot = x * (dir * .357f) + y * (side * .26f)
                    solid(plate(foot, .13f, .14f), 0f, .385f, steel)
                }
            }
            straight(x * -.5f, x * .5f, signals[horizontal.port]) {
                val t = (min(it, 1f - it) / .34f).coerceIn(0f, 1f)
                .51f * t * t * (3f - 2f * t)
            }
            return
        }
        val filter = device.kind == FilterModule.kind
        val valve = device.kind == OneWayValveModule.kind
        val body = if (filter) .30f else .34f
        val top = device.deck
        disc(center, body + .047f, .02f, .12f, graphite, 8)
        disc(center, body + .022f, .12f, .18f, steel, 8)
        for (socket in ports) {
            val n = normal(socket)
            straight(n * .5f, n * .18f, signals[socket.port])
        }
        disc(center, body, .14f, .33f, graphite)
        disc(center, body + .012f, .33f, .49f, ceramic, 12)
        disc(center, body, .49f, .56f, graphite, 12)
        arc(center, body - .018f, .565f, 0f, tau, .036f, steel)
        when {
            filter -> {
                val axis = normal(ports.first())
                val tangent = axis.turn(1)
                for (i in -2..2) {
                    val base = axis * (.082f * i)
                    val extent = tangent * if (abs(i) == 2) .12f else .175f
                    val height = .582f + (2 - abs(i)) * .035f
                    line(base - extent, base + extent, height, steel, .061f)
                    line(base - extent, base + extent, height + .021f, light, .024f)
                }
            }
            valve -> {
                val n = normal(ports.first { it.output })
                val side = n.turn(1) * .139f
                val centerLine = n * -.11f
                val gate = listOf(centerLine - side, n * .143f, centerLine + side)
                solid(gate, .561f, .71f, ceramic)
                line(centerLine - side, centerLine + side, .71f, p.accent, .04f)
                line(n * .17f - side, n * .17f + side, .69f, steel, .04f)
            }
            else -> {
                val signal = signals[ports.first().port]
                rotor(center, .244f, .561f, phase, p.color(signal), 6)
                arc(center, .25f, .684f, phase, tau * .24f, .025f, p.color(signal))
            }
        }
        solid(ring(center, body), .56f, top, glass, ring(center, body * .86f), transparent = true)
    }

    private fun control(device: BeltDevice, phase: Float) {
        val n = Offset(1f, 0f).turn(device.turns + scene.camera.turns)
        val tangent = n.turn(1)
        solid(plate(Offset.Zero, 2.89f, 2.89f, .33f), .02f, .14f, graphite)
        solid(plate(Offset.Zero, 2.83f, 2.83f, .31f), .14f, .19f, steel)
        solid(plate(Offset.Zero, 2.62f, 2.62f, .34f), .19f, .205f, p.board)
        val sockets = device.sockets()
        for (socket in sockets) {
            val dir = socket.outward.point.turn(scene.camera.turns)
            val tile = (socket.cell - device.center).point.turn(scene.camera.turns)
            val end = tile + dir * .5f
            val state = signals[socket.port]
            val elbow = tile - dir * .12f
            val mid = dir * .74f
            straight(end, end - dir * .31f, state)
            val paths = listOf(end - dir * .30f, elbow, mid, dir * .23f)
            pipe(paths, .31f, .128f, state)
        }
        for (sign in listOf(-1f, 1f)) {
            val at = n * (sign * .78f)
            val state = signals[sockets.first { (it.outward.point.turn(scene.camera.turns) - n * sign).getDistance() < .1f }.port]
            disc(at, .206f, .22f, .40f, graphite, 12)
            disc(at, .129f, .4f, .51f, p.color(state), 12)
            arc(at, .123f, .525f, 0f, tau, .028f, light)
        }
        disc(Offset.Zero, .535f, .19f, .43f, steel)
        disc(Offset.Zero, .48f, .43f, .47f, graphite)
        rotor(Offset.Zero, .41f, .475f, phase, p.accent, 8)
        disc(Offset.Zero, .135f, .58f, .71f, steel, 8)
        val axis = (n - tangent).unit() * .406f
        line(-axis, axis, .704f, graphite, .125f)
        line(-axis, axis, .76f, ceramic, .107f)
        for (i in 0..3) {
            val at = radial(tau * (i + .5f) / 4, 1.52f)
            disc(at, .088f, .21f, .295f, steel, 6)
            disc(at, .044f, .295f, .298f, graphite, 6)
        }
        solid(ring(Offset.Zero, .59f), .408f, device.deck, glass, ring(Offset.Zero, .505f), transparent = true)
    }

    private fun coreMachine(phase: Float, running: Boolean) {
        val hub = Offset.Zero
        val level = .33f
        solid(ring(hub, 3.48f, 8, tau / 16), .26f, level, steel)
        solid(ring(hub, 3.35f, 8, tau / 16), level, .39f, graphite)
        for (i in 0..7) {
            val a = tau * i / 8
            val axis = radial(a, 1f)
            val tangent = axis.turn(1)
            val at = axis * 2.57f
            val tint = if (running) p.accent else p.rim
            val copper = lerp(tint, steel, .5f)
            for (n in -2..2) {
                val start = at + axis * (n * .126f)
                val ring = listOf(start - tangent * .39f, start + axis * .09f - tangent * .39f,
                    start + axis * .09f + tangent * .39f, start + tangent * .39f)
                solid(ring, .391f, .68f, if (n == 0) tint else copper)
            }
            pipe(listOf(axis * 2.3f, axis * 1.53f), .55f, .13f, if (running) Signal.Flow else Signal.Idle)
            disc(radial(a + tau / 16, 2.92f), .132f, .42f, .49f, steel, 6)
        }
        disc(hub, 1.99f, .415f, .58f, steel)
        disc(hub, 1.87f, .581f, .65f, p.board)
        for (i in 0..31) {
            val a = tau * i / 32f
            line(radial(a, 1.68f), radial(a, 1.82f), .658f, if (i % 4 == 0) p.accent else p.rim, .052f)
        }
        rotor(hub, 1.55f, .66f, phase, p.accent, 12)
        for (n in 0..2) arc(hub, 1.61f, .87f, tau * n / 3 - phase * .5f, 1.65f, .073f, p.accent)
        disc(hub, .82f, .80f, 1.04f, graphite, 8)
        disc(hub, .73f, 1.04f, 1.10f, ceramic, 8)
        with(scene) { plane(1.11f) { moduleGlyph(null, this@PlannerModels.origin, cell * 1.04f, this@PlannerModels.p) } }
        solid(ring(hub, 2.03f), .61f, 1.27f, glass, ring(hub, 1.84f), true)
    }

    private fun processor(device: BeltDevice, phase: Float, spinning: Boolean) {
        val tint = if (spinning) p.accent else p.rim
        val h = Offset(0f, -.13f)
        fun chip(at: Offset, size: Float, level: Float) {
            val footprint = plate(at, size, size, size * .11f)
            solid(footprint, .278f, level, graphite)
            solid(plate(at, size * .88f, size * .88f), level, level + .033f, steel)
            solid(plate(at, size * .75f, size * .75f), level + .033f, level + .066f, p.board)
            for (turn in 0..3) for (i in -2..2) {
                val a = Offset(size * .48f, size * i * .14f).turn(turn)
                line(at + a, at + a + Offset(.113f, 0f).turn(turn), level - .04f, steel, .032f)
            }
        }
        when (device.kind?.id) {
            "logicCalculator" -> {
                chip(h + Offset(-.36f, -.09f), .89f, .46f)
                val chipTop = h + Offset(-.36f, -.09f)
                for (i in 0..2) for (j in 0..2) {
                    val tile = chipTop + Offset((i - 1) * .192f, (j - 1) * .192f)
                    val offset = if (spinning) (.5f + .5f * sin(phase * 2f + i + j * 3f)) else .15f
                    solid(plate(tile, .147f, .147f, .027f), .528f, .55f + offset * .095f,
                        lerp(steel, tint, offset))
                }
                rotor(h + Offset(.583f, -.03f), .347f, .367f, phase, tint, 8)
                for (n in 0..2) {
                    val bar = h + Offset(.583f, .45f + n * .085f)
                    line(bar - Offset(.28f, 0f), bar + Offset(.28f, 0f), .34f, steel, .054f)
                }
            }
            "scanner" -> {
                disc(h, .82f, .28f, .36f, graphite)
                for (i in 1..3) arc(h, .218f * i, .366f, 0f, tau, .016f, steel)
                disc(h, .144f, .364f, .55f, ceramic)
                for (i in 0..9) line(h, h + radial(phase - i * .046f, .75f), .576f, tint.copy(alpha = (10 - i) * .075f), .055f)
                line(h, h + radial(phase, .77f), .585f, tint, .049f)
                for (i in 0..2) disc(h + radial(i * 2.3f, .26f + i * .18f), .047f, .37f, .42f, tint, 8)
            }
            "logicGenerator", "capture" -> {
                solid(plate(h, 1.74f, 1.12f), .27f, .435f, steel)
                solid(plate(h, 1.61f, .99f), .435f, .48f, graphite)
                val trace = List(41) { i ->
                    val t = i / 40f
                    val wave = sin(t * tau * 2f - phase)
                    val amp = if (device.kind.id == "logicGenerator") wave.sign else wave * sin(t * tau * 3)
                    screen(h + Offset(1.42f * (t - .5f), amp * .293f), .482f)
                }
                luminous(trace, if (spinning) p.accent else light, .038f)
                for (i in 0..3) disc(h + Offset(-.6f + i * .4f, .725f), .086f, .27f, .423f, ceramic, 10)
            }
            "connection" -> {
                disc(h, .72f, .26f, .36f, graphite)
                solid(ring(h, .17f), .36f, .65f, steel, ring(h, .62f))
                arc(h, .58f, .67f, phase, tau * .86f, .06f, tint)
                disc(h, .088f, .625f, .80f, ceramic, 12)
                for (i in 0..2) line(h, h + radial(tau * i / 3f, .55f), .683f, graphite, .044f)
            }
            else -> {
                chip(h, 1.07f, .51f)
                for (i in 0..3) arc(h, .781f, .47f, i * tau / 4 + phase, 1.19f, .046f, tint)
                with(scene) { plane(.59f) { moduleGlyph(device.kind, this@PlannerModels.origin + h * cell, .74f * cell, this@PlannerModels.p) } }
            }
        }
    }

    fun module(device: BeltDevice, status: ModuleStatus?, name: String?, hints: Boolean) {
        origin = scene.position(device.center)
        val sockets = device.sockets()
        val running = when {
            device.isCore || device.singleCell || device.kind == ControlValveModule.kind -> sockets.any { signals[it.port] == Signal.Supplied }
            else -> status == ModuleStatus.WORKING
        }
        val phase = if (running) angle + device.id % 7 * .23f else 0f
        val rect = scene.bounds(device)
        val w = rect.width / u
        val h = rect.height / u
        val base = if (device.singleCell) ring(Offset.Zero, .444f, 12) else plate(Offset.Zero, w - .08f, h - .08f, .235f)
        val shadow = contour(base.map { screen(it, 0f) + Offset(.04f, .14f) * u })
        drawPath(shadow, shade, alpha = .20f)
        drawPath(shadow, shade, alpha = .068f, style = Stroke(thick(.13f)))
        if (device.singleCell) return smallDevice(device, phase)
        if (device.kind == ControlValveModule.kind) return control(device, phase)
        val hub = Offset.Zero
        solid(base, 0f, .132f, graphite)
        solid(plate(hub, w - .14f, h - .14f, .24f), .132f, .2f, steel)
        solid(plate(hub, w - .205f, h - .205f, .29f), .2f, .26f, ceramic)
        solid(plate(hub, w - .5f, h - .5f, .28f), .26f, .278f, lerp(p.board, p.accent, .12f))
        for (i in 0..3) {
            val axis = Offset(1f, 0f).turn(i)
            val across = axis.turn(1)
            val ext = if (i % 2 == 0) w else h
            val d = if (i % 2 == 0) h else w
            val foot = axis * (ext / 2 - .305f) + across * (d / 2 - .305f)
            disc(foot, .096f, .255f, .39f, steel, 6)
            disc(foot, .042f, .39f, .405f, graphite, 6)
            if (detail) for (j in -3..3) {
                val start = axis * (ext * .5f - .45f) + across * (.18f * j)
                val end = start - axis * .275f
                line(start, end, .281f, p.rim, .015f)
                line(end, end + across * .14f - axis * .16f, .281f, p.rim, .015f)
                drawCircle(steel, thick(.023f), screen(start, .28f))
            }
        }
        for (socket in sockets) {
            val dir = socket.outward.point.turn(scene.camera.turns)
            val start = (socket.cell - device.center).point.turn(scene.camera.turns) + dir * .5f
            val state = signals[socket.port]
            val length = if (device.isCore) .95f else .55f
            straight(start, start - dir * length, state)
            val jack = start - dir * .21f
            disc(jack, .146f, .28f, .412f, graphite, 8)
            disc(jack, .10f, .412f, .453f, p.color(state), 12)
            if (socket.label != null && (device.isCore || detail || hints)) {
                label(socket.label, screen(start - dir * .422f, .53f), u * .48f, min(u * .2f, 14.dp.toPx()), p.ink, measurer)
            }
        }
        if (device.isCore) coreMachine(phase, running) else processor(device, phase, running)
        if (!device.isCore) {
            for (i in 0..2) {
                val start = Offset(-.42f + .42f * i, .94f)
                line(start, start + Offset(.26f, 0f), .30f, steel, .07f)
            }
        }
        if (name != null && (detail || device.isCore)) {
            val size = if (device.isCore) .43f else .239f
            val at = screen(Offset(0f, h * .5f - if (device.isCore) 1.45f else .403f), .50f)
            val width = minOf(w - .72f, size * name.length + .42f) * u
            val font = min(size * u, 20.dp.toPx())
            val box = Rect(at - Offset(width * .5f, font * .775f), Size(width, font * 1.55f))
            drawRoundRect(p.paper, box.topLeft, box.size, androidx.compose.ui.geometry.CornerRadius(font * .39f), alpha = .93f)
            label(name, at, width - .06f * u, font, p.ink, measurer)
        }
    }
}
