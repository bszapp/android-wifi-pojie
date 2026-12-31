package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.warehouseKinds
import io.github.bszapp.wifitoolbox.ui.world.modules.worldModuleUis
import kotlin.math.*

@Composable
internal fun WorldBeltCanvas(
    editor: BeltEditorState,
    world: WorldSnapshot,
    view: PlannerScene3D,
    enabled: Boolean,
    shortcuts: Map<PlannerShortcut, String>,
    numericKinds: List<ModuleKind>,
    showDeviceNames: Boolean,
    showDeviceIcons: Boolean,
) {
    val p = plannerPaint()
    val signals = remember(world) { PlannerSignals(world) }
    val measurer = rememberTextMeasurer(cacheSize = 64)
    val presentations = remember(world.modules) {
        world.modules.associate { it.id to (worldModuleUis[it.kind]?.EditorPresentation(it) to it.status) }
    }
    val hoverStart by remember(editor) {
        derivedStateOf {
            if (editor.mouse && editor.wiring && editor.stroke == null) editor.hover?.let { editor.sockets[it] } else null
        }
    }
    val previewIds by remember(editor) {
        derivedStateOf { editor.previewGroup.mapTo(mutableSetOf()) { it.id } }
    }
    val running = !world.paused && view.camera.oblique && (world.modules.any { it.status == ModuleStatus.WORKING } ||
        world.connections.any { it.flows.signal() == Signal.Supplied })
    var angle by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(running) {
        if (running) {
            var last = withFrameMillis { it }
            while (true) {
                val time = withFrameMillis { it }
                if (time - last >= 32L) {
                    angle = (angle + (time - last).coerceAtMost(90L) * .0021f) % (2f * PI.toFloat())
                    last = time
                }
            }
        }
    }
    var pressProgress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(editor.pressing) {
        pressProgress = 0f
        if (editor.pressing != null) {
            val start = withFrameMillis { it }
            while (pressProgress < 1f) {
                pressProgress = withFrameMillis { ((it - start) / 300f).coerceAtMost(1f) }
            }
        }
    }
    val extra by remember(editor, view) {
        derivedStateOf {
            editor.previewJunctions.mapNotNull { (cell, kind) -> kind?.let { BeltDevice(-1L, it, cell) } }
        }
    }
    val devices by remember(editor, view) {
        derivedStateOf {
            (editor.devices + extra).filter { it.box.right >= view.columns.first &&
                it.box.left <= view.columns.last && it.box.bottom >= view.rows.first &&
                it.box.top <= view.rows.last }
        }
    }
    val tracks by remember(editor, view) {
        derivedStateOf {
            editor.beltCells.filter { it.x in view.columns && it.y in view.rows }
        }
    }
    val pipes by remember(editor, view, signals) {
        derivedStateOf {
            val visible = editor.pipeCells.filterKeys { it.x in view.columns && it.y in view.rows }
            val preview = editor.pipePreview
            val route = if (editor.pipeHit) editor.selectedRoute else emptySet()
            val focus = editor.selected?.cell.takeIf { editor.pipeHit }
            val invalid = preview.isNotEmpty() && (editor.wireError != null || editor.placementInvalid)
            fun style(tile: BeltCell) = when {
                tile in preview && invalid -> -1
                tile in route || tile in editor.selectedPipes || tile in preview -> 1
                else -> 0
            }
            val used = mutableSetOf<BeltCell>()
            visible.mapNotNull { (tile, type) ->
                if (!used.add(tile)) return@mapNotNull null
                val state = signals.byPipe[tile] ?: Signal.Idle
                val mark = style(tile)
                fun extend(step: BeltCell): BeltCell {
                    var edge = tile
                    while (true) {
                        val next = edge + step
                        if (visible[next] != type || (signals.byPipe[next] ?: Signal.Idle) != state ||
                            style(next) != mark || !used.add(next)) return edge
                        edge = next
                    }
                }
                val step = if (type.connects(1, 0)) BeltCell(1, 0) else BeltCell(0, 1)
                val start = if (type.straight) extend(BeltCell(0, 0) - step) else tile
                val end = if (type.straight) extend(step) else tile
                PipeRun(start, end, type, state, mark,
                    focus?.takeIf { it.x in start.x..end.x && it.y in start.y..end.y })
            }
        }
    }
    val layers by remember(editor, view, signals) {
        derivedStateOf {
            if (view.modelAlpha == 0f) emptyList() else view.layers(devices, tracks, pipes)
        }
    }
    val ordered by remember(editor, view) {
        derivedStateOf {
            if (view.modelAlpha == 0f) devices else layers.mapNotNull { it.device }
        }
    }
    // 名称底边固定在模型顶部中心的投影点，状态只向上叠放。
    val density = LocalDensity.current
    val signAlpha = if (showDeviceNames) {
        view.modelAlpha * ((view.camera.zoom * 100f - 70f) / 20f).coerceIn(0f, 1f)
    } else 0f
    val hidePreview = editor.mouse && editor.hoverCell == null
    val signs = if (signAlpha <= 0f) emptyList() else remember(view, ordered, presentations, hidePreview, density, measurer, p) {
        val font = with(density) { (view.camera.zoom * 8.8f).coerceIn(13f, 18f).dp.toPx() }
        val style = TextStyle(fontSize = with(density) { font.toSp() }, fontWeight = FontWeight.SemiBold)
        fun text(value: String, color: Color) = measurer.measure(value, style.copy(color = color),
            softWrap = false, maxLines = 1)
        ordered.mapNotNull { device ->
            if (device.isCore || device.singleCell || (hidePreview && device.id < 0)) return@mapNotNull null
            val record = presentations[device.id]
            val name = text(record?.first?.name?.takeIf { it.isNotBlank() } ?: device.name, p.ink)
            val state = if (device.kind in warehouseKinds) null else when (record?.second) {
                ModuleStatus.IDLE -> text("空闲", p.muted)
                ModuleStatus.BLOCKED -> text("堵塞", p.accent)
                ModuleStatus.ERROR -> text("异常", p.error)
                else -> null
            }
            DeviceSign(view.vertex(view.bounds(device).center, device.modelTop + .1f), name, state, font)
        }
    }
    Canvas(
        Modifier.fillMaxSize().clipToBounds().beltInput(editor, enabled, view, shortcuts, numericKinds).semantics {
            contentDescription = "传送带画布，${editor.draft.devices.size}台设备，${editor.draft.belts.size}节传送带"
        },
    ) {
        with(view) { floorGrid(p) }
        val models = if (view.modelAlpha > 0f) PlannerModels(this, view, p, signals, measurer, angle) else null
        val focusWidth = (view.cell * .054f).coerceIn(1.3.dp.toPx(), 3.dp.toPx())
        val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 3.dp.toPx()))
        fun mark(rect: Rect, invalid: Boolean = false, preview: Boolean = false) {
            val tint = if (invalid) p.error else p.accent
            val box = rect.deflate(focusWidth / 2)
            drawRect(tint, box.topLeft, box.size, alpha = if (invalid) .23f else .10f)
            drawRect(tint, box.topLeft, box.size, style = Stroke(focusWidth, pathEffect = if (preview) dash else null))
        }
        val overlay = if (view.modelAlpha < 1f) view.topLayer() else null
        fun layer(alpha: Float, draw: () -> Unit) {
            if (alpha <= 0f) return
            if (alpha >= 1f) return draw()
            val canvas = drawContext.canvas
            canvas.saveLayer(view.viewport, Paint().also { it.alpha = alpha })
            try { draw() } finally { canvas.restore() }
        }
        fun highlight(tile: BeltCell) = with(view) {
            val at = position(tile)
            val moving = tile in editor.previewBeltCells
            if (!editor.pipeHit && tile in editor.selectedRoute) {
                val box = square(at, cell)
                drawRect(p.accent, box.topLeft, box.size, alpha = .24f)
            }
            if (moving || tile in editor.selectedBelts || !editor.pipeHit && editor.selected?.cell == tile) {
                mark(square(at, cell), editor.beltPreviewInvalid(tile), moving)
            }
            if (!editor.pipeHit && tile == editor.selected?.cell && !moving) {
                drawCircle(p.paper, cell * .22f, at, style = Stroke(focusWidth * 2.4f))
                drawCircle(p.accent, cell * .22f, at, style = Stroke(focusWidth * 1.35f))
            }
        }
        fun drawModels() {
            if (models == null) return
            for (device in ordered) {
                if (editor.mouse && device !in extra && device.id < 0 && editor.hoverCell == null) continue
                models.shadow(device)
            }
            for (item in layers) {
                val run = item.pipe
                if (run != null) {
                    models.networkPipe(run.start, run.end, run.type, run.signal, run.tint(p), run.focus)
                    continue
                }
                val device = item.device
                if (device == null) {
                    val tile = item.tile
                    val state = if (tile in editor.previewBeltCells) Signal.Idle else signals.byCell[tile] ?: Signal.Idle
                    models.belt(tile, editor.beltTypeAt(tile).rotated(view.basisTurns), state)
                    if (!editor.pipeHit && tile in editor.selectedRoute || tile in editor.selectedBelts ||
                        tile in editor.previewBeltCells || !editor.pipeHit && tile == editor.selected?.cell) {
                        with(view) { plane(railHeight) { highlight(tile) } }
                    }
                    continue
                }
                if (editor.mouse && device !in extra && device.id < 0 && editor.hoverCell == null) continue
                val record = presentations[device.id]
                val hints = editor.selected?.device?.id == device.id || device.id in editor.selection ||
                    editor.preview?.id == device.id || device.id in previewIds || editor.wiring
                models.module(device, device.displayState(editor, record?.second), hints)
            }
        }
        layer(view.modelAlpha) { drawModels() }
        with(view) {
            val visible = tracks
            if (overlay != null) layer(1f - modelAlpha) {
                plane(railHeight) {
                    for (tile in visible) {
                        val signal = if (tile in editor.previewBeltCells) Signal.Idle else signals.byCell[tile] ?: Signal.Idle
                        drawTrack(position(tile), cell, editor.beltTypeAt(tile).rotated(basisTurns), signal, p)
                        highlight(tile)
                    }
                }
            }
        }
        with(view) { plane(railHeight) {
            hoverStart?.takeUnless { it.pipe }?.let { start ->
                val cell = start.outside
                if (cell !in editor.beltCells && editor.deviceAt(cell) == null) {
                    val edge = checkNotNull(start.cell.edgeTo(cell)).rotated(view.basisTurns)
                    drawTrack(view.position(cell), view.cell, WorldBeltType(edge, edge.opposite()), Signal.Idle, p)
                    mark(square(view.position(cell), view.cell), preview = true)
                }
            }
        } }
        for (device in ordered) {
            val auto = device in extra
            if (editor.mouse && !auto && device.id < 0 && editor.hoverCell == null) continue
            val bounds = view.bounds(device)
            if (view.axisAligned && !bounds.overlaps(view.viewport)) continue
            val preview = editor.preview?.id == device.id || device.id in previewIds
            val selected = editor.selected?.device?.id == device.id || device.id in editor.selection
            val endpoint = hoverStart?.port?.moduleId == device.id ||
                editor.stroke?.start?.portOrNull?.moduleId == device.id || editor.stroke?.end?.portOrNull?.moduleId == device.id
            val record = presentations[device.id]
            val detail = record?.first ?: device.kind?.let { worldModuleUis[it]?.EditorPreviewPresentation(device.name) }
            with(view) {
                if (overlay != null) layer(1f - modelAlpha) {
                    with(overlay) {
                        plane(device.deck) {
                            drawMapDevice(device, overlay.bounds(device).center, cell, basisTurns, p, signals, measurer,
                                (detail?.name ?: device.name).takeIf { showDeviceNames }, detail?.caption, device.displayState(editor, record?.second),
                                showDeviceIcons, preview || selected || editor.wiring)
                        }
                    }
                }
                if (preview || auto || selected || endpoint) {
                    plane(device.deck) { mark(bounds, if (auto) editor.wireError != null else preview && editor.placementInvalid, preview || auto) }
                    if (selected) editor.activeSocket?.let { socket ->
                        plane(device.deck) { mark(square(position(socket.cell), cell * .91f)) }
                    }
                }
            }
        }
        if (pipes.isNotEmpty() && overlay != null) with(overlay) {
            layer(1f - view.modelAlpha) {
                plane(pipeHeight) {
                    for (run in pipes) drawNetworkPipe(position(run.start), position(run.end), cell,
                        run.type.rotated(basisTurns), run.signal, p, run.tint(p), run.focus?.let(::position))
                }
            }
        }
        if (view.modelAlpha < 1f) layer(1f - view.modelAlpha) {
            for (device in ordered) {
                val status = presentations[device.id]?.second ?: continue
                if (device.kind in warehouseKinds || device.singleCell || device.kind?.id == "controlValve" || device.id in previewIds || device.id == editor.preview?.id) continue
                val badge = view.badge(device) - Offset(0f, 7.dp.toPx())
                if (status != ModuleStatus.WORKING && view.cell > 17.dp.toPx()) drawStatusBadge(badge, status, p)
            }
        }
        if (editor.mouse && editor.stroke == null && !editor.previewActive && editor.selected == null && !editor.hasSelection) {
            editor.hoverCell?.let { tile ->
                val device = editor.deviceAt(tile)
                if (device != null || editor.wiring || tile in editor.draft.belts) {
                    with(view) { plane(device?.deck ?: railHeight) {
                        mark(device?.let(view::bounds) ?: square(position(tile), cell), preview = true)
                    } }
                }
            }
        }
        if (signs.isNotEmpty()) layer(signAlpha) { drawSigns(signs, p) }
        editor.marquee?.let { (first, last) ->
            val start = first.beltCell()
            val end = last.beltCell()
            val a = view.position(start)
            val b = view.position(end)
            val rect = Rect(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y)).inflate(view.cell / 2)
            with(view) { plane(railHeight) { mark(rect, preview = true) } }
            val label = measurer.measure("${abs(start.x - end.x) + 1}x${abs(start.y - end.y) + 1}格",
                TextStyle(color = p.ink, fontSize = 12.sp, fontWeight = FontWeight.Bold))
            val padding = 4.dp.toPx()
            val endPoint = view.anchor(end, railHeight)
            val at = Offset(min(endPoint.x, size.width - label.size.width - padding).coerceAtLeast(padding),
                min(endPoint.y + padding, size.height - label.size.height - padding).coerceAtLeast(padding))
            val pad = Offset(padding, padding)
            drawRect(p.paper, at - pad, Size(label.size.width + 2 * padding, label.size.height + 2 * padding))
            drawText(label, topLeft = at)
        }
        editor.pressing?.let { drawPressIndicator(view.anchor(it, editor.deviceAt(it)?.deck ?: railHeight), pressProgress, p) }
    }
}

