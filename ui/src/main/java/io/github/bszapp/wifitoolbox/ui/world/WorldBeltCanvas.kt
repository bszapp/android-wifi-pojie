package io.github.bszapp.wifitoolbox.ui.world

import android.os.Parcelable
import android.view.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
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
import kotlinx.coroutines.delay
import kotlinx.parcelize.Parcelize
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt

internal fun Offset.turn(quarters: Int) = when (quarters and 3) {
    1 -> Offset(-y, x)
    2 -> Offset(-x, -y)
    3 -> Offset(y, -x)
    else -> this
}

internal val LocalBeltFocusAllowed = compositionLocalOf { true }

internal fun Modifier.beltInput(
    editor: BeltEditorState,
    enabled: Boolean,
    view: PlannerScene3D,
    shortcuts: Map<PlannerShortcut, String>,
    numericKinds: List<io.github.bszapp.wifitoolbox.contract.world.ModuleKind>,
): Modifier {
    if (!enabled) return this
    return composed {
        val current by rememberUpdatedState(view)
        val focus = remember { FocusRequester() }
        val focusAllowed = LocalBeltFocusAllowed.current
        var rotating by remember(editor) { mutableStateOf(false) }
        var panActions by remember(editor) { mutableStateOf(emptySet<PlannerShortcut>()) }
        LaunchedEffect(editor, focusAllowed) {
            if (focusAllowed) focus.requestFocus()
        }
        LaunchedEffect(rotating) {
            if (rotating) {
                delay(2000L)
                editor.yawTarget = (editor.camera.yaw / 360f).roundToInt() * 360f
                rotating = false
            }
        }
        LaunchedEffect(panActions) {
            if (panActions.isEmpty()) return@LaunchedEffect
            val started = withFrameNanos { it }
            var previous = started
            while (panActions.isNotEmpty()) {
                val frame = withFrameNanos { it }
                val seconds = (frame - previous) / 1_000_000_000f
                val held = (frame - started) / 1_000_000_000f
                val speed = (8f + held * 18f).coerceAtMost(32f)
                val x = (if (PlannerShortcut.PanRight in panActions) 1f else 0f) -
                    (if (PlannerShortcut.PanLeft in panActions) 1f else 0f)
                val y = (if (PlannerShortcut.PanDown in panActions) 1f else 0f) -
                    (if (PlannerShortcut.PanUp in panActions) 1f else 0f)
                val direction = Offset(x, y)
                if (direction != Offset.Zero) {
                    val normalized = direction / direction.getDistance().coerceAtLeast(1f)
                    val at = current.activeArea.center
                    val mapDirection = current.grid(at + normalized * current.cell) - current.camera.center
                    editor.camera = editor.camera.centered(editor.camera.center + mapDirection * speed * seconds)
                }
                previous = frame
            }
        }
        focusRequester(focus)
            .focusProperties { canFocus = focusAllowed }
            .onFocusChanged {
                if (!it.isFocused) {
                    rotating = false
                    panActions = emptySet()
                }
            }
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                val panAction = shortcuts.panAction(key)
                val rotationKey = shortcuts.getValue(PlannerShortcut.RotateViewport).substringAfterLast('+').toIntOrNull()
                val rotationReleased = key.keyCode == rotationKey ||
                    key.keyCode == KeyEvent.KEYCODE_CTRL_LEFT || key.keyCode == KeyEvent.KEYCODE_CTRL_RIGHT
                when {
                    key.action == KeyEvent.ACTION_UP && panAction != null -> {
                        panActions = panActions - panAction
                        true
                    }
                    key.action == KeyEvent.ACTION_UP && rotating && rotationReleased -> {
                        rotating = false
                        if (!key.isCanceled) editor.turnLeft()
                        true
                    }
                    key.action == KeyEvent.ACTION_DOWN && panAction != null -> {
                        panActions = panActions + panAction
                        true
                    }
                    key.action == KeyEvent.ACTION_DOWN -> editor.shortcut(key, shortcuts, numericKinds) { rotating = true }
                    else -> false
                }
            }
            .focusable()
            .pointerInput(editor, focus, view.activeArea, numericKinds) {
                try {
                    awaitPointerEventScope { handleBeltInput(editor, focus) { current } }
                } finally {
                    editor.pressing = null
                    editor.hover = null
                    editor.hoverCell = null
                }
            }
    }
}

