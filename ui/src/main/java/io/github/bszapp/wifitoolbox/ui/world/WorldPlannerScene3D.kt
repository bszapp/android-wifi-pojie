package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import dev.romainguy.kotlin.math.Float3
import dev.romainguy.kotlin.math.Mat3
import io.github.bszapp.wifitoolbox.contract.world.modules.ControlValveModule
import io.github.bszapp.wifitoolbox.contract.world.modules.LogisticsBridgeModule
import kotlin.math.*

// 世界坐标以格为单位。相机看向地面中心。逆焦距为零时整条视线平行，增大后近处放大、远处缩小。
internal class PlannerProjection(yaw: Float, pitch: Float, private val inverseFocus: Float) {
    private val angle = yaw * PI.toFloat() / 180f
    private val c = cos(angle)
    private val s = sin(angle)
    private val lift = sin(pitch * PI.toFloat() / 180f)
    private val slope = cos(pitch * PI.toFloat() / 180f)
    private val view = Mat3(Float3(c, s * slope, s * lift), Float3(-s, c * slope, c * lift), Float3(0f, -lift, slope))
    val flat = pitch == 0f && yaw == 0f && inverseFocus == 0f

    fun depth(at: Offset): Float = at.x * s + at.y * c

    // d / w 在投影后的三角形内线性变化。直接插值相机空间的 d 会让斜面交线随视角漂移。
    fun depthKey(at: Offset, z: Float): Float {
        val d = depth(at) * lift + z * slope
        return d / (1f - inverseFocus * d).coerceAtLeast(.035f)
    }

    // 相机到平面上一点的向量与法线点积。包含离轴透视，正交时自然退化成平行视线。
    fun facing(at: Offset, normal: Offset): Float =
        lift * depth(normal) - inverseFocus * (at.x * normal.x + at.y * normal.y)

    fun project(at: Offset, z: Float): Offset {
        if (flat) return at
        val v = view * Float3(at.x, at.y, z)
        return Offset(v.x, v.y) / (1f - inverseFocus * v.z).coerceAtLeast(.035f)
    }

    // 反解屏幕射线与指定高度平面的交点。捏合时用新焦距再求一次交点以锁住双指中心。
    fun unproject(at: Offset, z: Float): Offset {
        if (flat) return at
        val y = (at.y * (1f - inverseFocus * z * slope) + z * lift) / (slope + at.y * inverseFocus * lift).coerceAtLeast(.035f)
        val x = at.x * (1f - inverseFocus * (y * lift + z * slope))
        return Offset(c * x + s * y, -s * x + c * y)
    }

    // 用同一齐次投影绘制网格、选框和顶面贴图，矩阵作用于相对视口中心的像素坐标。
    fun plane(z: Float, cell: Float) = Matrix().apply {
        this[0, 0] = c
        this[0, 1] = s * slope
        this[0, 3] = -inverseFocus * s * lift / cell
        this[1, 0] = -s
        this[1, 1] = c * slope
        this[1, 3] = -inverseFocus * c * lift / cell
        this[3, 1] = -z * lift * cell
        this[3, 3] = 1f - inverseFocus * z * slope
    }
}

internal const val railHeight = .295f
internal const val pipeHeight = 1.16f
internal const val coreTowerHeight = 4.08f

// 端口和选框贴在电路盖板上。外露机构仅占底座中央的一部分。
internal val BeltDevice.deck: Float get() = when {
    isCore -> .74f
    kind == LogisticsBridgeModule.kind -> .82f
    kind?.id == "warehouseOutlet" -> .52f
    kind?.id == "warehouseSource" || kind?.id == "warehouseSegment" -> .56f
    kind?.id == "pipeBridge" -> pipeHeight + .55f
    pipeHub -> pipeHeight + .21f
    singleCell -> .77f
    kind == ControlValveModule.kind -> .855f
    kind?.id == "hotspot" || kind?.id == "connection" || kind?.id == "capture" || kind?.id == "securityAudit" -> .45f
    kind?.id == "logicCalculator" -> 1.30f
    else -> .86f
}

internal val BeltDevice.modelTop: Float get() = when {
    isCore -> coreTowerHeight
    kind?.id == "warehouseSource" -> .82f
    kind?.id == "warehouseSegment" -> .70f
    kind?.id == "hotspot" -> 1.86f
    kind?.id == "connection" -> 1.58f
    kind?.id == "capture" -> 2.34f
    kind?.id == "securityAudit" -> 2.01f
    else -> deck
}

