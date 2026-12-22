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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.bszapp.wifitoolbox.contract.world.WorldBeltType
import io.github.bszapp.wifitoolbox.contract.world.WorldBeltEdge
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import io.github.bszapp.wifitoolbox.ui.world.modules.WorldModuleEditorPresentation
import io.github.bszapp.wifitoolbox.ui.world.modules.worldModuleUis
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

private val gridColor = Color(0xff5c6773)
private val selectionColor = Color(0xffffa500)
private val portTint = ColorFilter.tint(Color(0xff334155))
private val scanlineTint = ColorFilter.tint(Color(0xff666666))
// 原版物流精灵逐通道乘色，保留蓝图带面的纹理和透明度。
private val beltTint = ColorFilter.tint(Color(0xffd9822b), BlendMode.Modulate)
private val beltFocusTint = ColorFilter.tint(Color(0xff8795a8), BlendMode.Modulate)
private val beltGroupTint = ColorFilter.tint(Color(0xff399ee6), BlendMode.Modulate)
private val beltInvalidTint = ColorFilter.tint(Color.Red, BlendMode.Modulate)
private val touchAccent = Color(0xff1f7fb3)

private class DeviceImages(val body: ImageBitmap, val avatar: ImageBitmap?)
private class BeltImages(val straight: ImageBitmap, val turn: ImageBitmap)
private class PortImages(val input: ImageBitmap, val output: ImageBitmap)

