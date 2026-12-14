package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private val gridColor = Color(0xff5c6773)
private val selectionColor = Color(0xffffa500)
private val portTint = ColorFilter.tint(Color(0xff334155))
private val crossTint = ColorFilter.tint(Color(0xffff4b24))
private val scanlineTint = ColorFilter.tint(Color(0xff666666))
// 原版物流精灵逐通道乘色，保留蓝图带面的纹理和透明度。
private val beltTint = ColorFilter.tint(Color(0xffd9822b), BlendMode.Modulate)
private val beltFocusTint = ColorFilter.tint(Color(0xff8795a8), BlendMode.Modulate)
private val beltGroupTint = ColorFilter.tint(Color(0xff399ee6), BlendMode.Modulate)
private val beltInvalidTint = ColorFilter.tint(Color.Red, BlendMode.Modulate)
private val touchAccent = Color(0xff1f7fb3)

private class DeviceImages(val body: ImageBitmap, val avatar: ImageBitmap?)
private class BeltImages(val straight: ImageBitmap, val clockwise: ImageBitmap, val counterclockwise: ImageBitmap)
private class PortImages(val input: ImageBitmap, val output: ImageBitmap, val cross: ImageBitmap)

@Composable
internal fun WorldBeltCanvas(editor: BeltEditorState, enabled: Boolean) {
    val spriteNames by remember(editor) {
        derivedStateOf { editor.devices.map { plannerSprite(it.kind) }.distinct() }
    }
    val devices = spriteNames.associateWith { sprite ->
        key(sprite) {
            DeviceImages(
                rememberPlannerImage("blueprint-view/sprites/$sprite.webp"),
                if (sprite.startsWith("item_log_")) null else rememberPlannerImage("3d-top-view/avatar/$sprite.webp"),
            )
        }
    }
    val belts = BeltImages(
        rememberPlannerImage("blueprint-view/sprites/belt_straight_1x1.webp"),
        rememberPlannerImage("blueprint-view/sprites/belt_turn_cw_1x1.webp"),
        rememberPlannerImage("blueprint-view/sprites/belt_turn_ccw_1x1.webp"),
    )
    val suffix = if (editor.mouse) "" else "-mobile"
    val ports = PortImages(
        rememberPlannerImage("textures/solid-port-chevron-input$suffix.webp"),
        rememberPlannerImage("textures/solid-port-chevron-output$suffix.webp"),
        rememberPlannerImage("textures/port-cross$suffix.webp"),
    )
    val scanline = rememberPlannerImage("textures/scanline-45deg-50opacity.webp")
    val overlay = rememberPlannerImage("textures/blueprint-overlay-tile.webp")
    val scanBrush = remember(scanline) { ShaderBrush(ImageShader(scanline, TileMode.Repeated, TileMode.Repeated)) }
    val overlayBrush = remember(overlay) { ShaderBrush(ImageShader(overlay, TileMode.Repeated, TileMode.Repeated)) }
    val measurer = rememberTextMeasurer()
    val hoverStart by remember(editor) {
        derivedStateOf {
            if (editor.mouse && editor.wiring && editor.stroke == null) {
                editor.hover?.let { editor.sockets[it] }?.takeIf { it.output || it.flexible }
            } else null
        }
    }
    val previewIds by remember(editor) {
        derivedStateOf { editor.previewGroup.mapTo(mutableSetOf()) { it.id } }
    }
    val animate = editor.selected?.device != null || editor.preview != null || editor.stroke != null ||
        editor.marquee != null || hoverStart != null || previewIds.isNotEmpty()
    var frame by remember { mutableLongStateOf(0L) }
    LaunchedEffect(animate) {
        if (animate) while (true) frame = withFrameMillis { it }
    }
    var pressProgress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(editor.pressing != null) {
        pressProgress = 0f
        if (editor.pressing != null) {
            val start = withFrameMillis { it }
            while (pressProgress < 1f) {
                pressProgress = withFrameMillis { ((it - start) / 300f).coerceAtMost(1f) }
            }
        }
    }
    Canvas(
        Modifier.fillMaxSize().clipToBounds().beltInput(editor, enabled).semantics {
            contentDescription = "传送带画布，${editor.draft.devices.size}台设备，${editor.draft.belts.size}条传送带"
        },
    ) {
        val view = BlueprintView(editor.camera, size, 16.dp.toPx() * editor.camera.zoom)
        val focus = BlueprintFocus(scanBrush, overlayBrush, scanline.width * (frame % 2000) / 2000f, view.cell)
        drawRect(Color(0xffeef3f8))
        drawGrid(view)
        if (editor.previewGroup.isNotEmpty()) {
            val bounds = editor.previewGroup.map(view::bounds).reduce { a, b ->
                Rect(min(a.left, b.left), min(a.top, b.top), max(a.right, b.right), max(a.bottom, b.bottom))
            }
            drawRect(Color(0xff0f2f66), bounds.topLeft, bounds.size, alpha = .5f)
        }
        editor.paths.forEachIndexed { index, path ->
            val belt = editor.belts[index]
            val moving = belt.start.moduleId in previewIds && belt.end?.moduleId in previewIds
            val tint = when {
                moving || editor.isBeltInSelection(index, path) -> beltGroupTint
                editor.selected?.pathIndex == index -> beltFocusTint
                else -> beltTint
            }
            drawBelt(view, belts, editor, belt, path, tint, if (moving) focus else null)
        }
        editor.stroke?.let { stroke ->
            drawBelt(view, belts, editor, stroke, stroke.path(editor.sockets, editor.cursor), beltFocusTint, focus)
        }
        hoverStart?.let { start ->
            val bounds = square(view.position(start.outside), view.cell)
            drawSprite(belts.straight, bounds, start.outward.heading() + view.camera.turns, beltFocusTint)
            drawBeltPreview(bounds, focus, invalid = false)
        }
        for (device in editor.devices) {
            val bounds = view.bounds(device)
            if (!bounds.overlaps(view.viewport)) continue
            val image = devices[plannerSprite(device.kind)] ?: continue
            drawSprite(image.body, bounds, device.turns + view.camera.turns)
            image.avatar?.let { drawSprite(it, square(bounds.center, view.cell * 14f / 16f)) }
            val preview = editor.preview?.id == device.id
            val groupPreview = device.id in previewIds
            val endpoint = hoverStart?.port?.moduleId == device.id || editor.stroke?.start?.moduleId == device.id ||
                editor.stroke?.end?.moduleId == device.id
            drawFocus(
                bounds, focus,
                single = preview || endpoint || editor.selected?.device?.id == device.id,
                group = groupPreview || device.id in editor.selection,
                invalid = (preview || groupPreview) && editor.placementBlocked,
            )
        }
        drawPorts(view, ports, editor, hoverStart)
        if (editor.mouse && editor.stroke == null && editor.preview == null && editor.previewGroup.isEmpty()) {
            editor.hoverCell?.let { drawHover(view, editor, it) }
        }
        editor.marquee?.let { (a, b) -> drawMarquee(view, a.beltCell(), b.beltCell(), frame, measurer) }
        editor.pressing?.let { drawPressIndicator(view.position(it), pressProgress) }
    }
}