private fun Map<PlannerShortcut, String>.panAction(key: KeyEvent): PlannerShortcut? {
    if (key.isCtrlPressed || key.isAltPressed || key.isMetaPressed || key.isShiftPressed) return null
    val configured = listOf(
        PlannerShortcut.PanUp, PlannerShortcut.PanDown, PlannerShortcut.PanLeft, PlannerShortcut.PanRight,
    ).firstOrNull { matches(it, key) }
    if (configured != null) return configured
    return when (key.keyCode) {
        KeyEvent.KEYCODE_DPAD_UP -> PlannerShortcut.PanUp
        KeyEvent.KEYCODE_DPAD_DOWN -> PlannerShortcut.PanDown
        KeyEvent.KEYCODE_DPAD_LEFT -> PlannerShortcut.PanLeft
        KeyEvent.KEYCODE_DPAD_RIGHT -> PlannerShortcut.PanRight
        else -> null
    }
}

private fun BeltEditorState.shortcut(
    key: KeyEvent,
    shortcuts: Map<PlannerShortcut, String>,
    numericKinds: List<io.github.bszapp.wifitoolbox.contract.world.ModuleKind>,
    holdRotation: () -> Unit,
): Boolean {
    // 当前工具的旋转和布带快捷键允许附加修饰键，连续放置时也能使用。
    if (key.repeatCount > 0 || readOnly) return false
    when {
        shortcuts.matches(PlannerShortcut.Rotate, key) && (previewCenter != null || wiring) -> rotate()
        shortcuts.matches(PlannerShortcut.Wire, key) && previewCenter == null && !selecting -> startWiring()
        shortcuts.matches(PlannerShortcut.Delete, key) && previewCenter != null -> removeSelection()
        else -> return exactShortcut(key, shortcuts, numericKinds, holdRotation)
    }
    mouse = true
    return true
}

private fun BeltEditorState.exactShortcut(
    key: KeyEvent,
    shortcuts: Map<PlannerShortcut, String>,
    numericKinds: List<io.github.bszapp.wifitoolbox.contract.world.ModuleKind>,
    holdRotation: () -> Unit,
): Boolean {
    when {
        shortcuts.matches(PlannerShortcut.Undo, key) -> undo()
        shortcuts.matches(PlannerShortcut.Redo, key) -> redo()
        shortcuts.matches(PlannerShortcut.RotateViewport, key) -> holdRotation()
        shortcuts.matches(PlannerShortcut.Copy, key) -> if (canDuplicate) copySelection() else return false
        shortcuts.matches(PlannerShortcut.Cut, key) -> if (canDuplicate) moveSelection() else return false
        key.isCtrlPressed || key.isAltPressed || key.isMetaPressed || key.isShiftPressed -> return false
        key.keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
            val digit = key.keyCode - KeyEvent.KEYCODE_0
            val index = if (digit == 0) 9 else digit - 1
            val kind = numericKinds.getOrNull(index) ?: return false
            build(kind)
        }
        key.keyCode == KeyEvent.KEYCODE_ESCAPE -> resetTools()
        shortcuts.matches(PlannerShortcut.Placement, key) -> resetTools()
        shortcuts.matches(PlannerShortcut.Blueprint, key) -> openMenu(PlannerMenu.Blueprint)
        shortcuts.matches(PlannerShortcut.History, key) -> openMenu(PlannerMenu.History)
        shortcuts.matches(PlannerShortcut.Base, key) -> locateCore()
        shortcuts.matches(PlannerShortcut.Marquee, key) -> toggleMarquee()
        shortcuts.matches(PlannerShortcut.Move, key) -> if (previewCenter == null && !wiring) moveSelection() else return false
        shortcuts.matches(PlannerShortcut.Delete, key) -> removeSelection()
        else -> return false
    }
    mouse = true
    return true
}

