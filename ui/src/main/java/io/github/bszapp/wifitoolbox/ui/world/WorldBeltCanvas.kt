package io.github.bszapp.wifitoolbox.ui.world

import android.os.Parcelable
import android.view.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.parcelize.Parcelize
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.pow

internal fun Offset.turn(quarters: Int) = when (quarters and 3) {
    1 -> Offset(-y, x)
    2 -> Offset(-x, -y)
    3 -> Offset(y, -x)
    else -> this
}

internal fun Modifier.beltInput(editor: BeltEditorState, enabled: Boolean): Modifier {
    if (!enabled) return this
    return composed {
        val focus = remember { FocusRequester() }
        var rotating by remember(editor) { mutableStateOf(false) }
        LaunchedEffect(editor) { focus.requestFocus() }
        LaunchedEffect(rotating) {
            if (rotating) {
                delay(2000L)
                editor.camera = editor.camera.copy(turns = 0)
                rotating = false
            }
        }
        focusRequester(focus)
            .onFocusChanged { if (!it.isFocused) rotating = false }
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                val rotationReleased = key.keyCode == KeyEvent.KEYCODE_R ||
                    key.keyCode == KeyEvent.KEYCODE_CTRL_LEFT || key.keyCode == KeyEvent.KEYCODE_CTRL_RIGHT
                when {
                    key.action == KeyEvent.ACTION_UP && rotating && rotationReleased -> {
                        rotating = false
                        if (!key.isCanceled) editor.camera = editor.camera.copy(turns = (editor.camera.turns + 1) and 3)
                        true
                    }
                    key.action == KeyEvent.ACTION_DOWN -> editor.shortcut(key) { rotating = true }
                    else -> false
                }
            }
            .focusable()
            .pointerInput(editor, focus) {
                try {
                    awaitPointerEventScope { handleBeltInput(editor, focus) }
                } finally {
                    editor.pressing = null
                    editor.hover = null
                    editor.hoverCell = null
                }
            }
    }
}

private fun BeltEditorState.shortcut(key: KeyEvent, holdRotation: () -> Unit): Boolean {
    // 当前工具的旋转和布带快捷键允许附加修饰键，连续放置时也能使用。
    if (key.repeatCount > 0) return exactShortcut(key, holdRotation)
    when {
        key.keyCode == KeyEvent.KEYCODE_R && (previewCenter != null || wiring) -> rotate()
        key.keyCode == KeyEvent.KEYCODE_E && previewCenter == null && !selecting -> startWiring()
        key.keyCode == KeyEvent.KEYCODE_F && previewCenter != null -> removeSelection()
        else -> return exactShortcut(key, holdRotation)
    }
    mouse = true
    return true
}

private fun BeltEditorState.exactShortcut(key: KeyEvent, holdRotation: () -> Unit): Boolean {
    if (key.isAltPressed || key.isMetaPressed || key.isShiftPressed) return false
    if (key.isCtrlPressed) {
        if (key.repeatCount > 0) return false
        when (key.keyCode) {
            KeyEvent.KEYCODE_Z -> undo()
            KeyEvent.KEYCODE_Y -> redo()
            KeyEvent.KEYCODE_R -> holdRotation()
            KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_C -> {
                if (!selecting) return false
                copySelection(cut = key.keyCode == KeyEvent.KEYCODE_X)
            }
            KeyEvent.KEYCODE_V -> paste()
            else -> return false
        }
    } else {
        val pan = when (key.keyCode) {
            KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_DPAD_UP -> Offset(0f, -1f)
            KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_DPAD_DOWN -> Offset(0f, 1f)
            KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_DPAD_LEFT -> Offset(-1f, 0f)
            KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_DPAD_RIGHT -> Offset(1f, 0f)
            else -> Offset.Zero
        }
        if (pan != Offset.Zero) {
            camera = camera.centered(camera.center + pan.turn(-camera.turns))
            return true
        }
        if (key.repeatCount > 0) return false
        when (key.keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> resetTools()
            KeyEvent.KEYCODE_P -> openPanel(PlannerPanel.Placement)
            KeyEvent.KEYCODE_L -> openPanel(PlannerPanel.Blueprint)
            KeyEvent.KEYCODE_H -> openPanel(PlannerPanel.History)
            KeyEvent.KEYCODE_K -> openPanel(PlannerPanel.Base)
            KeyEvent.KEYCODE_X -> toggleMarquee()
            KeyEvent.KEYCODE_M -> if (previewCenter == null && !wiring) moveSelection() else return false
            KeyEvent.KEYCODE_F -> removeSelection()
            else -> return false
        }
    }
    mouse = true
    return true
}

