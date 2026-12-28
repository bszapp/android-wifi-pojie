package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import kotlin.math.abs

internal class PlannerVertex(val at: Offset, val depth: Float, val z: Float)

internal infix fun Offset.cross(other: Offset) = x * other.y - y * other.x

/** 每台设备独立保留已经绘制的实心面。透明层参与遮挡判断，但不写入遮挡表。 */
internal class PlannerDepth(private val canvas: Canvas) {
    private class Face(val points: List<PlannerVertex>, val box: Rect, val top: Float)
    private val faces = ArrayList<Face>()
    private val mask = Path()
    val count get() = faces.size
    fun clear() = faces.clear()

    // 找跨度较大的三角形求深度平面，避免细长斜面和圆周相邻三点的误差。
    private class Plane(points: List<PlannerVertex>) {
        private val start = points.first()
        private val dx: Float
        private val dy: Float
        init {
            val b = points.maxBy { (it.at - start.at).getDistanceSquared() }
            val u = b.at - start.at
            val c = points.maxBy { abs(u cross (it.at - start.at)) }
            val v = c.at - start.at
            val d = u cross v
            val du = b.depth - start.depth
            val dv = c.depth - start.depth
            if (abs(d) < .0001f) {
                // 线段沿自身方向插值，投影成点时使用端点深度。
                val k = du / u.getDistanceSquared().coerceAtLeast(.0001f)
                dx = u.x * k
                dy = u.y * k
            } else {
                dx = (du * v.y - dv * u.y) / d
                dy = (dv * u.x - du * v.x) / d
            }
        }
        fun difference(p: PlannerVertex): Float {
            val delta = p.at - start.at
            return p.depth - start.depth - dx * delta.x - dy * delta.y - .0002f
        }
    }

    // 两平面的交线把旧面分成两半。只从本次绘制中扣掉旧面靠近相机的一半。
    private fun occlude(points: List<PlannerVertex>, plane: Plane) {
        var a = points.last()
        var da = plane.difference(a)
        var first = true
        fun add(p: Offset) {
            if (first) mask.moveTo(p.x, p.y) else mask.lineTo(p.x, p.y)
            first = false
        }
        for (b in points) {
            val db = plane.difference(b)
            if ((da > 0f) != (db > 0f)) add(a.at + (b.at - a.at) * (da / (da - db)))
            if (db > 0f) add(b.at)
            a = b
            da = db
        }
        if (!first) mask.close()
    }

    fun paint(points: List<PlannerVertex>, opaque: Boolean = false, padding: Float = 0f,
        limit: Int = count, draw: () -> Unit) {
        val box = Rect(points.minOf { it.at.x }, points.minOf { it.at.y },
            points.maxOf { it.at.x }, points.maxOf { it.at.y }).inflate(padding)
        val bottom = points.minOf { it.z }
        var plane: Plane? = null
        for (i in 0 until limit) {
            val face = faces[i]
            // 相机在所有零件上方，同一条视线上更低的面不可能挡住更高的面。
            if (face.top <= bottom || !face.box.overlaps(box)) continue
            if (plane == null) {
                plane = Plane(points)
                mask.reset()
            }
            occlude(face.points, plane)
        }
        if (plane == null || mask.isEmpty) draw() else {
            canvas.save()
            try {
                canvas.clipPath(mask, ClipOp.Difference)
                draw()
            } finally {
                canvas.restore()
            }
        }
        if (opaque) {
            // 非零环绕裁剪需要所有面保持同一绕向，重叠部分才不会抵消。
            val a = points.first().at
            var area = 0f
            for (i in 2 until points.size) area += (points[i-1].at - a) cross (points[i].at - a)
            if (abs(area) > .0001f) faces.add(Face(if (area > 0f) points else points.asReversed(), box, points.maxOf { it.z }))
        }
    }
}