private fun square(center: Offset, side: Float) = Rect(center - Offset(side / 2, side / 2), Size(side, side))

private class BlueprintView(val camera: BeltCamera, size: Size, val cell: Float) {
    val viewport = Rect(Offset.Zero, size)
    private val half = viewport.center.turn(-camera.turns) / cell
    val columns = floor(camera.x - abs(half.x)).toInt() - 1..ceil(camera.x + abs(half.x)).toInt() + 1
    val rows = floor(camera.y - abs(half.y)).toInt() - 1..ceil(camera.y + abs(half.y)).toInt() + 1

    fun position(tile: BeltCell) = viewport.center + (tile.point - camera.center).turn(camera.turns) * cell

    fun bounds(device: BeltDevice): Rect {
        val radius = Offset(device.radiusX + .5f, device.radiusY + .5f).turn(camera.turns) * cell
        val extent = Offset(abs(radius.x), abs(radius.y))
        val center = position(device.center)
        return Rect(center - extent, center + extent)
    }
}

private fun DrawScope.drawGrid(view: BlueprintView) {
    val cell = view.cell
    val zoom = cell / density
    val fine = ((zoom - 8f) / 8f).coerceIn(0f, 1f)
    val major = ((zoom - 4f) / 4f).coerceIn(0f, 1f)
    if (major == 0f) return
    val majorWidth = if (zoom >= 16) 2.dp.toPx() else 1.dp.toPx()
    val stride = if (fine == 0f) 5 else 1
    val span = stride * cell
    val dash = PathEffect.dashPathEffect(floatArrayOf(span / 2, span / 2))
    val firstX = floor(view.columns.first.toFloat() / stride).toInt() * stride
    val firstY = floor(view.rows.first.toFloat() / stride).toInt() * stride
    val columns = firstX..view.columns.last + stride step stride
    val rows = firstY..view.rows.last + stride step stride
    val dots = columns.map { Offset((it - firstX) * cell, 0f) }
    val origin = view.position(BeltCell(firstX, firstY)) - Offset(cell / 2, cell / 2).turn(view.camera.turns)
    withTransform({
        translate(origin.x, origin.y)
        rotate(view.camera.turns * 90f, Offset.Zero)
    }) {
        val width = (columns.last - firstX) * cell
        val height = (rows.last - firstY) * cell
        for (column in columns) {
            val x = (column - firstX) * cell
            val thick = column % 5 == 0
            drawLine(
                gridColor, Offset(x, span / 4), Offset(x, height),
                strokeWidth = if (thick) majorWidth else density, pathEffect = dash,
                alpha = .3f * (if (thick) major else fine),
            )
        }
        for (row in rows) {
            val y = (row - firstY) * cell
            val thick = row % 5 == 0
            drawLine(
                gridColor, Offset(span / 4, y), Offset(width, y),
                strokeWidth = if (thick) majorWidth else density, pathEffect = dash,
                alpha = .3f * (if (thick) major else fine),
            )
            translate(top = y) {
                drawPoints(dots, PointMode.Points, gridColor, min(majorWidth, cell * .24f), StrokeCap.Square, alpha = .525f * major)
            }
        }
    }
}