@Parcelize
internal data class BeltCamera(
    val x: Float = 0f,
    val y: Float = 0f,
    val zoom: Float = 1f,
    val turns: Int = 0,
) : Parcelable {
    val center get() = Offset(x, y)
    fun centered(at: Offset) = copy(x = at.x, y = at.y)
    fun grid(relativePixel: Offset, unit: Float) = center + relativePixel.turn(-turns) / (unit * zoom)

    fun transform(pivot: Offset, pan: Offset, unit: Float, scale: Float = 1f, rotate: Int = 0): BeltCamera {
        val anchor = grid(pivot, unit)
        val next = copy(zoom = (zoom * scale).coerceIn(.35f, 3.4f), turns = (turns + rotate) and 3)
        return next.centered(anchor - (pivot + pan).turn(-next.turns) / (unit * next.zoom))
    }
}

private enum class BeltDrag { Pending, Pan, Device, Marquee, LeavingDevice, Wire, Transform, Ignore }

private fun AwaitPointerEventScope.centered(pixel: Offset) = pixel - Offset(size.width / 2f, size.height / 2f)

private fun BeltEditorState.mouseMove(point: Offset) {
    val hit = if (wiring && stroke == null) startSocket(point) else socketAt(point, .55f)
    hoverCell = point.beltCell()
    hover = hit?.port
    when {
        previewCenter != null -> movePreview(point.beltCell())
        stroke != null -> route(point, hit, addCorner = false, freehand = false)
    }
}

private suspend fun AwaitPointerEventScope.handleBeltInput(editor: BeltEditorState, focus: FocusRequester) {
    val unit = 16.dp.toPx()
    var wheel = 0f
    while (true) {
        val event = awaitPointerEvent()
        val pointer = event.changes.firstOrNull() ?: continue
        if (event.type == PointerEventType.Exit) {
            editor.hoverCell = null
            editor.hover = null
            continue
        }
        if (event.type == PointerEventType.Scroll) {
            val delta = pointer.scrollDelta.y
            if (delta == 0f) continue
            if (delta * wheel < 0f) wheel = 0f
            wheel += delta
            if (abs(wheel) >= 1f) {
                val scale = 2f.pow(-wheel.coerceIn(-2f, 2f) / 4f)
                editor.camera = editor.camera.transform(centered(pointer.position), Offset.Zero, unit, scale)
                keepPreviewVisible(editor, unit)
                wheel = 0f
            }
            pointer.consume()
            continue
        }
        if (!pointer.pressed && !pointer.previousPressed && pointer.type == PointerType.Mouse) {
            editor.mouse = true
            editor.mouseMove(editor.camera.grid(centered(pointer.position), unit))
            continue
        }
        if (!pointer.pressed || pointer.previousPressed || pointer.isConsumed) continue
        pointer.consume()
        focus.requestFocus()
        editor.mouse = pointer.type == PointerType.Mouse
        if (!editor.mouse) {
            editor.hoverCell = null
            editor.hover = null
        }
        trackBeltGesture(editor, event, pointer, unit)
    }
}

private fun BeltCamera.transformFingers(event: PointerEvent, viewCenter: Offset, unit: Float): BeltCamera {
    val fingers = event.changes.filter { it.pressed }
    val first = fingers[0]
    val second = fingers[1]
    if (!first.previousPressed || !second.previousPressed) return this
    val before = second.previousPosition - first.previousPosition
    val after = second.position - first.position
    val oldDistance = before.getDistance()
    val distance = after.getDistance()
    val scale = if (oldDistance > 0f && distance > 0f && abs(distance - oldDistance) >= 2f) {
        distance / oldDistance
    } else 1f
    val angle = atan2(before.x * after.y - before.y * after.x, before.x * after.x + before.y * after.y)
    val turn = when {
        angle >= Math.PI / 12 -> 1
        angle <= -Math.PI / 12 -> -1
        else -> 0
    }
    val oldCenter = (first.previousPosition + second.previousPosition) / 2f
    val center = (first.position + second.position) / 2f
    val delta = center - oldCenter
    val pan = if (delta.getDistance() >= 2f) delta else Offset.Zero
    return transform(oldCenter - viewCenter, pan, unit, scale, turn)
}

private fun BeltEditorState.previewBounds(): Rect? {
    val devices = previewGroup.ifEmpty { listOfNotNull(preview) }
    if (devices.isEmpty()) return null
    return Rect(
        left = devices.minOf { it.center.x - it.radiusX } - .5f,
        top = devices.minOf { it.center.y - it.radiusY } - .5f,
        right = devices.maxOf { it.center.x + it.radiusX } + .5f,
        bottom = devices.maxOf { it.center.y + it.radiusY } + .5f,
    )
}