private class DeviceSign(
    val bottom: Offset,
    val name: TextLayoutResult,
    val status: TextLayoutResult?,
    val font: Float,
) {
    val row = max(font * 1.54f, name.size.height + font * .24f)
    val gap = font * .16f
}

private fun DrawScope.drawSigns(signs: List<DeviceSign>, p: PlannerPaint) {
    for (sign in signs) {
        fun plate(text: TextLayoutResult, bottom: Float) {
            val w = text.size.width + sign.font * 1.04f
            val h = sign.row
            val at = Offset(sign.bottom.x - w / 2, bottom - h)
            val r = CornerRadius(h * .42f)
            drawRoundRect(p.ink, at + Offset(0f, 1.5.dp.toPx()), Size(w, h), r, alpha = .10f)
            drawRoundRect(p.paper, at, Size(w, h), r, alpha = .97f)
            drawRoundRect(p.line, at, Size(w, h), r, style = Stroke(1.dp.toPx()))
            drawText(text, topLeft = at + Offset((w - text.size.width) / 2, (h - text.size.height) / 2))
        }
        plate(sign.name, sign.bottom.y)
        sign.status?.let { plate(it, sign.bottom.y - sign.row - sign.gap) }
    }
}

private fun DrawScope.drawPressIndicator(position: Offset, progress: Float, p: PlannerPaint) {
    val center = position - Offset(20.dp.toPx(), 20.dp.toPx())
    val ring = square(center, 32.dp.toPx())
    val line = Stroke(3.dp.toPx(), cap = StrokeCap.Round)
    drawCircle(p.accent, 16.dp.toPx(), center, alpha = .18f, style = line)
    drawArc(p.accent, -90f, progress * 360f, false, ring.topLeft, ring.size, style = line)
    drawCircle(p.paper, 6.dp.toPx(), center, alpha = .96f)
    drawCircle(p.accent, 5.5.dp.toPx(), center, alpha = .34f, style = Stroke(1.dp.toPx()))
}