private fun DrawScope.drawSprite(image: ImageBitmap, bounds: Rect, turns: Int = 0, tint: ColorFilter? = null) {
    val width = if (turns % 2 == 0) bounds.width else bounds.height
    val height = if (turns % 2 == 0) bounds.height else bounds.width
    withTransform({
        translate(bounds.center.x, bounds.center.y)
        rotate(turns * 90f, Offset.Zero)
        scale(width / image.width, height / image.height, Offset.Zero)
    }) {
        drawImage(image, Offset(-image.width / 2f, -image.height / 2f), colorFilter = tint)
    }
}

private fun BeltCell.heading() = when {
    x > 0 -> 0
    y > 0 -> 1
    x < 0 -> 2
    else -> 3
}

private fun BeltEditorState.isBeltInSelection(index: Int, path: List<BeltCell>): Boolean {
    val selected = index in selectedBelts
    val (start, end) = marquee ?: return selected
    val left = min(start.x, end.x)
    val right = max(start.x, end.x)
    val top = min(start.y, end.y)
    val bottom = max(start.y, end.y)
    for (i in 1..path.lastIndex) {
        val a = path[i - 1]
        val b = path[i]
        if (min(a.x, b.x) <= right && max(a.x, b.x) >= left && min(a.y, b.y) <= bottom && max(a.y, b.y) >= top) {
            return !reverse
        }
    }
    return selected
}