@Parcelize
internal data class BeltCamera(
    val x: Float = 0f,
    val y: Float = 0f,
    val zoom: Float = 1f,
    val yaw: Float = 0f,
    val oblique: Boolean = false,
    val pitch: Float = 42f,
) : Parcelable {
    val center get() = Offset(x, y)
    val alignedYaw get() = (yaw / 90f).roundToInt() * 90f
    fun centered(at: Offset) = copy(x = at.x, y = at.y)
}

private enum class BeltDrag { Pending, Pan, Device, Marquee, LeavingDevice, Wire, Transform, Ignore }

private fun BeltEditorState.mouseMove(point: Offset) {
    val hit = if (wiring && stroke == null) startSocket(point) else socketAt(point, .55f)
    hoverCell = point.beltCell()
    hover = hit?.port
    when {
        previewCenter != null -> movePreview(point.beltCell())
        stroke != null -> route(point, hit, addCorner = false, freehand = false)
    }
}

private suspend fun AwaitPointerEventScope.handleBeltInput(editor: BeltEditorState, focus: FocusRequester, current: () -> PlannerScene3D) {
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
                editor.camera = current().transform(editor.camera, pointer.position, Offset.Zero, scale)
                keepPreviewVisible(editor, current())
                wheel = 0f
            }
            pointer.consume()
            continue
        }
        if (!pointer.pressed && !pointer.previousPressed && pointer.type == PointerType.Mouse) {
            editor.mouse = true
            editor.mouseMove(editor.pickMapPoint(pointer.position, current()))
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
        trackBeltGesture(editor, event, pointer, current)
    }
}

private fun BeltCamera.transformFingers(event: PointerEvent, view: PlannerScene3D, density: Float): BeltCamera {
    val fingers = event.changes.filter { it.pressed }
    val first = fingers[0]
    val second = fingers[1]
    if (!first.previousPressed || !second.previousPressed) return this
    val before = second.previousPosition - first.previousPosition
    val after = second.position - first.position
    val oldDistance = before.getDistance()
    val distance = after.getDistance()
    val scale = if (oldDistance > 0f && distance > 0f) {
        distance / oldDistance
    } else 1f
    val angle = if (minOf(oldDistance, distance) < 4f * density) 0f else
        atan2(before.x * after.y - before.y * after.x, before.x * after.x + before.y * after.y) * 180f / Math.PI.toFloat()
    val oldCenter = (first.previousPosition + second.previousPosition) / 2f
    val pan = (first.position + second.position) / 2f - oldCenter
    val tilt = if (oblique) -pan.y * .20f / density else 0f
    return view.transform(this, oldCenter, pan, scale, angle, tilt)
}

private fun BeltEditorState.previewBounds(): Rect? {
    val devices = previewGroup.ifEmpty { listOfNotNull(preview) }
    val belts = previewBeltCells
    if (devices.isEmpty() && belts.isEmpty()) return null
    return Rect(
        left = minOf(
            devices.minOfOrNull { it.box.left }?.toFloat() ?: Float.POSITIVE_INFINITY,
            belts.minOfOrNull { it.x }?.toFloat() ?: Float.POSITIVE_INFINITY,
        ) - .5f,
        top = minOf(
            devices.minOfOrNull { it.box.top }?.toFloat() ?: Float.POSITIVE_INFINITY,
            belts.minOfOrNull { it.y }?.toFloat() ?: Float.POSITIVE_INFINITY,
        ) - .5f,
        right = maxOf(
            devices.maxOfOrNull { it.box.right }?.toFloat() ?: Float.NEGATIVE_INFINITY,
            belts.maxOfOrNull { it.x }?.toFloat() ?: Float.NEGATIVE_INFINITY,
        ) + .5f,
        bottom = maxOf(
            devices.maxOfOrNull { it.box.bottom }?.toFloat() ?: Float.NEGATIVE_INFINITY,
            belts.maxOfOrNull { it.y }?.toFloat() ?: Float.NEGATIVE_INFINITY,
        ) + .5f,
    )
}