@Composable
internal fun WorldBeltCanvas(
    editor: BeltEditorState,
    world: WorldSnapshot,
    enabled: Boolean,
    shortcuts: Map<PlannerShortcut, String>,
    numericKinds: List<io.github.bszapp.wifitoolbox.contract.world.ModuleKind>,
    showDeviceNames: Boolean,
    showDeviceIcons: Boolean,
) {
    val spriteNames by remember(editor) {
        derivedStateOf {
            buildSet {
                editor.devices.mapTo(this) { plannerSprite(it.kind) }
                editor.previewJunctions.values.filterNotNull().mapTo(this, ::plannerSprite)
            }.toList()
        }
    }
    val devices = spriteNames.associateWith { sprite ->
        key(sprite) {
            DeviceImages(
                rememberPlannerImage("blueprint-view/sprites/$sprite.webp"),
                if (showDeviceIcons && !sprite.startsWith("item_log_")) {
                    rememberPlannerImage("3d-top-view/avatar/$sprite.webp")
                } else {
                    null
                },
            )
        }
    }
    val belts = BeltImages(
        rememberPlannerImage("blueprint-view/sprites/belt_straight_1x1.webp"),
        rememberPlannerImage("blueprint-view/sprites/belt_turn_cw_1x1.webp"),
    )
    val suffix = if (editor.mouse) "" else "-mobile"
    val ports = PortImages(
        rememberPlannerImage("textures/solid-port-chevron-input$suffix.webp"),
        rememberPlannerImage("textures/solid-port-chevron-output$suffix.webp"),
    )
    val scanline = rememberPlannerImage("textures/scanline-45deg-50opacity.webp")
    val overlay = rememberPlannerImage("textures/blueprint-overlay-tile.webp")
    val scanBrush = remember(scanline) { ShaderBrush(ImageShader(scanline, TileMode.Repeated, TileMode.Repeated)) }
    val overlayBrush = remember(overlay) { ShaderBrush(ImageShader(overlay, TileMode.Repeated, TileMode.Repeated)) }
    val measurer = rememberTextMeasurer()
    val modulePresentations = remember(world) {
        world.modules.associate { module ->
            module.id to worldModuleUis[module.kind]?.EditorPresentation(module)
        }
    }
    val hoverStart by remember(editor) {
        derivedStateOf {
            if (editor.mouse && editor.wiring && editor.stroke == null) {
                editor.hover?.let { editor.sockets[it] }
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
        Modifier.fillMaxSize().clipToBounds().beltInput(editor, enabled, shortcuts, numericKinds).semantics {
            contentDescription = "传送带画布，${editor.draft.devices.size}台设备，${editor.draft.belts.size}节传送带"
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
        for (cell in editor.beltCells) {
            val moving = cell in editor.previewBeltCells
            val tint = when {
                moving || cell in editor.selectedBelts -> beltGroupTint
                editor.selected?.cell == cell -> beltFocusTint
                else -> beltTint
            }
            drawBeltCell(
                view, belts, cell, editor.beltTypeAt(cell), tint,
                if (moving) focus else null, editor.beltPreviewInvalid(cell),
            )
        }
        for ((cell, kind) in editor.previewJunctions) {
            val junctionImage = devices[plannerSprite(kind)]
            junctionImage?.let { image ->
                val bounds = square(view.position(cell), view.cell)
                drawSprite(image.body, bounds, view.camera.turns)
                drawFocus(bounds, focus, single = false, group = true, invalid = editor.wireError != null)
            }
        }
        hoverStart?.let { start ->
            val bounds = square(view.position(start.outside), view.cell)
            drawSprite(belts.straight, bounds, start.outward.heading() + view.camera.turns, beltFocusTint)
            drawBeltPreview(bounds, focus, invalid = false)
        }
        for (device in editor.devices) {
            if (editor.mouse && device.id < 0 && editor.hoverCell == null) continue
            val bounds = view.bounds(device)
            if (!bounds.overlaps(view.viewport)) continue
            val image = devices[plannerSprite(device.kind)] ?: continue
            val fixedRotation = device.kind?.let { worldModuleContract(it).map.fixedRotation } == true
            drawSprite(image.body, bounds, (if (fixedRotation) 0 else device.turns) + view.camera.turns)
            val preview = editor.preview?.id == device.id
            val groupPreview = device.id in previewIds
            val endpoint = hoverStart?.port?.moduleId == device.id || editor.stroke?.start?.portOrNull?.moduleId == device.id ||
                editor.stroke?.end?.portOrNull?.moduleId == device.id
            drawFocus(
                bounds, focus,
                single = preview || endpoint || editor.selected?.device?.id == device.id,
                group = groupPreview || device.id in editor.selection,
                invalid = (preview || groupPreview) && editor.placementInvalid,
            )
            val presentation = when {
                device.isCore -> WorldModuleEditorPresentation(device.name, null)
                device.id < 0 -> device.kind?.let { worldModuleUis[it]?.EditorPreviewPresentation(device.name) }
                else -> modulePresentations[device.id]
            }
            presentation?.let {
                drawDeviceLabels(bounds, view.cell, it, image.avatar, showDeviceNames, measurer)
            }
        }
        drawPorts(view, ports, editor, hoverStart, measurer)
        if (editor.mouse && editor.stroke == null && !editor.previewActive && editor.selected == null && !editor.hasSelection) {
            editor.hoverCell?.let { drawHover(view, editor, it) }
        }
        editor.marquee?.let { (a, b) -> drawMarquee(view, a.beltCell(), b.beltCell(), frame, measurer) }
        editor.pressing?.let { drawPressIndicator(view.position(it), pressProgress) }
    }
}

private fun DrawScope.drawDeviceLabels(
    bounds: Rect,
    cell: Float,
    presentation: WorldModuleEditorPresentation,
    avatar: ImageBitmap?,
    showName: Boolean,
    measurer: TextMeasurer,
) {
    val nameLayout = presentation.name?.takeIf { showName }?.let { name ->
        measurer.measure(
            text = name,
            style = TextStyle(
                color = Color(0xff111111),
                fontSize = (cell / 2f).toSp(),
                lineHeight = (cell * .58f).toSp(),
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
            ),
            softWrap = true,
            constraints = Constraints(maxWidth = max(cell * 1.5f, bounds.width * .88f).roundToInt()),
        )
    }
    val iconSize = if (avatar == null) 0f else cell * 14f / 16f
    val gap = if (avatar != null && nameLayout != null) cell * 2f / 16f else 0f
    val inline = avatar != null && nameLayout != null &&
        iconSize + gap + nameLayout.size.width <= bounds.width
    if (inline) {
        val width = iconSize + gap + nameLayout.size.width
        val left = bounds.center.x - width / 2f
        drawSprite(avatar, square(Offset(left + iconSize / 2f, bounds.center.y), iconSize))
        drawText(
            nameLayout,
            topLeft = Offset(
                left + iconSize + gap,
                bounds.center.y - nameLayout.size.height / 2f,
            ),
        )
    } else {
        val nameHeight = nameLayout?.size?.height?.toFloat() ?: 0f
        val height = iconSize + gap + nameHeight
        val top = bounds.center.y - height / 2f
        avatar?.let { drawSprite(it, square(Offset(bounds.center.x, top + iconSize / 2f), iconSize)) }
        nameLayout?.let {
            drawText(
                it,
                topLeft = Offset(
                    bounds.center.x - it.size.width / 2f,
                    top + iconSize + gap,
                ),
            )
        }
    }
    val caption = presentation.caption ?: return
    val statusLayout = measurer.measure(
        text = caption,
        style = TextStyle(
            color = presentation.captionColor,
            fontSize = (cell * 7f / 16f).toSp(),
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        ),
        maxLines = 1,
    )
    drawText(
        statusLayout,
        topLeft = Offset(
            bounds.center.x - statusLayout.size.width / 2f,
            bounds.bottom - statusLayout.size.height - cell * .12f,
        ),
    )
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

private fun DrawScope.drawBeltCell(
    view: BlueprintView,
    images: BeltImages,
    cell: BeltCell,
    type: WorldBeltType,
    tint: ColorFilter,
    preview: BlueprintFocus?,
    invalid: Boolean,
) {
    val bounds = square(view.position(cell), view.cell)
    val north = WorldBeltEdge.NORTH.mask
    val east = WorldBeltEdge.EAST.mask
    val south = WorldBeltEdge.SOUTH.mask
    val west = WorldBeltEdge.WEST.mask
    when (type.connections) {
        east or west -> drawSprite(images.straight, bounds, view.camera.turns, tint)
        north or south -> drawSprite(images.straight, bounds, 1 + view.camera.turns, tint)
        north or east -> drawSprite(images.turn, bounds, view.camera.turns, tint)
        east or south -> drawSprite(images.turn, bounds, 1 + view.camera.turns, tint)
        south or west -> drawSprite(images.turn, bounds, 2 + view.camera.turns, tint)
        west or north -> drawSprite(images.turn, bounds, 3 + view.camera.turns, tint)
    }
    if (preview != null) drawBeltPreview(bounds, preview, invalid)
}

private fun WorldBeltEdge.heading() = when (this) {
    WorldBeltEdge.EAST -> 0
    WorldBeltEdge.SOUTH -> 1
    WorldBeltEdge.WEST -> 2
    WorldBeltEdge.NORTH -> 3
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

private fun DrawScope.drawPorts(view: BlueprintView, images: PortImages, editor: BeltEditorState, hoverStart: BeltSocket?, measurer: TextMeasurer) {
    val targetId = editor.preview?.id ?: editor.selected?.device?.id
    if (targetId == null && !editor.wiring) return
    val first = hoverStart ?: editor.stroke?.start?.portOrNull?.let { editor.sockets.getValue(it) }
    val junctionIds = editor.devices.filterTo(hashSetOf(), BeltDevice::junction).mapTo(hashSetOf(), BeltDevice::id)
    for (socket in editor.sockets.values) {
        if (!editor.wiring && socket.port.moduleId != targetId) continue
        if (socket.port == first?.port || socket.port == editor.stroke?.end?.portOrNull) continue
        val tile = socket.outside
        if (tile.x !in view.columns || tile.y !in view.rows) continue
        val image = when {
            socket.port.moduleId in junctionIds && editor.stroke == null -> images.output
            socket.port.moduleId in junctionIds -> images.input
            socket.output -> images.output
            else -> images.input
        }
        drawSprite(
            image, square(view.position(tile), view.cell),
            socket.outward.heading() + 1 + view.camera.turns, portTint,
        )
        socket.label?.let { label ->
            val layout = measurer.measure(label, TextStyle(
                color = Color(0xff111111), fontSize = (view.cell * .55f).toSp(),
                fontWeight = FontWeight.Bold,
            ))
            val at = view.position(socket.cell)
            drawText(layout, topLeft = at - Offset(layout.size.width / 2f, layout.size.height / 2f))
        }
    }
}

private fun DrawScope.drawHover(view: BlueprintView, editor: BeltEditorState, tile: BeltCell) {
    val device = editor.deviceAt(tile)
    if (device == null && !editor.wiring && tile !in editor.draft.belts) return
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