private fun DrawScope.drawBelt(
    view: BlueprintView,
    images: BeltImages,
    editor: BeltEditorState,
    stroke: BeltStroke,
    path: List<BeltCell>,
    tint: ColorFilter,
    preview: BlueprintFocus?,
) {
    val first = editor.sockets.getValue(stroke.start)
    val last = stroke.end?.let(editor.sockets::getValue)
    val reverse = if (first.flexible) last != null && !last.flexible && last.output else !first.output
    val invalid = preview != null && (editor.placementBlocked || last != null && editor.wireError != null)
    for (i in 1..path.lastIndex) {
        val from = path[i - 1]
        val to = path[i]
        val delta = to - from
        val horizontal = delta.x != 0
        if (horizontal && from.y !in view.rows || !horizontal && from.x !in view.columns) continue
        val axis = if (horizontal) view.columns else view.rows
        val origin = if (horizontal) from.x else from.y
        val distance = if (horizontal) delta.x else delta.y
        val direction = distance.compareTo(0)
        val boundA = (axis.first - origin) * direction
        val boundB = (axis.last - origin) * direction
        val begin = max(1, min(boundA, boundB))
        val end = min(abs(distance), max(boundA, boundB))
        for (step in begin..end) {
            val atCorner = step == abs(distance)
            if (atCorner && i == path.lastIndex && last != null) continue
            val here = if (horizontal) BeltCell(from.x + step * direction, from.y) else BeltCell(from.x, from.y + step * direction)
            val before = delta.heading()
            val after = if (atCorner && i < path.lastIndex) (path[i + 1] - to).heading() else before
            val incoming = if (reverse) (after + 2) % 4 else before
            val outgoing = if (reverse) (before + 2) % 4 else after
            // 原图基准流向分别是西到东、东到北、北到东。
            val turn = (outgoing - incoming + 4) % 4
            val image = when (turn) {
                1 -> images.clockwise
                3 -> images.counterclockwise
                else -> images.straight
            }
            val turns = if (turn == 1) outgoing + 1 else outgoing
            val bounds = square(view.position(here), view.cell)
            drawSprite(image, bounds, turns + view.camera.turns, tint)
            if (preview != null) drawBeltPreview(bounds, preview, invalid)
        }
    }
}

private class BlueprintFocus(val scanline: Brush, val overlay: Brush, val phase: Float, val cell: Float)

private fun DrawScope.drawBeltPreview(bounds: Rect, focus: BlueprintFocus, invalid: Boolean) {
    translate(bounds.left + focus.phase, bounds.top) {
        drawRect(
            focus.scanline, Offset(-focus.phase, 0f), bounds.size,
            colorFilter = if (invalid) beltInvalidTint else null,
        )
    }
    val border = if (invalid) Color(0xffff3b30) else Color.White
    drawRect(border, bounds.topLeft, bounds.size, alpha = .5f, style = Stroke(1.dp.toPx()))
}

private fun DrawScope.borderWidth(cell: Float) = (cell / 8).coerceIn(1.dp.toPx(), 4.dp.toPx())

private fun DrawScope.drawFocus(bounds: Rect, focus: BlueprintFocus, single: Boolean, group: Boolean, invalid: Boolean) {
    if (group) {
        drawRect(focus.overlay, bounds.topLeft, bounds.size)
    } else if (single) {
        translate(left = focus.phase) {
            drawRect(
                focus.scanline, bounds.topLeft - Offset(focus.phase, 0f), bounds.size,
                colorFilter = scanlineTint,
            )
        }
        drawRect(selectionColor, bounds.topLeft, bounds.size, style = Stroke(borderWidth(focus.cell)))
    }
    if (invalid) {
        val width = borderWidth(focus.cell) * 1.35f
        val inset = bounds.deflate(width / 2)
        drawRect(Color(0xffff3b30), inset.topLeft, inset.size, alpha = .95f, style = Stroke(width))
    }
}

private fun DrawScope.drawPorts(view: BlueprintView, images: PortImages, editor: BeltEditorState, hoverStart: BeltSocket?) {
    val targetId = editor.preview?.id ?: editor.selected?.device?.id
    if (targetId == null && !editor.wiring) return
    val first = hoverStart ?: editor.stroke?.let { editor.sockets.getValue(it.start) }
    val crosses = mutableMapOf<BeltCell, BeltSocket>()
    val available = mutableSetOf<BeltCell>()
    for (socket in editor.sockets.values) {
        if (!editor.wiring && socket.port.moduleId != targetId) continue
        if (socket.port == first?.port || socket.port == editor.stroke?.end) continue
        val tile = socket.outside
        if (tile.x !in view.columns || tile.y !in view.rows) continue
        val blocked = editor.wiring && !socket.flexible && when {
            first == null -> !socket.output
            first.flexible -> false
            else -> first.output == socket.output
        }
        if (blocked && !editor.mouse) {
            crosses[tile] = socket
            continue
        }
        val output = if (socket.flexible && editor.wiring) first == null else socket.output
        val image = when {
            blocked -> images.cross
            output -> images.output
            else -> images.input
        }
        if (!editor.mouse) available.add(tile)
        drawSprite(
            image, square(view.position(tile), view.cell),
            socket.outward.heading() + 1 + view.camera.turns, if (blocked) crossTint else portTint,
        )
    }
    // 触屏纹理占满整格，同一格里的可用箭头优先于叉号。
    for ((tile, socket) in crosses) {
        if (tile !in available) {
            drawSprite(images.cross, square(view.position(tile), view.cell), socket.outward.heading() + 1 + view.camera.turns, crossTint)
        }
    }
}