private fun BeltEditorState.previewContains(point: Offset): Boolean {
    val bounds = previewBounds() ?: return false
    val nearest = Offset(point.x.coerceIn(bounds.left, bounds.right), point.y.coerceIn(bounds.top, bounds.bottom))
    // 预览边缘向外扩展一个未缩放的格子。
    return (point - nearest).getDistance() * camera.zoom <= 1f
}

private fun keepPreviewVisible(editor: BeltEditorState, view: PlannerScene3D) {
    val center = editor.previewCenter ?: return
    val bounds = editor.previewBounds() ?: return
    val area = view.activeArea
    val camera = editor.camera
    val corners = listOf(area.topLeft, area.topRight, area.bottomLeft, area.bottomRight).map {
        camera.center + (view.grid(it, editor.preview?.deck ?: railHeight) - view.camera.center) * (view.camera.zoom / camera.zoom)
    }
    val left = corners.minOf { it.x }
    val right = corners.maxOf { it.x }
    val top = corners.minOf { it.y }
    val bottom = corners.maxOf { it.y }
    val dx = previewShift(bounds.left, bounds.right, (left + right) * .5f, right - left)
    val dy = previewShift(bounds.top, bounds.bottom, (top + bottom) * .5f, bottom - top)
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
    if (device != null) return device.nearestSocket(cell)?.takeIf { it.pipe == piping }
    return sockets.values.firstOrNull { it.pipe == piping && it.outside == cell }
}

private fun BeltEditorState.exitDevice(source: BeltSocket, start: Offset, point: Offset): Boolean {
    val device = deviceAt(source.cell) ?: return false
    val cell = point.beltCell()
    if (device.contains(cell)) return false
    val outlet = if (start.beltCell() == source.outside) source else device.nearestSocket(cell) ?: return false
    if (outlet.pipe != piping) return false
    startWire(outlet)
    return true
}

private fun BeltEditorState.finishTap(point: Offset, mouse: Boolean, ctrl: Boolean, shift: Boolean) {
    if (readOnly) {
        val cell = point.beltCell()
        val device = deviceAt(cell)
        select(when {
            cell in draft.pipes -> BeltHit(cell = cell, pipe = true)
            device != null -> BeltHit(device = device)
            cell in draft.belts -> BeltHit(cell = cell)
            else -> null
        })
        return
    }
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
    if (middle || readOnly) return BeltDrag.Pan
    if (previewCenter != null) {
        if (right) return BeltDrag.Ignore
        return if (mouse || previewContains(start)) BeltDrag.Device else BeltDrag.Pan
    }
    if (wiring) {
        if (right) return BeltDrag.Ignore
        if (mouse) return BeltDrag.Pan
        if (stroke != null) return if (cursor == start.beltCell()) BeltDrag.Wire else BeltDrag.Pan
        if (source != null) return BeltDrag.LeavingDevice
        return if (startWireAt(start.beltCell())) BeltDrag.Wire else BeltDrag.Pan
    }
    if (!mouse && !held) return BeltDrag.Pan
    // 触摸移动设备只从长按计时器进入，滑过任何格都不启动拖拽。
    if (mouse && !right && beginMoveAt(start, usePivot = false)) {
        return if (previewCenter != null) BeltDrag.Device else BeltDrag.Ignore
    }
    if (!selecting) return if (right) BeltDrag.Ignore else BeltDrag.Pan
    if (right) reverse = !reverse
    marquee = start.beltCell().point to point.beltCell().point
    return BeltDrag.Marquee
}