internal fun BeltEditorState.pickMapPoint(pixel: Offset, view: PlannerScene3D): Offset {
    if (view.modelAlpha == 0f) return view.grid(pixel)
    val high = view.grid(pixel, pipeHeight)
    if (piping || !wiring && high.beltCell() in pipeCells) return high
    if (previewActive) return view.grid(pixel, preview?.deck ?: railHeight)
    val floor = view.grid(pixel)
    val ray = view.grid(pixel, 1f) - floor
    var nearest = -1f
    var result = floor + ray * railHeight
    for (device in devices) {
        val delta = device.midpoint - floor
        val top = device.modelTop
        if (abs(delta.x) > device.radiusX + .5f + abs(ray.x) * top ||
            abs(delta.y) > device.radiusY + .5f + abs(ray.y) * top) continue
        fun hit(rx: Float, ry: Float, low: Float, high: Float) {
            var enter = low
            var exit = high
            fun clip(center: Float, radius: Float, step: Float): Boolean {
                if (abs(step) < .0001f) return abs(center) <= radius
                val a = (center - radius) / step
                val b = (center + radius) / step
                enter = max(enter, min(a, b))
                exit = min(exit, max(a, b))
                return enter <= exit
            }
            if (clip(delta.x, rx, ray.x) && clip(delta.y, ry, ray.y) && exit > nearest) {
                nearest = exit
                result = floor + ray * exit
            }
        }
        val deck = device.deck
        hit(device.radiusX + .456f, device.radiusY + .456f, 0f, deck)
        if (device.isCore) {
            hit(2f, 2f, deck, 1.37f)
            hit(1.32f, 1.32f, 1.37f, top)
        } else if (top > deck) {
            hit(1.13f, 1.03f, deck, top)
        }
    }
    return result
}