private fun DrawScope.drawHover(view: BlueprintView, editor: BeltEditorState, tile: BeltCell) {
    val device = editor.deviceAt(tile)
    if (device == null && !editor.wiring && editor.paths.none { it.distanceTo(tile.point) == 0f }) return
    val center = view.position(tile)
    if (editor.wiring) {
        val cursor = square(center, view.cell * 2 / 3)
        drawRect(Color(0xffcc8800), cursor.topLeft, cursor.size, alpha = .5f)
    }
    val bounds = (device?.let(view::bounds) ?: square(center, view.cell)).deflate(2.dp.toPx())
    val arm = view.cell / 4
    val color = Color(0xffffc830).copy(alpha = .92f)
    fun corner(at: Offset, x: Float, y: Float) {
        drawLine(color, at, at + Offset(x, 0f), 3.dp.toPx())
        drawLine(color, at, at + Offset(0f, y), 3.dp.toPx())
    }
    corner(bounds.topLeft, arm, arm)
    corner(bounds.topRight, -arm, arm)
    corner(bounds.bottomLeft, arm, -arm)
    corner(bounds.bottomRight, -arm, -arm)
}

private fun DrawScope.drawPressIndicator(position: Offset, progress: Float) {
    val center = position - Offset(20.dp.toPx(), 20.dp.toPx())
    val ring = square(center, 32.dp.toPx())
    val line = Stroke(3.dp.toPx(), cap = StrokeCap.Round)
    drawCircle(touchAccent, 16.dp.toPx(), center, alpha = .18f, style = line)
    drawArc(touchAccent, -90f, progress * 360f, false, ring.topLeft, ring.size, style = line)
    drawCircle(Color.White, 6.dp.toPx(), center, alpha = .96f)
    drawCircle(touchAccent, 5.5.dp.toPx(), center, alpha = .34f, style = Stroke(1.dp.toPx()))
}

private fun DrawScope.drawMarquee(
    view: BlueprintView,
    start: BeltCell,
    end: BeltCell,
    frame: Long,
    measurer: TextMeasurer,
) {
    val a = view.position(start)
    val b = view.position(end)
    val box = Rect(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y)).inflate(view.cell / 2)
    val width = borderWidth(view.cell) * 1.5f
    val alpha = .18f + .10f * sin((frame % 1500) * 2 * PI / 1500).toFloat()
    val glow = listOf(Color.Black.copy(alpha = alpha), Color.Transparent)
    val horizontal = min(box.height / 2, width * 5)
    val vertical = min(box.width / 2, width * 5)
    drawRect(Brush.verticalGradient(glow, box.top, box.top + horizontal), box.topLeft, box.size)
    drawRect(Brush.verticalGradient(glow, box.bottom, box.bottom - horizontal), box.topLeft, box.size)
    drawRect(Brush.horizontalGradient(glow, box.left, box.left + vertical), box.topLeft, box.size)
    drawRect(Brush.horizontalGradient(glow, box.right, box.right - vertical), box.topLeft, box.size)
    drawRect(Color.Black, box.topLeft, box.size, style = Stroke(width))
    val label = measurer.measure(
        "${abs(start.x - end.x) + 1}x${abs(start.y - end.y) + 1}格",
        TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold),
    )
    val margin = 8.dp.toPx()
    val at = Offset(
        min(box.right - label.size.width, size.width - margin - label.size.width).coerceAtLeast(margin),
        min(box.bottom + 4.dp.toPx(), size.height - margin - label.size.height).coerceAtLeast(margin),
    )
    drawText(label, Color(0xcc101419), at, drawStyle = Stroke(3.dp.toPx()))
    drawText(label, Color.White, at)
}