private suspend fun AwaitPointerEventScope.trackBeltGesture(
    editor: BeltEditorState,
    initial: PointerEvent,
    down: PointerInputChange,
    current: () -> PlannerScene3D,
) {
    val mouse = down.type == PointerType.Mouse
    val right = initial.buttons.isSecondaryPressed
    val middle = initial.buttons.isTertiaryPressed
    val start = editor.pickMapPoint(down.position, current())
    val startCell = start.beltCell()
    var panHeight = editor.deviceAt(startCell)?.deck ?: if (startCell in editor.beltCells) railHeight else 0f
    val source = if (!mouse && editor.wiring && editor.stroke == null) editor.startSocket(start) else null
    val mayHold = !editor.readOnly && !right && !middle && !editor.wiring && editor.previewCenter == null
    val previousReverse = editor.reverse
    var drag = BeltDrag.Pending
    var anchor = BeltCell(0, 0)
    var activeId = down.id
    var twisting = false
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
                if (!indicator) {
                    indicator = true
                    elapsed = 200L
                    editor.pressing = startCell
                    continue
                }
                editor.pressing = null
                held = true
                if (editor.beginMoveAt(start, usePivot = !mouse)) {
                    val center = editor.previewCenter
                    drag = if (center == null) BeltDrag.Ignore else BeltDrag.Device
                    if (center != null && !mouse) anchor = start.beltCell() - center
                } else if (editor.selecting) {
                    if (editor.deviceAt(startCell) == null && startCell !in editor.draft.belts && startCell !in editor.draft.pipes) {
                        editor.marquee = startCell.point to startCell.point
                        drag = BeltDrag.Marquee
                    } else {
                        drag = BeltDrag.Ignore
                    }
                }
                continue
            }
            val pointer = event.changes.firstOrNull { it.id == activeId }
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
                twisting = true
                editor.yawTarget = null
                drag = BeltDrag.Transform
                editor.camera = editor.camera.transformFingers(event, current(), density)
                keepPreviewVisible(editor, current())
                continue
            }
            if (fingers == 0) {
                when (drag) {
                    BeltDrag.Marquee -> {
                        if (pointer != null) editor.marquee?.let {
                            editor.marquee = it.first to current().grid(pointer.position, railHeight).beltCell().point
                        }
                        editor.applyMarquee()
                    }
                    BeltDrag.Pending -> when {
                        right -> editor.cancel()
                        !middle && !held && pointer != null -> {
                            val point = editor.pickMapPoint(pointer.position, current())
                            editor.finishTap(point, mouse, event.keyboardModifiers.isCtrlPressed, event.keyboardModifiers.isShiftPressed)
                        }
                        else -> Unit
                    }
                    else -> Unit
                }
                break
            }
            // 双指松开任一指后立即交给另一指，不重算点击，也不沿用旧的拖动起点。
            if (drag == BeltDrag.Transform) {
                val remaining = event.changes.first { it.pressed }
                activeId = remaining.id
                lastPixel = remaining.position
                panHeight = 0f
                drag = BeltDrag.Pan
                continue
            }
            if (pointer == null || drag == BeltDrag.Ignore) continue
            if (!mouse && drag == BeltDrag.Pending && !held && mayHold &&
                (pointer.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                editor.pressing = null
                drag = BeltDrag.Pan
                lastPixel = down.position
            }
            if (drag == BeltDrag.Pan && !mouse) {
                editor.camera = current().transform(editor.camera, lastPixel, pointer.position - lastPixel, height = panHeight)
                lastPixel = pointer.position
                keepPreviewVisible(editor, current())
                continue
            }
            // 框选始终与选框绘制使用同一平面，越过高设备时不切换到顶盖。
            val point = if (drag == BeltDrag.Marquee) current().grid(pointer.position, railHeight)
                else editor.pickMapPoint(pointer.position, current())
            if (mouse) {
                val inCanvas = pointer.position.x >= 0f && pointer.position.x < size.width &&
                    pointer.position.y >= 0f && pointer.position.y < size.height
                editor.hoverCell = if (inCanvas && event.type != PointerEventType.Exit) point.beltCell() else null
                editor.hover = null
            }
            if (drag == BeltDrag.Pending) {
                elapsed = pointer.uptimeMillis - down.uptimeMillis
                val distance = (pointer.position - down.position).getDistance()
                val pending = if (mouse) distance < 8f else distance <= viewConfiguration.touchSlop
                if (pending && !held) {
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
                    editor.camera = current().transform(editor.camera, lastPixel, pointer.position - lastPixel, height = panHeight)
                    keepPreviewVisible(editor, current())
                }
                else -> Unit
            }
            lastPixel = pointer.position
        }
    } finally {
        editor.pressing = null
        editor.marquee = null
        if (twisting) editor.alignTop()
        if (right && editor.selecting) editor.reverse = previousReverse
    }
}