private fun DrawScope.drawStatusBadge(at: Offset, status: ModuleStatus, p: PlannerPaint) {
    val r = 8.dp.toPx()
    val tint = when (status) {
        ModuleStatus.ERROR -> p.error
        ModuleStatus.BLOCKED -> p.accent
        else -> p.muted
    }
    drawCircle(p.ink, r * 1.11f, at + Offset(0f, r * .15f), alpha = .14f)
    drawCircle(p.paper, r, at)
    drawCircle(tint, r, at, style = Stroke(r * .115f))
    fun bar(x: Float, y: Float, w: Float, h: Float) = drawLine(tint,
        at + Offset(x, y) * r, at + Offset(w, h) * r, r * .225f, StrokeCap.Round)
    when (status) {
        ModuleStatus.BLOCKED -> { bar(-.48f, 0f, .48f, 0f); bar(-.48f, -.34f, -.48f, .34f); bar(.48f, -.34f, .48f, .34f) }
        ModuleStatus.ERROR -> { bar(0f, -.52f, 0f, .06f); drawCircle(tint, r * .13f, at + Offset(0f, r * .45f)) }
        ModuleStatus.IDLE -> { bar(-.21f, -.33f, -.21f, .33f); bar(.21f, -.33f, .21f, .33f) }
        else -> Unit
    }
}