internal class PlannerScene3D(
    val camera: BeltCamera,
    size: Size,
    val cell: Float,
    val activeArea: Rect,
    private val bank: Float = 0f,
    private val blend: Float = if (camera.oblique) 1f else 0f,
    flatLabels: Boolean = false,
    private val minimumZoom: Float = .5f,
) {
    val viewport = Rect(Offset.Zero, size)
    private val origin = activeArea.center
    private val quarter = (camera.yaw / 90f).roundToInt()
    // 二维左转也短暂抬起视角，落回水平顶视时恰好对齐下一个整格方向。
    private val arc = bank * (1f - blend)
    private val depth = blend + arc * .44f
    val modelAlpha = (depth / .31f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
    // 模型始终沿世界轴建模。俯视绘制才把整格方向烘入端口，保持二维文字正立。
    val basisTurns = if (modelAlpha == 0f || flatLabels) quarter and 3 else 0
    private fun lens(unit: Float, state: BeltCamera): PlannerProjection {
        val yaw = state.yaw - basisTurns * 90f
        val pitch = state.pitch * blend + arc * 19f
        val inverse = depth * (.78f * unit / max(viewport.width, viewport.height).coerceAtLeast(1f)).coerceAtMost(.112f)
        return PlannerProjection(yaw % 360f, pitch, inverse)
    }
    private val projection = lens(cell, camera)
    val axisAligned get() = projection.flat
    fun depth(at: Offset) = projection.depth(at)
    fun topLayer() = if (basisTurns == (quarter and 3)) this else
        PlannerScene3D(camera, viewport.size, cell, activeArea, bank, blend, flatLabels = true)

    private fun local(pixel: Offset, z: Float = 0f) = projection.unproject((pixel - origin) / cell, z)
    fun grid(pixel: Offset, z: Float = 0f) = camera.center + local(pixel, z).turn(-basisTurns)
    // 同一帧内可收到多次触控事件。用最新手势状态反投影，避免沿用上一帧的角度和缩放。
    fun transform(target: BeltCamera, pivot: Offset, pan: Offset, scale: Float = 1f,
        twist: Float = 0f, tilt: Float = 0f, height: Float = 0f): BeltCamera {
        val next = target.copy(
            zoom = (target.zoom * scale).coerceIn(minimumZoom, 8f),
            yaw = (target.yaw + twist) % 360f,
            pitch = (target.pitch + tilt).coerceIn(10f, 57f),
        )
        val oldCell = cell * target.zoom / camera.zoom
        val newCell = cell * next.zoom / camera.zoom
        val previous = lens(oldCell, target)
        val updated = if (scale == 1f && twist == 0f && tilt == 0f) previous else lens(newCell, next)
        val old = previous.unproject((pivot - origin) / oldCell, height)
        val moved = updated.unproject((pivot + pan - origin) / newCell, height)
        return next.centered(target.center + (old - moved).turn(-basisTurns))
    }

    private val corners = listOf(viewport.topLeft, viewport.topRight, viewport.bottomRight, viewport.bottomLeft)
    private val floorPoints = corners.map { local(it) }
    private val visible = (floorPoints + corners.map { local(it, coreTowerHeight) }).map { camera.center + it.turn(-basisTurns) }
    val columns = floor(visible.minOf { it.x }).toInt() - 1..ceil(visible.maxOf { it.x }).toInt() + 1
    val rows = floor(visible.minOf { it.y }).toInt() - 1..ceil(visible.maxOf { it.y }).toInt() + 1
    fun position(tile: BeltCell) = origin + (tile.point - camera.center).turn(basisTurns) * cell
    fun vertex(at: Offset, height: Float) = if (projection.flat) at else origin + projection.project((at - origin) / cell, height) * cell
    fun surface(at: Offset, height: Float): PlannerVertex {
        val local = (at - origin) / cell
        return PlannerVertex(origin + projection.project(local, height) * cell, projection.depthKey(local, height), height)
    }
    fun facing(at: Offset, normal: Offset) = projection.facing((at - origin) / cell, normal)
    fun anchor(tile: BeltCell, z: Float) = vertex(position(tile), z)
    fun badge(device: BeltDevice): Offset {
        val r = bounds(device)
        if (projection.flat) return r.topCenter
        val z = device.deck
        val top = minOf(vertex(r.topLeft, z).y, vertex(r.topRight, z).y, vertex(r.bottomLeft, z).y, vertex(r.bottomRight, z).y)
        return Offset(vertex(r.center, z).x, top)
    }
    fun attachment(editor: BeltEditorState): Offset? {
        val device = editor.selected?.device
        val cell = editor.candidateAnchor ?: editor.activeSocket?.cell ?: device?.center ?: editor.selected?.cell ?: return null
        val height = when {
            editor.pipeHit || editor.activeSocket?.pipe == true -> pipeHeight
            editor.candidateAnchor != null -> editor.deviceAt(cell)?.deck
            editor.activeSocket != null -> device?.deck
            else -> device?.modelTop
        }
        if (device != null && editor.activeSocket == null && editor.candidateAnchor == null) return vertex(bounds(device).center, device.modelTop)
        return anchor(cell, height ?: railHeight)
    }

    fun bounds(device: BeltDevice): Rect {
        val r = Offset(device.radiusX + .5f, device.radiusY + .5f).turn(basisTurns) * cell
        val half = Offset(abs(r.x), abs(r.y))
        val at = origin + (device.midpoint - camera.center).turn(basisTurns) * cell
        return Rect(at - half, at + half)
    }

    // 和模型顶点使用相同的透视除法。网格延伸到系统栏和应用工具栏背后。
    fun DrawScope.plane(height: Float, paint: DrawScope.() -> Unit) {
        if (projection.flat) return paint()
        withTransform({
            translate(origin.x, origin.y)
            transform(projection.plane(height, cell))
            translate(-origin.x, -origin.y)
        }, paint)
    }

    fun DrawScope.floorGrid(p: PlannerPaint) {
        val zero = position(BeltCell(0, 0))
        if (projection.flat) return drawMapGrid(p, zero, cell)
        val start = origin + Offset(floorPoints.minOf { it.x } - 1f, floorPoints.minOf { it.y } - 1f) * cell
        val end = origin + Offset(floorPoints.maxOf { it.x } + 1f, floorPoints.maxOf { it.y } + 1f) * cell
        plane(0f) {
            withTransform({ inset(start.x, start.y, viewport.width - end.x, viewport.height - end.y) }) {
                drawMapGrid(p, zero - start, cell)
            }
        }
    }
}
