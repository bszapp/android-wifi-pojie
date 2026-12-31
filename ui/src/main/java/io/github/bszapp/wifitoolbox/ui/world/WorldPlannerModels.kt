package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathOperation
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
    private val light = if (dark) lerp(p.paper, p.ink, .39f) else p.paper
    private val shade = if (dark) p.board else lerp(p.paper, p.ink, .58f)
    private val steel = lerp(p.paper, p.ink, if (dark) .205f else .16f)
    private val graphite = lerp(p.paper, p.ink, if (dark) .085f else .425f)
    private val ceramic = lerp(p.paper, p.accent, .054f)
    private val inkEdge = lerp(p.rim, p.muted, .25f)
    private val glass = lerp(p.paper, p.accent, .38f)
    private val segments = if (close) 40 else if (detail) 24 else 14
    private var origin = Offset.Zero
    private val depth = PlannerDepth(drawContext.canvas)
    private fun vertex(a: Offset, z: Float) = scene.surface(origin + a * u, z)
    private fun screen(a: Offset, z: Float) = scene.vertex(origin + a * u, z)
    private fun thick(value: Float) = max(.75f, u * value)
    private fun line(a: Offset, b: Offset, z: Float, color: Color, width: Float) {
        stroke(vertex(a, z), vertex(b, z), color, width)
    }
    private fun stroke(a: PlannerVertex, b: PlannerVertex, color: Color, width: Float) {
        depth.paint(listOf(a, b), padding = thick(width) * .5f) {
            drawLine(color, a.at, b.at, thick(width), StrokeCap.Round)
        }
    }
    private fun panel(points: List<PlannerVertex>, color: Color, seam: Float = 0f) {
        depth.paint(points, opaque = true) {
            val shape = contour(points.map { it.at })
            drawPath(shape, color)
            if (seam > 0f) drawPath(shape, color, style = Stroke(seam))
        }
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
        val limit = depth.count
        val low = base.map { vertex(it, bottom) }
        val high = upper.map { vertex(it, top) }
        for (i in base.indices) {
            val j = (i + 1) % base.size
            val d = low[j].at - low[i].at
            val height = high[i].at - low[i].at
            if ((d cross height) <= 0f) continue
            val normal = (base[j] - base[i]).unit().turn(3)
            val luminosity = (.44f - normal.x * .38f - normal.y * .26f).coerceIn(0f, 1f)
            val tint = if (transparent) lerp(glass, light, luminosity).copy(alpha = .20f)
                else lerp(lerp(color, shade, .33f), lerp(color, light, .24f), luminosity)
            val wall = listOf(low[i], low[j], high[j], high[i])
            depth.paint(wall, opaque = !transparent, limit = limit) {
                val path = contour(wall.map { it.at })
                drawPath(path, tint)
                if (!transparent && rim && base.size <= 12 && height.getDistance() > thick(.08f)) {
                    drawLine(inkEdge, low[i].at, high[i].at, thick(.011f))
                    drawLine(inkEdge, low[i].at, low[j].at, thick(.014f))
                }
                if (transparent && i % max(1, base.size / 7) == 0) {
                    drawLine(light, low[i].at, high[i].at, thick(.012f), alpha = .56f)
                }
            }
        }
        depth.paint(high, opaque = !transparent, limit = limit) {
            val lid = contour(high.map { it.at })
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
        val points = List(n + 1) { vertex(at + radial(start + angle * it / n, radius), z) }
        depth.paint(points, padding = thick(width) * .5f) {
            drawPath(contour(points.map { it.at }, false), color, style = Stroke(thick(width), cap = StrokeCap.Round))
        }
    }

    /** 机内管线的背壁遮住更远的零件，流芯保留状态色，前壁只叠加朝向相机的高光。 */
    private fun pipe(points: List<Offset>, height: Float, r: Float, state: Signal, rise: Float = 0f, tint: Color? = null) {
        fun z(i: Int) = if (rise == 0f) height else height + rise * sin(tau * .5f * i / points.lastIndex)
        val last = points.lastIndex
        val n = if (close) 16 else if (detail) 12 else 8
        val sections = points.indices.map { i ->
            val tangent = points[min(i + 1, last)] - points[max(i - 1, 0)]
            val normal = tangent.unit().turn(1)
            List(n) { side ->
                val theta = tau * side / n
                vertex(points[i] + normal * (cos(theta) * r), z(i) + sin(theta) * r)
            }
        }
        val limit = depth.count
        fun skin(front: Boolean) {
            for (i in 0 until last) {
                val a = sections[i]
                val b = sections[i+1]
                for (j in 0 until n) {
                    val k = (j+1) % n
                    val along = b[j].at - a[j].at
                    val across = a[k].at - a[j].at
                    if (((along cross across) < 0f) != front) continue
                    val phase = (j + .5f) * tau / n
                    val lit = (.45f + .42f * sin(phase) - .24f * cos(phase)).coerceIn(.02f, .98f)
                    val surface = if (front) {
                        lerp(glass, light, lit).copy(alpha = .08f + .12f * lit + if (lit > .9f) .24f else 0f)
                    } else if (tint != null) lerp(tint, p.paper, .14f + .3f * lit)
                    else lerp(graphite, steel, .18f + .68f * lit)
                    val wall = listOf(a[j],b[j],b[k],a[k])
                    depth.paint(wall, opaque = !front, limit = limit) {
                        val path = contour(wall.map { it.at })
                        drawPath(path, surface)
                        if (!front) drawPath(path, surface, style = Stroke(.58f))
                    }
                }
            }
        }
        skin(false)
        val core = points.mapIndexed { i, point -> vertex(point,z(i)) }
        depth.paint(core, padding = thick(r), limit = limit) {
            val path = core.map { it.at }
            drawPath(contour(path,false), if (tint == null) p.paper else lerp(p.paper, tint, .32f), alpha = .84f, style = Stroke(thick(r * 1.27f), join = StrokeJoin.Round))
            luminous(path,p.color(state),r * when (state) {
                Signal.Idle -> .30f
                Signal.Flow -> .66f
                Signal.Supplied -> .93f
            }, state == Signal.Idle)
        }
        skin(true)
    }

    // 与俯视轨道同宽。每个截面独立确定法线，弯道两端与相邻直带严格相切。
    private fun conveyor(
        state: Signal, divisions: Int, slats: Int,
        center: (Float) -> Offset, normal: (Float) -> Offset,
    ) {
        val n = divisions
        val path = List(n + 1) { center(it.toFloat() / n) }
        val sides = List(n + 1) { normal(it.toFloat() / n) }
        fun edge(side: Float, height: Float) = List(n + 1) { i -> screen(path[i] + sides[i] * side, railHeight + height) }
        fun strip(a: List<Offset>, b: List<Offset>, tint: Color) {
            val shape = contour(a + b.asReversed())
            drawPath(shape, tint)
            // 相邻带格共边，覆盖抗锯齿留下的半像素缝隙。
            drawLine(tint,a.first(),b.first(),.86f)
            drawLine(tint,a.last(),b.last(),.86f)
        }
        fun outline(a: List<Offset>, tint: Color, width: Float) {
            drawPath(contour(a, false), tint, style = Stroke(thick(width), join = StrokeJoin.Round))
        }
        val bottom = edge(-.33f, -.15f)
        val front = edge(.33f, -.15f)
        // 弯道内外侧的法线随弧长改变，逐段挑出朝向相机的壁面。
        fun wall(a: List<Offset>, b: List<Offset>, width: Float, sign: Float, tint: Color) {
            for (i in 0 until n) {
                val norm = (sides[i] + sides[i+1]).unit()
                val mid = (path[i] + path[i+1]) * .5f + norm * width
                if (scene.facing(origin + mid * u, norm * sign) <= 0f) continue
                val shape = contour(listOf(a[i], a[i+1], b[i+1], b[i]))
                drawPath(shape, tint)
                drawPath(shape, tint, style = Stroke(.55f))
            }
        }
        val surfaceA = edge(-.33f, 0f)
        val surfaceB = edge(.33f, 0f)
        wall(bottom, surfaceA, -.33f, -1f, graphite)
        wall(front, surfaceB, .33f, 1f, graphite)
        for (i in listOf(0,n)) {
            val direction = (path[i] - path[if (i == 0) 1 else n-1]).unit()
            if (scene.facing(origin + path[i] * u, direction) > 0f) {
                drawPath(contour(listOf(bottom[i],front[i],surfaceB[i],surfaceA[i])), steel)
            }
        }
        strip(surfaceA, surfaceB, lerp(p.paper, p.ink, .175f))
        for (i in 0 until slats) {
            val t = (i + .5f) / slats
            val a = center(t)
            val side = normal(t) * .263f
            val h = railHeight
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
                drawLine(p.rim, screen(center(a), railHeight + .018f),
                    screen(center(b), railHeight + .018f), thick(size * 2))
            }
        } else strip(edge(-size, .018f), edge(size, .018f), p.color(state))
        for (sign in listOf(-1f, 1f)) {
            val outer = edge(.33f * sign, .048f)
            val inner = edge(.263f * sign, .048f)
            wall(edge(.263f * sign, 0f), inner, .263f * sign, -sign, graphite)
            wall(edge(.33f * sign, 0f), outer, .33f * sign, sign, steel)
            strip(inner, outer, ceramic)
            outline(outer, inkEdge, .018f)
            outline(inner, p.muted, .012f)
        }
    }

    // 桥坡在投影中可能折返，桥面、桥底和两侧护轨分别参与深度裁剪。
    private fun overpass(axis: Offset, state: Signal) {
        val side = axis.turn(1)
        val sections = 18
        fun point(i: Int, width: Float, height: Float): PlannerVertex {
            val t = i.toFloat() / sections
            val f = (min(t, 1f-t) / .355f).coerceIn(0f,1f)
            val h = .51f * f*f*(3f-2f*f)
            return vertex(axis * (t - .5f) + side * width, railHeight + h + height)
        }
        for (i in 0 until sections) {
            fun board(left: Float, right: Float, a: Float, b: Float, tint: Color) {
                panel(listOf(point(i,left,a), point(i+1,left,a), point(i+1,right,b), point(i,right,b)),tint,.68f)
            }
            val x = point(i+1,0f,0f).at - point(i,0f,0f).at
            val y = point(i,.33f,0f).at - point(i,-.33f,0f).at
            if ((x cross y) <= 0f) {
                board(-.33f,.33f,-.145f,-.145f,graphite)
            } else {
                board(-.33f,.33f,0f,0f,steel)
                if (i%3 == 1) stroke(point(i,-.28f,.008f),point(i,.28f,.008f),inkEdge,.027f)
                board(-.118f,.118f,.016f,.016f,p.paper)
                val width = when(state) { Signal.Idle -> .039f; Signal.Flow -> .061f; Signal.Supplied -> .091f }
                if (state != Signal.Idle || i%4 < 2) board(-width,width,.018f,.018f,p.color(state))
                for (sign in listOf(-1f,1f)) board(.263f*sign,.33f*sign,.044f,.044f,ceramic)
            }
            for (sign in listOf(-1f,1f)) {
                val normal = side * sign
                if (scene.facing(origin + normal * (.33f * u), normal) > 0f) {
                    board(.33f*sign,.33f*sign,-.145f,.044f,steel)
                } else {
                    board(.263f*sign,.263f*sign,0f,.044f,graphite)
                }
                stroke(point(i,.33f*sign,.044f),point(i+1,.33f*sign,.044f),inkEdge,.018f)
            }
        }
        for (i in listOf(0, sections)) {
            val normal = if (i == 0) -axis else axis
            if (scene.facing(origin + normal * (.5f*u), normal) > 0f) {
                panel(listOf(point(i,-.33f,-.145f),point(i,.33f,-.145f),point(i,.33f,0f),point(i,-.33f,0f)),steel)
            }
        }
    }

    private fun straight(a: Offset, b: Offset, signal: Signal) {
        val axis = b - a
        val side = axis.unit().turn(1)
        conveyor(signal, 1, (axis.getDistance() * 5).roundToInt().coerceAtLeast(2),
            { a + axis * it }, { side })
    }

    fun networkPipe(tile: BeltCell, end: BeltCell, type: WorldBeltType, signal: Signal,
        tint: Color?, focus: BeltCell?) {
        depth.clear()
        origin = scene.position(tile)
        val ends = WorldBeltEdge.entries.filter { type.connects(it.dx, it.dy) }
            .map { Offset(it.dx.toFloat(), it.dy.toFloat()) * .5f }
        val a = if (type.straight) ends.first { it.x + it.y < 0f } else ends.first()
        val b = if (type.straight) -a else ends.last()
        val points = if (type.straight) listOf(a, (end - tile).point + b) else List(13) { i ->
            val t = i / 12f
            a * ((1f-t)*(1f-t)) + b * (t*t)
        }
        pipe(points, pipeHeight, .16f, signal, tint = tint)
        if (focus == null) return
        // 用当前一格的投影截面计算轮廓，斜视时端面为椭圆，弯头随中心线转弯。
        val local = (focus - tile).point
        val path = if (type.straight) listOf(local + a, local + b) else points
        var outline = Path()
        var last: List<Offset>? = null
        for (i in path.indices) {
            val direction = when (i) {
                0 -> -a
                path.lastIndex -> b
                else -> path[i+1] - path[i-1]
            }
            val normal = direction.unit().turn(1)
            val ring = List(20) { k ->
                val theta = k * tau / 20
                screen(path[i] + normal * (.181f * cos(theta)), pipeHeight + .181f * sin(theta))
            }
            val previous = last
            if (previous != null) {
                val hull = (previous + ring).sortedWith(compareBy({ it.x }, { it.y }))
                fun half(points: List<Offset>): List<Offset> {
                    val result = mutableListOf<Offset>()
                    for (point in points) {
                        while (result.size > 1 && ((result.last() - result[result.lastIndex-1]) cross
                                (point - result.last())) <= 0f) result.removeAt(result.lastIndex)
                        result.add(point)
                    }
                    return result.dropLast(1)
                }
                val part = contour(half(hull) + half(hull.asReversed()))
                outline = Path.combine(PathOperation.Union, outline, part)
            }
            last = ring
        }
        drawPath(outline, p.paper, style = Stroke(thick(.078f)))
        drawPath(outline, p.accent, style = Stroke(thick(.048f)))
    }

    fun belt(tile: BeltCell, type: WorldBeltType, signal: Signal) {
        depth.clear()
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
        fun normal(socket: BeltSocket) = socket.outward.point.turn(scene.basisTurns)
        val center = Offset.Zero
        if (device.kind == LogisticsBridgeModule.kind) {
            val horizontal = ports.first { it.outward.x != 0 }
            val vertical = ports.first { it.outward.y != 0 }
            val x = normal(horizontal)
            val y = normal(vertical)
            fun supports(near: Boolean) {
                for (dir in listOf(-1, 1)) {
                    val normal = x * dir.toFloat()
                    if ((scene.facing(origin + normal * (.33f * u), normal) > 0f) != near) continue
                    for (side in listOf(-1, 1)) {
                        val foot = normal * .39f + y * (side * .26f)
                        solid(plate(foot, .094f, .094f, .014f), 0f, .24f, steel)
                    }
                }
            }
            supports(false)
            straight(y * -.5f, y * .5f, signals[vertical.port])
            supports(true)
            overpass(x, signals[horizontal.port])
            return
        }
        val filter = device.kind == FilterModule.kind
        val valve = device.kind == OneWayValveModule.kind
        val body = if (filter) .30f else .34f
        disc(center, body + .047f, .02f, .12f, graphite, 8)
        disc(center, body + .022f, .12f, .18f, steel, 8)
        for (socket in ports) {
            val n = normal(socket)
            val side = n.turn(1) * .077f
            val inner = n * .26f
            val outer = n * .5f
            panel(listOf(inner - side,outer - side,outer + side,inner + side).map { vertex(it,railHeight) },
                p.color(signals[socket.port]))
        }
        disc(center, body, .14f, .33f, graphite)
        disc(center, body + .012f, .33f, .49f, ceramic, 12)
        disc(center, body, .49f, .56f, graphite, 12)
        for (socket in ports) {
            val axis = normal(socket)
            line(axis * .215f, axis * body, .57f, p.color(signals[socket.port]), .075f)
        }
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
                val signal = ports.maxOf { signals[it.port] }
                rotor(center, .244f, .561f, phase, p.color(signal), 6)
                arc(center, .25f, .684f, phase, tau * .24f, .025f, p.color(signal))
            }
        }
    }

    private fun control(device: BeltDevice, phase: Float) {
        val n = Offset(1f, 0f).turn(device.turns + scene.basisTurns)
        val tangent = n.turn(1)
        solid(plate(Offset.Zero, 2.89f, 2.89f, .33f), .02f, .14f, graphite)
        solid(plate(Offset.Zero, 2.83f, 2.83f, .31f), .14f, .19f, steel)
        solid(plate(Offset.Zero, 2.62f, 2.62f, .34f), .19f, .205f, p.board)
        val sockets = device.sockets()
        for (socket in sockets) {
            val dir = socket.outward.point.turn(scene.basisTurns)
            val tile = (socket.cell - device.center).point.turn(scene.basisTurns)
            val end = tile + dir * .5f
            val state = signals[socket.port]
            val elbow = tile - dir * .12f
            val mid = dir * .74f
            val paths = listOf(end - dir * .075f, elbow, mid, dir * .496f)
            pipe(paths, .326f, .115f, state)
        }
        for (sign in listOf(-1f, 1f)) {
            val at = n * (sign * .78f)
            val state = sockets.filter { (it.outward.point.turn(scene.basisTurns) - n * sign).getDistance() < .1f }
                .maxOf { signals[it.port] }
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
            val at = n * (if (i < 2) .53f else -.53f) + tangent * (if (i % 2 == 0) 1.09f else -1.09f)
            disc(at, .088f, .21f, .295f, steel, 6)
            disc(at, .044f, .295f, .298f, graphite, 6)
        }
    }

    private fun coreBoard(running: Boolean) {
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
            pipe(listOf(axis * 2.318f, axis * 1.935f), .55f, .13f, if (running) Signal.Flow else Signal.Idle)
            disc(radial(a + tau / 16, 2.92f), .132f, .42f, .49f, steel, 6)
        }
        disc(hub, 1.99f, .39f, .74f, steel, 16)
    }

    // 盖板以上是开放式转台，四根倾斜支柱托住塔冠，中心线圈在支柱之间可见。
    private fun coreTower(phase: Float, running: Boolean, deck: Float) {
        val hub = Offset.Zero
        val signal = if (running) p.accent else lerp(steel, p.accent, .42f)
        contact(ring(hub, 2.01f, 16), deck)
        disc(hub, 2.01f, deck, .84f, graphite, 16)
        disc(hub, 1.91f, .84f, .96f, ceramic, 16)
        disc(hub, 1.31f, .96f, 1f, steel)
        rotor(hub, 1.28f, 1f, phase, signal, 16)
        for (i in 0..3) {
            val a = tau * i / 4
            arc(hub, 1.84f, .97f, a - phase * .5f, 1.14f, .064f, signal)
        }
        solid(ring(hub, .72f, 12), 1.144f, 1.37f, steel, ring(hub, .96f, 12))
        disc(hub, .92f, 1.37f, 1.54f, graphite, 12)
        disc(hub, .65f, 1.54f, 3.32f, graphite, 12)
        for (i in 0..4) {
            val z = 1.57f + .335f * i
            val pulse = if (running) .5f + .5f * cos(phase * 3f - i * 1.18f) else .15f
            disc(hub, .71f, z, z + .19f, lerp(signal, light, .52f * pulse), 12)
            disc(hub, .79f, z + .19f, z + .267f, steel, 12)
        }
        for (i in 0..3) {
            val n = radial(tau * (i + .5f) / 4, 1f)
            val t = n.turn(1)
            fun section(r: Float, d: Float, w: Float) = plate(Offset(r, 0f), d, w, .065f)
                .map { n * it.x + t * it.y }
            solid(section(1.58f, .58f, .62f), .96f, 1.37f, graphite, section(1.52f, .52f, .55f))
            solid(section(1.52f, .52f, .55f), 1.37f, 1.55f, signal)
            solid(section(1.52f, .52f, .55f), 1.55f, 2.9f, ceramic, section(1.02f, .33f, .37f))
            solid(section(1.02f, .33f, .37f), 2.9f, 3.33f, steel, section(1.1f, .36f, .46f))
            if (detail) {
                stroke(vertex(n * 1.73f, 1.68f), vertex(n * 1.25f, 2.76f), inkEdge, .082f)
                stroke(vertex(n * 1.735f, 1.68f), vertex(n * 1.255f, 2.76f), signal, .044f)
            }
        }
        disc(hub, 1.31f, 3.32f, 3.46f, graphite, 12)
        disc(hub, 1.26f, 3.46f, 3.59f, signal, 12)
        solid(ring(hub, 1.31f, 12), 3.59f, 3.86f, ceramic, ring(hub, 1.17f, 12))
        disc(hub, 1.04f, 3.86f, 3.92f, graphite, 8)
        disc(hub, .96f, 3.92f, coreTowerHeight, ceramic, 8)
        for (i in 0..3) arc(hub, 1.09f, 3.87f, tau * i / 4 + phase, 1.02f, .047f, signal)
        with(scene) { plane(coreTowerHeight) { moduleGlyph(null, this@PlannerModels.origin, cell * 1.17f, this@PlannerModels.p) } }
    }

    private fun contact(footprint: List<Offset>, deck: Float) {
        val shape = contour(footprint.map { screen(it + Offset(.042f, .071f), deck) })
        drawPath(shape, shade, alpha = .16f)
        drawPath(shape, shade, alpha = .085f, style = Stroke(thick(.084f), join = StrokeJoin.Round))
    }

    private fun functionBoard(running: Boolean) {
        val tint = if (running) lerp(p.accent, steel, .25f) else steel
        for (i in 0..3) {
            val n = Offset(1f, 0f).turn(i)
            val t = n.turn(1)
            val chip = n * .95f + t * .72f
            solid(plate(chip, .34f, .34f), .28f, .355f, graphite)
            solid(plate(chip, .246f, .246f), .355f, .38f, steel)
            for (j in -1..1) {
                val lead = n * (.15f + .082f * j)
                val a = n * .69f + t * (.72f + j * .088f)
                line(chip - n * .17f + t * (j * .088f), a, .31f, tint, .028f)
                line(a, a - lead - t * (.15f + .082f * j), .31f, tint, .028f)
            }
            if (detail) for (j in 0..2) {
                val point = n * 1.04f - t * (.24f + j * .15f)
                line(point, point - n * .18f, .312f, if (j == 0) tint else steel, .063f)
            }
        }
    }

    private fun plug(phase: Float, active: Boolean) {
        val travel = if (active) .5f - .5f * cos(phase) else .12f
        val x = -.71f + .59f * travel
        val y = -.08f
        val socket = Offset(.72f, y)
        contact(plate(socket, .71f, 1.19f, .12f), .45f)
        contact(plate(Offset(-.36f, y), 1.41f, .9f, .1f), .45f)
        for (side in listOf(-1f,1f)) {
            val at = Offset(-.16f, y + side * .38f)
            solid(plate(at, 1.77f, .108f), .45f, .68f, steel)
            line(at - Offset(.77f,0f), at + Offset(.77f,0f), .69f, inkEdge, .026f)
        }
        fun receptacle() {
            solid(plate(socket, .71f, 1.19f, .12f), .45f, 1.11f, graphite)
            solid(plate(socket, .78f, 1.22f, .12f), 1.11f, 1.47f, ceramic)
            solid(plate(socket, .60f, .95f), 1.47f, 1.54f, steel)
            for (i in -1..1) line(socket + Offset(-.16f, i * .18f), socket + Offset(.16f,i * .18f),1.55f, graphite,.073f)
            disc(socket + Offset(0f,.38f), .05f,1.54f,1.58f, if (travel > .8f) p.live else p.accent, 10)
        }
        val gland = Offset(-1.02f, y + .91f)
        disc(gland, .146f, .45f, .525f, graphite, 10)
        disc(gland, .106f, .525f, .576f, steel, 10)
        val grip = Offset(x, y)
        val wire = List(16) { i ->
            val t = i / 15f
            vertex(Offset(x - .28f - (x + .74f) * t - .31f * sin(t * PI.toFloat()), y + .91f * t * t),
                1.03f - .49f * t * t)
        }
        for ((tint,width) in listOf(inkEdge to .17f, steel to .105f)) {
            for (i in 1..wire.lastIndex) stroke(wire[i-1],wire[i],tint,width)
        }
        for (sign in listOf(-1f, 1f)) {
            val left = grip.x + .30f
            val right = min(socket.x - .355f, left + .345f)
            val pin = Offset((left + right) * .5f, grip.y + sign * .193f)
            solid(plate(pin, right - left, .107f, .022f), .97f, 1.113f, steel)
        }
        solid(plate(grip,.67f,.86f,.116f), .68f, .84f, graphite)
        solid(plate(grip,.64f,.79f,.10f), .84f,1.30f,lerp(ceramic,p.accent,.43f))
        solid(plate(grip + Offset(.25f,0f),.12f,.87f),.8f,1.33f,ceramic)
        for (i in -1..1) line(grip + Offset(.11f*i-.06f,-.216f), grip + Offset(.11f*i-.06f,.216f),1.31f,graphite,.048f)
        receptacle()
    }

    // 抛物面绕支架转动。每个环的高度由半径平方决定，馈源与锅面共用倾斜轴。
    private fun dish(phase: Float) {
        val foot = Offset(0f,-.04f)
        contact(ring(foot, .69f, 12), .45f)
        disc(foot,.69f,.45f,.63f,graphite,12)
        disc(foot,.59f,.63f,.79f,ceramic,12)
        for (i in 0..2) arc(foot, .63f, .64f, phase + i * tau / 3f, 1.22f, .041f, p.accent)
        val axis = radial(.38f + .71f * sin(phase),1f)
        val joint = foot - axis * .184f
        solid(ring(foot,.285f,8),.79f,1.05f,steel,ring(joint,.16f,8))
        disc(joint,.129f,1.05f,1.275f,graphite,8)
        val side = axis.turn(1)
        val tilt = .84f
        fun point(angle: Float, r: Float, h: Float): PlannerVertex {
            val x = cos(angle) * r
            val y = sin(angle) * r
            return vertex(foot + axis * (x * cos(tilt) + h * sin(tilt)) + side * y,
                1.335f - x * sin(tilt) + h * cos(tilt))
        }
        val count = if (close) 32 else if (detail) 24 else 12
        val bands = if (detail) 5 else 3
        fun bowl(i: Int, k: Int, back: Boolean): PlannerVertex {
            val r = .966f * k / bands
            return point(tau * i / count, r, .49f * r * r - if (back) .075f else 0f)
        }
        val inside = List(bands + 1) { k -> List(count) { bowl(it,k,false) } }
        val outside = List(bands + 1) { k -> List(count) { bowl(it,k,true) } }
        // 每圈截锥独立判面。掠射角下，近端锅背与远端内壁可以同时可见。
        for (i in 0 until count) {
            val j = (i + 1) % count
            fun facet(a: PlannerVertex, b: PlannerVertex, c: PlannerVertex, d: PlannerVertex, tint: Color) {
                if (((b.at - a.at) cross (c.at - a.at)) > 0f) panel(listOf(a,b,c,d), tint, .72f)
            }
            val tone = .1f + .064f * sin(tau * (i + .5f) / count)
            for (k in 1..bands) {
                val inner = inside[k-1]
                val outer = inside[k]
                facet(inner[i],outer[i],outer[j],inner[j],lerp(ceramic, p.accent, tone + k * .014f))
                val low = outside[k-1]
                val high = outside[k]
                facet(low[j],high[j],high[i],low[i],lerp(steel, graphite, tone + k * .037f))
            }
            facet(inside.last()[i],outside.last()[i],outside.last()[j],inside.last()[j],graphite)
        }
        for (i in 0 until count) {
            val a = inside.last()[i]
            val b = inside.last()[(i+1) % count]
            stroke(a,b,inkEdge,.047f)
            stroke(a,b,light,.019f)
            if (i % 4 == 0 && detail) for (k in 1..bands) {
                stroke(inside[k-1][i],inside[k][i],p.muted,.012f)
                stroke(outside[k-1][i],outside[k][i],graphite,.018f)
            }
        }
        val mast = point(0f,0f,1.04f)
        for (i in 0..2) {
            val end = point(tau*i/3f,.84f,.49f*.84f*.84f)
            stroke(end,mast,inkEdge,.041f)
            stroke(end,mast,steel,.016f)
        }
        depth.paint(listOf(mast), padding = thick(.139f)) {
            drawCircle(inkEdge,thick(.139f),mast.at)
            drawCircle(p.accent,thick(.11f),mast.at)
            drawCircle(light,thick(.033f),mast.at - Offset(.03f,.03f)*u)
        }
    }

    private fun archery(phase: Float, active: Boolean) {
        val cycle = if (active) (phase % tau) / tau else .36f
        val tension = when {
            cycle < .42f -> cycle / .42f
            else -> (1f - (cycle-.42f)/.09f).coerceAtLeast(0f)
        }
        val flight = ((cycle-.42f)/.29f).coerceIn(0f,1f)
        val z = 1.29f
        val target = Offset(.72f,0f)
        val normal = Offset(.77f,-.64f).unit()
        val front = scene.facing(origin + (target - normal * .09f) * u, -normal) > 0f
        val side = normal.turn(1)
        val body = Offset(-.68f,0f)
        contact(ring(body, .224f, 10), .45f)
        contact(ring(target + normal * .207f, .246f, 10), .45f)
        fun targetStand() {
            val pillar = target + normal * .207f
            disc(pillar,.246f,.45f,.54f,steel,10)
            disc(pillar,.081f,.54f,z,graphite,8)
            disc(target + normal * .179f,.093f,z - .14f,z + .036f,steel,8)
            fun shield(scale: Float, delta: Float) = listOf(-.64f to .55f, 0f to .715f, .64f to .55f, .57f to -.16f,
                .38f to -.48f, 0f to -.69f, -.38f to -.48f, -.57f to -.16f).map { (x,h) ->
                vertex(target + side * (x * scale) + normal * delta,z + h * scale)
            }
            val back = shield(1f,.09f)
            val face = shield(1f,-.09f)
            for (i in face.indices) {
                val j = (i+1) % face.size
                val a = face[j].at - face[i].at
                val b = back[i].at - face[i].at
                if ((a cross b) < 0f) panel(listOf(face[i],face[j],back[j],back[i]),steel,.6f)
            }
            if (front) {
                panel(face,ceramic)
                panel(shield(.82f,-.095f),lerp(p.accent,ceramic,.18f))
                panel(shield(.55f,-.10f),ceramic)
            } else if (scene.facing(origin + (target + normal * .09f) * u, normal) > 0f) {
                panel(back,graphite)
                panel(shield(.87f,.094f),steel)
                for (d in listOf(-1f, 1f)) {
                    val attachment = target + normal * .105f + side * (.33f * d)
                    stroke(vertex(attachment, z + .29f), vertex(pillar, z - .1f), graphite, .094f)
                    stroke(vertex(attachment, z + .29f), vertex(pillar, z - .1f), ceramic, .045f)
                }
            }
        }
        targetStand()
        disc(body,.224f,.45f,.596f,steel,10)
        disc(body,.072f,.596f,z,graphite,8)
        val rest = body + Offset(.38f, 0f)
        stroke(vertex(body, z - .34f), vertex(rest, z - .06f), graphite, .083f)
        stroke(vertex(body, z - .34f), vertex(rest, z - .06f), steel, .041f)
        val bow = List(19) { i ->
            val t = i / 9f - 1f
            vertex(body + Offset(.38f*(1f-t*t),t*.87f),z + t*.33f)
        }
        val tail = body - Offset(.39f*tension,0f)
        stroke(bow.first(),vertex(tail,z),inkEdge,.022f)
        stroke(vertex(tail,z),bow.last(),inkEdge,.022f)
        for ((tint,width) in listOf(graphite to .126f, lerp(steel,p.accent,.66f) to .075f)) {
            for (i in 1..bow.lastIndex) stroke(bow[i-1],bow[i],tint,width)
        }
        val tip = Offset((tail.x+.945f)*(1f-flight) + .60f*flight,0f)
        val shaft = tip-Offset(.945f,0f)
        val level = z + .09f*sin(flight*PI.toFloat())
        line(shaft,tip,level,inkEdge,.066f)
        line(shaft,tip,level,light,.021f)
        solid(listOf(tip-Offset(.207f,.122f),tip,tip+Offset(-.207f,.122f)),level-.04f,level+.04f,p.accent)
        for (sign in listOf(-1f,1f)) line(shaft+Offset(.14f,0f),shaft+Offset(0f,.091f*sign),level,p.accent,.05f)
        if (front && cycle in .71f.. .94f) {
            for (i in 0..5) {
                val a = tau*i/6
                val r = .21f + (cycle-.71f)*1.34f
                val hit = target - normal * .115f
                stroke(vertex(hit+side*cos(a)*r,z+sin(a)*r),
                    vertex(hit+side*cos(a)*(r+.12f),z+sin(a)*(r+.12f)),p.live,.04f)
            }
        }
    }

    private fun processor(device: BeltDevice, phase: Float, spinning: Boolean) {
        val tint = if (spinning) p.accent else p.rim
        val h = Offset(0f, -.13f)
        fun chip(at: Offset, size: Float, level: Float) {
            val footprint = plate(at, size, size, size * .11f)
            solid(footprint, .278f, level, graphite)
            solid(plate(at, size * .88f, size * .88f), level, level + .033f, steel)
            solid(plate(at, size * .75f, size * .75f), level + .033f, level + .066f, p.board)
            if (detail) for (turn in 0..3) for (i in -2..2) {
                val a = Offset(size * .48f, size * i * .14f).turn(turn)
                line(at + a, at + a + Offset(.113f, 0f).turn(turn), level - .04f, steel, .032f)
            }
        }
        when (device.kind?.id) {
            "logicCalculator" -> {
                fun chipBank() {
                    chip(h + Offset(-.36f, -.09f), .89f, .91f)
                    val chipTop = h + Offset(-.36f, -.09f)
                    for (index in (0..8).sortedBy { scene.depth(Offset((it % 3).toFloat(), (it / 3).toFloat())) }) {
                        val i = index % 3
                        val j = index / 3
                        val tile = chipTop + Offset((i - 1) * .192f, (j - 1) * .192f)
                        val offset = if (spinning) (.5f + .5f * sin(phase * 2f + i + j * 3f)) else .15f
                        solid(plate(tile, .147f, .147f, .027f), .978f, 1.01f + offset * .24f,
                            lerp(steel, tint, offset))
                    }
                }
                val chipInFront = scene.depth(Offset(-.854f, -.06f)) > 0f
                if (!chipInFront) chipBank()
                val shaft = h + Offset(.494f, -.03f)
                disc(shaft, .411f, .29f, .56f, graphite, 12)
                disc(shaft, .397f, .56f, .84f, steel, 12)
                rotor(shaft, .347f, .84f, phase, tint, 8)
                solid(ring(shaft, .394f), .85f, 1.06f, glass, ring(shaft, .356f), true)
                if (chipInFront) chipBank()
                for (n in 0..2) {
                    val bar = h + Offset(.494f, .45f + n * .085f)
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
            "logicGenerator" -> {
                solid(plate(h, 1.74f, 1.12f), .27f, .435f, steel)
                solid(plate(h, 1.61f, .99f), .435f, .48f, graphite)
                val trace = List(41) { i ->
                    val t = i / 40f
                    val wave = sin(t * tau * 2f - phase)
                    val amp = wave.sign
                    screen(h + Offset(1.42f * (t - .5f), amp * .293f), .482f)
                }
                luminous(trace, if (spinning) p.accent else light, .038f)
                for (i in 0..3) disc(h + Offset(-.6f + i * .4f, .725f), .086f, .27f, .423f, ceramic, 10)
            }
            else -> {
                chip(h, 1.07f, .51f)
                for (i in 0..3) arc(h, .781f, .47f, i * tau / 4 + phase, 1.19f, .046f, tint)
                with(scene) { plane(.59f) { moduleGlyph(device.kind, this@PlannerModels.origin + h * cell, .74f * cell, this@PlannerModels.p) } }
            }
        }
    }

    // 罩体沿整个底座闭合，拉远后雾度增加，侧面比观察面更不透明。
    private fun enclosure(device: BeltDevice, w: Float, h: Float, back: Boolean = false) {
        val cut = if (device.singleCell) .091f else .178f
        val top = device.deck
        val base = plate(Offset.Zero, w - .088f, h - .088f, cut)
        val cover = plate(Offset.Zero, w - .122f, h - .122f, cut)
        val lower = base.map { screen(it, .134f) }
        val upper = cover.map { screen(it, top) }
        val frost = lerp(p.paper,p.accent,.074f)
        for (i in lower.indices) {
            val j = (i+1)%lower.size
            val a = lower[j]-lower[i]
            val b = upper[i]-lower[i]
            if ((a.x*b.y-a.y*b.x <= 0f) != back) continue
            val wall = contour(listOf(lower[i],lower[j],upper[j],upper[i]))
            if (back) {
                drawPath(wall,lerp(frost,p.rim,.12f))
                continue
            }
            drawPath(wall,lerp(frost,p.rim,if (i%2==0) .22f else .34f),alpha=if (detail) .54f else .73f)
            drawPath(wall,p.rim,alpha=.74f,style=Stroke(thick(.012f)))
        }
        if (back) return
        val lid = contour(upper)
        drawPath(lid, frost, alpha = if (close) .16f else if (detail) .27f else .47f)
        drawPath(lid, p.rim, style=Stroke(thick(.034f),join=StrokeJoin.Round))
        drawPath(lid, light, style=Stroke(thick(.015f),join=StrokeJoin.Round))
        if (detail) {
            for (i in listOf(0,4)) {
                val from = upper[i]
                val to = upper[i+1]
                drawLine(light,from,from + (to-from)*.43f,thick(.049f),StrokeCap.Round,alpha=.63f)
            }
        }
    }

    // 面板与机身共用外轮廓。带面在机身边界结束，侧面插座和盖板上方的指示灯共用同一个信号。
    private fun terminals(device: BeltDevice, sockets: List<BeltSocket>, hints: Boolean) {
        val compact = device.singleCell
        for (socket in sockets) {
            val normal = socket.outward.point.turn(scene.basisTurns)
            val across = normal.turn(1)
            val edge = (socket.cell-device.center).point.turn(scene.basisTurns) + normal*.5f
            val state = signals[socket.port]
            if (socket.pipe) {
                val at = edge - normal * .28f
                solid(ring(at, .176f, 16), device.deck - .04f, pipeHeight, steel, rim = false)
                disc(at, .205f, device.deck, device.deck + .075f, graphite, 16)
                pipe(listOf(at, edge), pipeHeight, .16f, state)
                disc(at, .158f, pipeHeight, pipeHeight + .152f, steel, 16)
                disc(at, .102f, pipeHeight+.152f, pipeHeight+.164f, p.color(state), 16)
                continue
            }
            val tint = p.color(state)
            val a = edge - normal*.047f
            if (scene.facing(origin + a * u, normal) > 0f) {
                fun slot(half: Float, height: Float, color: Color) {
                    val side = across * half
                    val low = railHeight-height
                    val high = railHeight+height
                    val path = contour(listOf(screen(a-side,low),screen(a+side,low),screen(a+side,high),screen(a-side,high)))
                    drawPath(path,color)
                }
                slot(.324f,.132f,inkEdge)
                slot(.279f,.087f,p.paper)
                slot(if (state == Signal.Idle) .093f else .178f,.064f,tint)
            }
            val pivot = edge - normal * if (compact) .13f else .192f
            val z = device.deck + .012f
            fun light(w: Float, d: Float, color: Color) {
                val side = across * w
                val r = normal * d
                drawPath(contour(listOf(pivot-side-r,pivot+side-r,pivot+side+r,pivot-side+r).map { screen(it,z) }),color)
            }
            light(if (compact) .154f else .245f, if (compact) .065f else .105f,inkEdge)
            light(if (compact) .128f else .214f, if (compact) .046f else .083f,p.paper)
            if (state != Signal.Idle) {
                light(if (compact) .113f else .191f,if (compact) .036f else .066f,tint)
            } else if (detail) {
                for (n in -1..1) {
                    val mark = pivot + across * (n * if (compact) .078f else .126f)
                    line(mark-normal*.021f,mark+normal*.021f,z,p.rim,if (compact) .03f else .055f)
                }
            }
            if (socket.label != null && (device.isCore || hints || (detail && device.kind?.id != "hotspot"))) {
                val at = screen(edge - normal * .447f,z)
                val font = min(u * .218f, 14.dp.toPx())
                val width = font * (socket.label.length + .34f)
                drawRoundRect(p.paper,at - Offset(width*.5f,font*.65f),Size(width,font*1.3f),
                    androidx.compose.ui.geometry.CornerRadius(font * .28f),alpha=.9f)
                label(socket.label, at, width, font, p.ink, measurer)
            }
        }
    }

    fun shadow(device: BeltDevice) {
        origin = scene.bounds(device).center
        val rect = scene.bounds(device)
        val base = plate(Offset.Zero,rect.width/u - .08f,rect.height/u - .08f,if (device.singleCell) .095f else .18f)
        val shadow = contour(base.map { screen(it + Offset(.04f,.14f), 0f) })
        drawPath(shadow, shade, alpha = .13f)
        drawPath(shadow, shade, alpha = .068f, style = Stroke(thick(.13f)))
    }

    fun module(device: BeltDevice, status: ModuleStatus?, hints: Boolean) {
        depth.clear()
        origin = scene.bounds(device).center
        val sockets = device.sockets()
        val running = when {
            device.isCore || device.singleCell || device.kind == ControlValveModule.kind -> sockets.any { signals[it.port] == Signal.Supplied }
            else -> status == ModuleStatus.WORKING
        }
        val phase = if (running) angle + device.id % 7 * .23f else 0f
        val rect = scene.bounds(device)
        val w = rect.width / u
        val h = rect.height / u
        val base = plate(Offset.Zero, w - .08f, h - .08f, if (device.singleCell) .095f else .18f)
        if (device.pipeHub) {
            if (device.kind == PipeBridgeModule.kind) {
                for (socket in sockets.filter { it.outward.x > 0 || it.outward.y > 0 }) {
                    val dir = socket.outward.point.turn(scene.basisTurns)
                    pipe((-6..6).map { dir * (it / 12f) }, pipeHeight, .15f, signals[socket.port],
                        if (socket.outward.x != 0) .39f else 0f)
                }
                return
            }
            for (socket in sockets) pipe(listOf(Offset.Zero, socket.outward.point.turn(scene.basisTurns) * .5f),
                pipeHeight, .16f, signals[socket.port])
            disc(Offset.Zero, .31f, pipeHeight-.2f, pipeHeight+.18f, steel)
            disc(Offset.Zero, .22f, pipeHeight+.18f, pipeHeight+.21f, p.color(sockets.maxOf { signals[it.port] }))
            return
        }
        if (device.kind in warehouseKinds) {
            val lamp = if (running) p.live else p.rim
            solid(base, 0f, .18f, graphite)
            solid(plate(Offset.Zero, w-.16f, h-.16f, .1f), .18f, device.deck-.09f, steel)
            solid(plate(Offset.Zero, w-.32f, h-.32f, .08f), device.deck-.09f, device.deck, ceramic)
            val z = device.deck
            when (device.kind) {
                WarehouseSource.kind -> {
                    solid(plate(Offset.Zero, 2.72f, 2.72f, .28f), z, z+.04f, graphite)
                    for (i in 0..3) {
                        val pivot = Offset(.67f, .67f).turn(i)
                        solid(plate(pivot, 1.10f, 1.10f, .16f), z+.04f, z+.12f, steel)
                        disc(pivot, .26f, z+.12f, z+.16f, if (i%2 == 0) lamp else light, 8)
                    }
                    disc(Offset.Zero, .53f, z+.12f, z+.21f, ceramic, 8)
                    disc(Offset.Zero, .29f, z+.21f, z+.26f, lamp, 8)
                }
                WarehouseSegment.kind -> {
                    val along = if (w > h) Offset(1f,0f) else Offset(0f,1f)
                    for (sign in listOf(-1f,1f)) {
                        val offset = along.turn(1) * (sign * 1.41f)
                        line(offset - along * 3.62f, offset + along * 3.62f, z+.01f, graphite, .11f)
                        for (end in listOf(-1f,1f)) disc(offset + along * (3.52f * end), .15f, z, z+.05f, lamp, 8)
                    }
                    solid(plate(Offset.Zero, 2.05f, 2.05f, .18f), z, z+.09f, steel)
                    solid(plate(Offset.Zero, 1.85f, 1.85f, .16f), z+.09f, z+.13f, ceramic)
                    for (i in 0..1) {
                        val d = Offset(.59f,.59f).turn(i)
                        line(-d, d, z+.14f, lamp, .065f)
                    }
                }
                else -> {
                    val dir = sockets.single().outward.point.turn(scene.basisTurns)
                    val side = dir.turn(1)
                    for (i in listOf(-1f, 1f)) {
                        val a = side * i
                        line(a*.48f, a*1.27f, z+.01f, lamp, .075f)
                        line(a*.18f - dir*.12f, dir*.08f, z+.015f, lamp, .063f)
                    }
                    terminals(device, sockets, hints)
                }
            }
            return
        }
        if (device.kind == LogisticsBridgeModule.kind) return smallDevice(device, phase)
        enclosure(device,w,h,back = true)
        if (device.singleCell || device.kind == ControlValveModule.kind) {
            if (device.singleCell) {
                solid(base,0f,.14f,ceramic)
                smallDevice(device, phase)
            } else control(device, phase)
            depth.clear()
            enclosure(device,w,h)
            terminals(device,sockets,hints)
            return
        }
        val hub = Offset.Zero
        solid(base, 0f, .132f, graphite)
        solid(plate(hub, w - .14f, h - .14f, .24f), .132f, .2f, steel)
        solid(plate(hub, w - .205f, h - .205f, .29f), .2f, .26f, ceramic)
        solid(plate(hub, w - .5f, h - .5f, .28f), .26f, .278f, lerp(p.board, p.accent, .12f))
        val exposed = device.modelTop > device.deck
        for (i in 0..3) {
            val axis = Offset(1f, 0f).turn(i)
            val across = axis.turn(1)
            val ext = if (i % 2 == 0) w else h
            val d = if (i % 2 == 0) h else w
            val foot = axis * (ext / 2 - .305f) + across * (d / 2 - .305f)
            disc(foot, .096f, .255f, .39f, steel, 6)
            disc(foot, .042f, .39f, .405f, graphite, 6)
            if (close && (!exposed || device.isCore)) for (j in -3..3) {
                val start = axis * (ext * .5f - .45f) + across * (.18f * j)
                val end = start - axis * .275f
                line(start, end, .281f, p.rim, .015f)
                line(end, end + across * .14f - axis * .16f, .281f, p.rim, .015f)
                drawCircle(steel, thick(.023f), screen(start, .28f))
            }
        }
        when {
            device.isCore -> coreBoard(running)
            exposed -> functionBoard(running)
            else -> processor(device, phase, running)
        }
        if (!exposed) {
            for (i in 0..2) {
                val start = Offset(-.42f + .42f * i, .94f)
                line(start, start + Offset(.26f, 0f), .30f, steel, .07f)
            }
        }
        depth.clear()
        enclosure(device,w,h)
        val router = device.kind?.id == "hotspot"
        terminals(device, if (router) sockets.filterNot { it.pipe } else sockets, hints)
        // 电路、罩体和端口先合成。上层实体自行处理深度，背侧端口不会透过工作机构。
        if (exposed) {
            depth.clear()
            when (device.kind?.id) {
                null -> coreTower(phase, running, device.deck)
                "hotspot" -> {
                    val yaw = device.turns + scene.basisTurns
                    fun shell(width: Float, height: Float) = plate(Offset.Zero, width, height, .11f).map { it.turn(yaw) }
                    solid(shell(1.82f, 1.01f), .45f, .68f, graphite)
                    solid(shell(1.87f, 1.05f), .68f, .795f, ceramic)
                    for (side in listOf(-1f, 1f)) {
                        val at = Offset(.72f * side, -.28f).turn(yaw)
                        disc(at, .12f, .77f, .95f, graphite)
                        disc(at, .065f, .95f, 1.85f, ceramic)
                        disc(at, .067f, 1.78f, 1.86f, p.accent)
                    }
                    for (i in -2..2) disc(Offset(i * .2f, .26f).turn(yaw), .056f, .795f, .82f,
                        if (running && sin(phase + i) > 0f) p.live else graphite)
                    terminals(device, sockets.filter { it.pipe }, hints)
                }
                "connection" -> plug(phase, running)
                "capture" -> dish(phase)
                "securityAudit" -> archery(phase, running)
            }
        }
    }
}