private fun BeltDevice.displayState(editor: BeltEditorState, status: ModuleStatus?) =
    if (kind !in warehouseKinds) status else if (id in editor.activeWarehouse) ModuleStatus.WORKING else ModuleStatus.IDLE

private data class PipeRun(val start: BeltCell, val end: BeltCell, val type: WorldBeltType,
    val signal: Signal, val mark: Int, val focus: BeltCell?) {
    fun tint(p: PlannerPaint) = when (mark) { 1 -> p.accent; -1 -> p.error; else -> null }
}

private class SceneItem(val tile: BeltCell, val device: BeltDevice?, val floor: Rect, val screen: Rect,
    val pipe: PipeRun?, val low: Float, val high: Float) {
    val behind = mutableListOf<SceneItem>()
    var visited = false
}

// 屏幕上相交的物件才需要决定顺序。沿分隔两块占地的边判断相机在哪一侧，
// 避免大设备的中心比带格更远，但近侧外壳应挡住带格时发生顺序颠倒。
private fun PlannerScene3D.layers(devices: List<BeltDevice>, tracks: Collection<BeltCell>, pipes: List<PipeRun>): List<SceneItem> {
    val items = ArrayList<SceneItem>(devices.size + tracks.size)
    fun add(tile: BeltCell, device: BeltDevice?, pipe: PipeRun? = null) {
        val floor = when {
            device != null -> bounds(device)
            pipe != null -> Rect(position(tile), position(pipe.end)).inflate(cell / 2)
            else -> square(position(tile), cell)
        }
        val low = if (pipe != null || device?.pipeHub == true) pipeHeight - .21f else 0f
        val z = device?.modelTop ?: if (pipe != null) pipeHeight + .17f else railHeight + .048f
        val corners = listOf(floor.topLeft, floor.topRight, floor.bottomLeft, floor.bottomRight)
        val points = corners.map { vertex(it, low) } + corners.map { vertex(it, z) }
        val screen = Rect(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
        if (screen.overlaps(viewport)) items.add(SceneItem(tile,device,floor,screen,pipe,low,z))
    }
    devices.forEach { add(it.center, it) }
    tracks.forEach { add(it, null) }
    pipes.forEach { add(it.start, null, it) }
    items.sortBy { it.screen.top }
    val x = Offset(1f,0f)
    val y = Offset(0f,1f)
    fun nearer(a: Rect, b: Rect): Boolean {
        val dx = when {
            a.left >= b.right - .01f -> facing(a.centerLeft, x)
            b.left >= a.right - .01f -> facing(a.centerRight, -x)
            else -> Float.POSITIVE_INFINITY
        }
        val dy = when {
            a.top >= b.bottom - .01f -> facing(a.topCenter, y)
            b.top >= a.bottom - .01f -> facing(a.bottomCenter, -y)
            else -> Float.POSITIVE_INFINITY
        }
        return min(dx,dy) > 0f && (dx.isFinite() || dy.isFinite())
    }
    for (i in items.indices) {
        val a = items[i]
        for (j in i+1 until items.size) {
            val b = items[j]
            if (b.screen.top >= a.screen.bottom) break
            if (!a.screen.overlaps(b.screen)) continue
            if (a.low >= b.high) a.behind.add(b)
            else if (b.low >= a.high) b.behind.add(a)
            else if (nearer(a.floor,b.floor)) a.behind.add(b)
            else if (nearer(b.floor,a.floor)) b.behind.add(a)
        }
    }
    val ordered = ArrayList<SceneItem>(items.size)
    fun place(item: SceneItem) {
        if (item.visited) return
        item.visited = true
        for (other in item.behind) place(other)
        ordered.add(item)
    }
    items.forEach(::place)
    return ordered
}