private fun BeltEditorState.previewContains(point: Offset): Boolean {
    val bounds = previewBounds() ?: return false
    val nearest = Offset(point.x.coerceIn(bounds.left, bounds.right), point.y.coerceIn(bounds.top, bounds.bottom))
    // 预览边缘向外扩展16dp，恰好等于未缩放时的一格。
    return (point - nearest).getDistance() * camera.zoom <= 1f
}

private fun AwaitPointerEventScope.keepPreviewVisible(editor: BeltEditorState, unit: Float) {
    val center = editor.previewCenter ?: return
    val bounds = editor.previewBounds() ?: return
    val camera = editor.camera
    val span = Offset(size.width.toFloat(), size.height.toFloat()).turn(-camera.turns) / (unit * camera.zoom)
    val dx = previewShift(bounds.left, bounds.right, camera.x, abs(span.x))
    val dy = previewShift(bounds.top, bounds.bottom, camera.y, abs(span.y))
    if (dx != 0 || dy != 0) editor.movePreview(center + BeltCell(dx, dy))
}

// 视口四边各留一格，预览至少有一格落在剩余区域内。
private fun previewShift(start: Float, end: Float, center: Float, span: Float): Int {
    val visible = minOf(1f, span)
    val inset = minOf(1f, (span - visible) / 2f)
    val minEnd = center - span / 2f + inset + visible
    val maxStart = center + span / 2f - inset - visible
    return when {
        end < minEnd -> ceil(minEnd - end - 1e-6f).toInt()
        start > maxStart -> -ceil(start - maxStart - 1e-6f).toInt()
        else -> 0
    }
}

private fun BeltEditorState.startSocket(point: Offset): BeltSocket? {
    val cell = point.beltCell()
    val device = deviceAt(cell)
    if (device != null) return device.nearestOutput(cell)
    return sockets.values.firstOrNull { (it.output || it.flexible) && it.outside == cell }
}

private fun BeltEditorState.exitDevice(source: BeltSocket, start: Offset, point: Offset): Boolean {
    val device = deviceAt(source.cell) ?: return false
    val cell = point.beltCell()
    if (device.contains(cell)) return false
    val outlet = if (start.beltCell() == source.outside) source else device.nearestOutput(cell) ?: return false
    startWire(outlet)
    return true
}

private fun BeltEditorState.finishTap(point: Offset, mouse: Boolean, ctrl: Boolean, shift: Boolean) {
    if (!mouse && (previewCenter != null || stroke != null)) return
    val radius = if (mouse) .55f else .75f
    val hit = if (wiring && stroke == null) {
        startSocket(point)
    } else socketAt(point, radius)
    tap(point, hit, mouse, ctrl || shift, copyMoving = ctrl)
}

private fun BeltEditorState.beginDrag(
    start: Offset,
    point: Offset,
    mouse: Boolean,
    right: Boolean,
    middle: Boolean,
    held: Boolean,
    source: BeltSocket?,
): BeltDrag {
    if (middle) return BeltDrag.Pan
    if (previewCenter != null) {
        if (right) return BeltDrag.Ignore
        return if (mouse || previewContains(start)) BeltDrag.Device else BeltDrag.Pan
    }
    if (wiring) {
        if (right) return BeltDrag.Ignore
        if (mouse) return BeltDrag.Pan
        if (stroke != null) return if (cursor == start.beltCell()) BeltDrag.Wire else BeltDrag.Pan
        if (source != null) return BeltDrag.LeavingDevice
        return if (branchFrom(start.beltCell(), point.beltCell())) BeltDrag.Wire else BeltDrag.Pan
    }
    if (!mouse && !held) return BeltDrag.Pan
    if (mouse && !right && beginMoveAt(start)) {
        return if (previewCenter != null) BeltDrag.Device else BeltDrag.Ignore
    }
    if (!selecting) return if (right) BeltDrag.Ignore else BeltDrag.Pan
    if (right) reverse = !reverse
    val anchor = if (mouse) start else point
    marquee = anchor.beltCell().point to point.beltCell().point
    return BeltDrag.Marquee
}

