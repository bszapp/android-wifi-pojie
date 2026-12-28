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

internal const val railHeight = .265f
internal val BeltDevice.deck: Float get() = when {
    isCore -> 1.27f
    kind == LogisticsBridgeModule.kind -> .68f
    singleCell -> .54f
    kind == ControlValveModule.kind -> .855f
    else -> .86f
}

// 机芯高于外圈插座。最外一圈的拾取和气泡需跟随机座接口高度。
internal fun BeltDevice.surface(at: BeltCell) = when {
    singleCell -> deck
    abs(at.x - center.x) == radiusX || abs(at.y - center.y) == radiusY -> .38f
    else -> deck
}

internal fun BeltEditorState.pickMapPoint(pixel: Offset, view: PlannerScene3D): Offset {
    if (view.modelAlpha == 0f) return view.grid(pixel)
    if (previewActive) return view.grid(pixel, preview?.deck ?: railHeight)
    val floor = view.grid(pixel)
    val ray = view.grid(pixel, 1f) - floor
    var nearest = -1f
    var result = floor + ray * railHeight
    for (device in devices) {
        val delta = device.center.point - floor
        if (abs(delta.x) > device.radiusX + .5f + abs(ray.x) * device.deck ||
            abs(delta.y) > device.radiusY + .5f + abs(ray.y) * device.deck) continue
        var enter = 0f
        var exit = device.deck
        fun clip(center: Float, radius: Float, step: Float): Boolean {
            if (abs(step) < .0001f) return abs(center) <= radius
            val a = (center - radius) / step
            val b = (center + radius) / step
            enter = max(enter, min(a, b))
            exit = min(exit, max(a, b))
            return enter <= exit
        }
        if (clip(delta.x, device.radiusX + .499f, ray.x) && clip(delta.y, device.radiusY + .499f, ray.y) && exit > nearest) {
            val upper = floor + ray * exit
            val socket = floor + ray * min(exit, .38f)
            val height = if (device.surface(socket.beltCell()) < device.deck && device.contains(socket.beltCell())) {
                min(exit, .38f)
            } else if (device.contains(upper.beltCell())) exit else continue
            if (height < enter || height <= nearest) continue
            nearest = height
            result = floor + ray * nearest
        }
    }
    return result
}

internal class PlannerScene3D(
    target: BeltCamera,
    size: Size,
    val cell: Float,
    val activeArea: Rect,
    private val rotation: Float = target.turns.toFloat(),
    private val blend: Float = if (target.oblique) 1f else 0f,
    flatLabels: Boolean = false,
) {
    val viewport = Rect(Offset.Zero, size)
    private val origin = activeArea.center
    private val quarter = rotation.roundToInt()
    // 二维左转也短暂抬起视角，落回水平顶视时恰好对齐下一个整格方向。
    private val arc = sin(abs(rotation - quarter) * PI.toFloat()) * (1f - blend)
    private val depth = blend + arc * .44f
    val modelAlpha = (depth / .31f).coerceIn(0f, 1f).let { it * it * (3f - 2f * it) }
    // 模型始终沿世界轴建模。俯视绘制才把整格方向烘入端口，保持二维文字正立。
    val camera = target.copy(turns = if (modelAlpha == 0f || flatLabels) quarter else 0)
    private val yaw = ((rotation - camera.turns) % 4f) * 90f + camera.orbit * blend
    private val pitch = camera.pitch * blend + arc * 19f
    private fun lens(unit: Float) = PlannerProjection(yaw, pitch,
        depth * (.78f * unit / max(viewport.width, viewport.height).coerceAtLeast(1f)).coerceAtMost(.112f))
    private val projection = lens(cell)
    fun topLayer() = if (camera.turns == quarter) this else
        PlannerScene3D(camera, viewport.size, cell, activeArea, rotation, blend, flatLabels = true)

    private fun local(pixel: Offset, z: Float = 0f) = projection.unproject((pixel - origin) / cell, z)
    fun grid(pixel: Offset, z: Float = 0f) = camera.center + local(pixel, z).turn(-camera.turns)
    fun transform(target: BeltCamera, pivot: Offset, pan: Offset, scale: Float = 1f, turn: Int = 0): BeltCamera {
        val next = target.copy(zoom = (target.zoom * scale).coerceIn(.5f, 8f), turns = target.turns + turn)
        val oldCell = cell * target.zoom / camera.zoom
        val newCell = cell * next.zoom / camera.zoom
        val old = lens(oldCell).unproject((pivot - origin) / oldCell, 0f).turn(-camera.turns)
        val moved = lens(newCell).unproject((pivot + pan - origin) / newCell, 0f).turn(-camera.turns - turn)
        return next.centered(target.center + old - moved)
    }

    private val corners = listOf(viewport.topLeft, viewport.topRight, viewport.bottomRight, viewport.bottomLeft)
    private val floorPoints = corners.map { local(it) }
    private val visible = (floorPoints + corners.map { local(it, 1.5f) }).map { camera.center + it.turn(-camera.turns) }
    val columns = floor(visible.minOf { it.x }).toInt() - 1..ceil(visible.maxOf { it.x }).toInt() + 1
    val rows = floor(visible.minOf { it.y }).toInt() - 1..ceil(visible.maxOf { it.y }).toInt() + 1
    fun position(tile: BeltCell) = origin + (tile.point - camera.center).turn(camera.turns) * cell
    fun vertex(at: Offset, height: Float) = if (projection.flat) at else origin + projection.project((at - origin) / cell, height) * cell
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
        return anchor(cell, (if (editor.candidateAnchor != null) editor.deviceAt(cell) else device)?.surface(cell) ?: railHeight)
    }

    fun bounds(device: BeltDevice): Rect {
        val r = Offset(device.radiusX + .5f, device.radiusY + .5f).turn(camera.turns) * cell
        val half = Offset(abs(r.x), abs(r.y))
        val at = position(device.center)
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