private suspend fun AwaitPointerEventScope.trackBeltGesture(
    editor: BeltEditorState,
    initial: PointerEvent,
    down: PointerInputChange,
    unit: Float,
) {
    val mouse = down.type == PointerType.Mouse
    val right = initial.buttons.isSecondaryPressed
    val middle = initial.buttons.isTertiaryPressed
    val start = editor.camera.grid(centered(down.position), unit)
    val source = if (!mouse && editor.wiring && editor.stroke == null) editor.startSocket(start) else null
    val mayHold = !right && !middle && !editor.wiring && editor.previewCenter == null &&
        (editor.selecting || editor.deviceAt(start.beltCell()) != null || editor.paths.any { it.distanceTo(start) <= .35f })
    val previousReverse = editor.reverse
    var drag = BeltDrag.Pending
    var anchor = BeltCell(0, 0)
    var lastPixel = down.position
    var elapsed = 0L
    var indicator = false
    var held = false
    try {
        while (true) {
            val event = if (mayHold && !held && drag == BeltDrag.Pending) {
                val deadline = if (indicator) 500L else 200L
                withTimeoutOrNull((deadline - elapsed).coerceAtLeast(1L)) { awaitPointerEvent() }
            } else awaitPointerEvent()
            if (event == null) {
                val at = editor.camera.grid(centered(lastPixel), unit)
                if (!indicator) {
                    indicator = true
                    elapsed = 200L
                    editor.pressing = at.beltCell()
                    continue
                }
                editor.pressing = null
                held = true
                if ((mouse || !editor.selecting) && editor.beginMoveAt(at)) {
                    val center = editor.previewCenter
                    drag = if (center == null) BeltDrag.Ignore else BeltDrag.Device
                    if (center != null && !mouse) anchor = start.beltCell() - center
                }
                continue
            }
            val pointer = event.changes.firstOrNull { it.id == down.id }
            val fingers = event.changes.count { it.pressed }
            event.changes.forEach { it.consume() }
            if (event.type == PointerEventType.Exit) {
                editor.hover = null
                editor.hoverCell = null
            }
            if (fingers > 1) {
                editor.pressing = null
                if (drag == BeltDrag.Marquee) {
                    editor.applyMarquee()
                    editor.marquee = null
                }
                drag = BeltDrag.Transform
                editor.camera = editor.camera.transformFingers(event, Offset(size.width / 2f, size.height / 2f), unit)
                keepPreviewVisible(editor, unit)
                continue
            }
            if (fingers == 0) {
                when (drag) {
                    BeltDrag.Marquee -> editor.applyMarquee()
                    BeltDrag.Pending -> when {
                        right -> editor.cancel()
                        !middle && !held && pointer != null -> {
                            val point = editor.camera.grid(centered(pointer.position), unit)
                            editor.finishTap(point, mouse, event.keyboardModifiers.isCtrlPressed, event.keyboardModifiers.isShiftPressed)
                        }
                        else -> Unit
                    }
                    else -> Unit
                }
                break
            }
            if (pointer == null || drag == BeltDrag.Transform || drag == BeltDrag.Ignore) continue
            val point = editor.camera.grid(centered(pointer.position), unit)
            if (mouse) {
                val inCanvas = pointer.position.x >= 0f && pointer.position.x < size.width &&
                    pointer.position.y >= 0f && pointer.position.y < size.height
                editor.hoverCell = if (inCanvas && event.type != PointerEventType.Exit) point.beltCell() else null
                editor.hover = null
            }
            if (drag == BeltDrag.Pending) {
                elapsed = pointer.uptimeMillis - down.uptimeMillis
                val distance = (pointer.position - down.position).getDistance()
                val pending = if (mouse) distance < 8f else distance <= 8f
                if (pending && !held) {
                    if (indicator) editor.pressing = point.beltCell()
                    lastPixel = pointer.position
                    continue
                }
                if (held && pointer.position == lastPixel) continue
                editor.pressing = null
                drag = editor.beginDrag(start, point, mouse, right, middle, held, source)
                if (!mouse && drag == BeltDrag.Device) {
                    anchor = start.beltCell() - checkNotNull(editor.previewCenter)
                }
                lastPixel = down.position
            }
            if (drag == BeltDrag.LeavingDevice && source != null && editor.exitDevice(source, start, point)) {
                drag = BeltDrag.Wire
            }
            when (drag) {
                BeltDrag.Device -> editor.movePreview(point.beltCell() - anchor)
                BeltDrag.Marquee -> editor.marquee?.let { editor.marquee = it.first to point.beltCell().point }
                BeltDrag.Wire -> editor.route(point, editor.socketAt(point, .75f), addCorner = true, freehand = true)
                BeltDrag.Pan -> {
                    editor.camera = editor.camera.transform(Offset.Zero, pointer.position - lastPixel, unit)
                    keepPreviewVisible(editor, unit)
                }
                else -> Unit
            }
            lastPixel = pointer.position
        }
    } finally {
        editor.pressing = null
        editor.marquee = null
        if (right && editor.selecting) editor.reverse = previousReverse
    }
}
