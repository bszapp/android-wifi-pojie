package io.github.bszapp.wifitoolbox.ui.world

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import kotlin.math.roundToInt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import io.github.bszapp.wifitoolbox.contract.settings.WorldBlueprintsSetting
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.settings.WorldBlueprint
import io.github.bszapp.wifitoolbox.contract.settings.WorldLayout
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.WorldCorePlacement
import io.github.bszapp.wifitoolbox.ui.theme.LocalSettingsManager
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField

@Composable
internal fun WorldBlueprintLibrary(editor: BeltEditorState, insets: PaddingValues) {
    val settings = LocalSettingsManager.current.settings.worldBlueprints
    val entries by settings.value.collectAsState()
    val sending by WorldBlueprintTransfer.busy.collectAsState()
    val scope = rememberCoroutineScope()
    var importing by remember { mutableStateOf(false) }
    var sharing by remember { mutableStateOf<Int?>(null) }
    val shared = sharing?.let(entries::getOrNull)
    val p = plannerPaint()
    val creating = editor.menu == PlannerMenu.SaveBlueprint
    val scroll = rememberLazyListState()
    var viewing by remember { mutableStateOf<WorldBlueprint?>(null) }
    viewing?.let { entry ->
        BlueprintMap(entry, insets, close = { viewing = null }, place = { editor.placeCopy(entry.layout) })
        return
    }
    var editing by remember { mutableStateOf<Int?>(null) }
    val selected = remember(creating) { if (creating) editor.selectedLayout() else null }
    val existing = editing?.let(entries::getOrNull)
    fun back() {
        when {
            importing -> importing = false
            sharing != null -> sharing = null
            editing != null -> editing = null
            else -> editor.menu = null
        }
    }
    BackHandler(enabled = editing != null || sharing != null || importing) { back() }
    Box(Modifier.fillMaxSize().background(p.board).padding(insets), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 680.dp).fillMaxSize().padding(horizontal = 14.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.panel(p)) { ToolIcon("back", "返回", onClick = ::back) }
                Caption(when {
                    importing -> "导入蓝图"
                    shared != null -> "分享蓝图"
                    creating -> "保存蓝图"
                    existing != null -> "编辑蓝图"
                    else -> "蓝图管理"
                }, Modifier.weight(1f), 20, bold = true)
                if (!creating && existing == null && !importing && shared == null) {
                    Caption("共${entries.size}张", size = 13, color = p.muted)
                    TextButton(text = "导入蓝图", enabled = !sending, minHeight = 40.dp, insideMargin = PaddingValues(horizontal = 12.dp),
                        onClick = { importing = true })
                }
            }
            val layout = selected ?: existing?.layout
            when {
                importing -> BlueprintImport(::back) { item ->
                    settings.set(listOf(item) + settings.current)
                    importing = false
                    scope.launch { scroll.scrollToItem(0) }
                }
                shared != null -> BlueprintShare(settings, shared, sending)
                layout != null -> key(editing, creating) {
                    BlueprintForm(layout, existing, ::back) { item ->
                        val index = editing
                        settings.set(if (index == null) listOf(item) + settings.current else settings.current.toMutableList().apply {
                            this[index] = item.copy(shareCode = this[index].shareCode)
                        })
                        editing = null
                        editor.menu = PlannerMenu.Blueprint
                    }
                }
                creating -> Caption("请选择协议核心以外的设备、管线或传送带")
                else -> LazyColumn(Modifier.fillMaxWidth().weight(1f), state = scroll, contentPadding = PaddingValues(vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (editor.canDuplicate) item {
                        TextButton(text = "保存当前选择", modifier = Modifier.fillMaxWidth(),
                            onClick = { editor.menu = PlannerMenu.SaveBlueprint })
                    }
                    if (entries.isEmpty()) item {
                        Column(Modifier.fillMaxWidth().panel(p).padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            PlannerIcon("package-2", 38.dp, p.accent)
                            Caption("还没有蓝图", bold = true, size = 17)
                            Caption("在地图上选中设备、管线或传送带，点击保存蓝图。", size = 13,
                                lines = 3, color = p.muted, center = true)
                            if (!editor.canDuplicate) TextButton(text = "去批量选择", onClick = {
                                editor.menu = null
                                if (!editor.selecting) editor.toggleMarquee()
                            })
                        }
                    }
                    itemsIndexed(entries) { index, entry ->
                        Column(Modifier.fillMaxWidth().panel(p, 20.dp, 2.dp).padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(Modifier.fillMaxWidth().clickable(onClickLabel = "查看蓝图") { viewing = entry },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                BlueprintPreview(entry.layout, Modifier.size(96.dp))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Caption(entry.name, size = 17, bold = true, lines = 2)
                                    Caption(entry.layout.summary(), size = 12, color = p.accent, lines = 2)
                                    if (entry.description.isNotBlank()) Caption(entry.description, size = 13,
                                        color = p.muted, lines = 3)
                                }
                                PlannerIcon("chevron-right", 16.dp, p.muted)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                val margin = PaddingValues(horizontal = 3.dp)
                                TextButton(text = "查看", modifier = Modifier.weight(1f), insideMargin = margin,
                                    onClick = { viewing = entry })
                                TextButton(text = "编辑", enabled = !sending, modifier = Modifier.weight(1f),
                                    insideMargin = margin, onClick = { editing = index })
                                TextButton(text = if (entry.shareCode == null) "分享" else "已分享",
                                    onClick = { sharing = index }, modifier = Modifier.weight(1.15f),
                                    insideMargin = margin)
                                TextButton(text = "放置", modifier = Modifier.weight(1f), insideMargin = margin,
                                    colors = ButtonDefaults.textButtonColorsPrimary(),
                                    onClick = { editor.placeCopy(entry.layout) })
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BlueprintImport(cancel: () -> Unit, add: (WorldBlueprint) -> Unit) {
    val p = plannerPaint()
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.fillMaxWidth().panel(p).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Caption("输入9位分享码，或直接粘贴蓝图JSON。", size = 14, lines = 3, color = p.muted)
            TextField(value = input, onValueChange = { input = it; failure = false },
                label = "分享码或JSON", modifier = Modifier.fillMaxWidth(), readOnly = reading, minLines = 3, maxLines = 8)
            if (failure) Caption("该蓝图不存在或已过期", size = 14, color = p.error)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(text = "取消", modifier = Modifier.weight(1f), onClick = cancel)
            TextButton(text = if (reading) "正在导入" else "导入", enabled = !reading && input.isNotBlank(),
                modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary(),
                onClick = {
                    reading = true
                    failure = false
                    scope.launch {
                        try {
                            add(WorldBlueprintTransfer.read(input))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failure = true
                        } finally {
                            reading = false
                        }
                    }
                })
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun BlueprintShare(settings: WorldBlueprintsSetting, entry: WorldBlueprint, sending: Boolean) {
    val p = plannerPaint()
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    val code = entry.shareCode
    fun copy(value: String, success: String) {
        try {
            clipboard.setText(AnnotatedString(value))
            failed = false
            message = success
        } catch (_: Exception) {
            failed = true
            message = "复制失败，请手动选择文本"
        }
    }
    fun change(publish: Boolean) {
        scope.launch {
            message = ""
            failed = false
            try {
                WorldBlueprintTransfer.change(settings, entry, publish)
                message = if (publish) "分享码已保存" else "已撤销分享"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failed = true
                message = when {
                    publish && code != null -> "生成失败，原分享码仍保留"
                    code != null -> "未能删除旧分享，已保留原分享码"
                    error.message?.startsWith("上传失败") == true || error.message?.startsWith("蓝图过大") == true ||
                        error.message?.startsWith("站点未返回") == true -> error.message.orEmpty()
                    else -> "无法生成分享码，请检查网络后重试"
                }
            }
        }
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.fillMaxWidth().panel(p).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                BlueprintPreview(entry.layout, Modifier.size(78.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Caption(entry.name, size = 17, bold = true, lines = 2)
                    Caption(entry.layout.summary(), size = 12, color = p.accent, lines = 2)
                }
            }
            if (code != null) {
                Row(Modifier.fillMaxWidth().background(p.board, RoundedCornerShape(14.dp)).padding(12.dp, 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Caption("分享码", size = 12, color = p.muted)
                        Caption(code, size = 24, bold = true, color = p.accent)
                    }
                    ToolIcon("copy", "复制分享码", enabled = !sending) { copy(code, "分享码已复制") }
                }
                Caption("重新生成会先发布当前蓝图，再尝试删除旧分享。撤销分享后，本地蓝图仍保留。",
                    size = 13, color = p.muted, lines = 5)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(text = "撤销分享", enabled = !sending, modifier = Modifier.weight(1f), onClick = { change(false) })
                    TextButton(text = "重新生成", enabled = !sending, modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary(), onClick = { change(true) })
                }
            } else {
                Caption("生成分享码会将蓝图名称、说明、布局和设备配置公开上传，分享永久有效。持码人可读取该分享，只有本机保存的删除令牌可撤销。",
                    size = 13, color = p.muted, lines = 5)
                TextButton(text = "生成分享码", modifier = Modifier.fillMaxWidth(), enabled = !sending,
                    colors = ButtonDefaults.textButtonColorsPrimary(), onClick = { change(true) })
            }
            if (sending || message.isNotBlank()) Caption(if (sending) "正在处理分享" else message,
                size = 13, color = if (failed) p.error else p.accent, lines = 3)
        }
        Column(Modifier.fillMaxWidth().panel(p).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Caption("导出JSON", size = 16, bold = true)
            Caption("直接复制到其他设备导入，无需上传。", size = 13, color = p.muted, lines = 2)
            if (exporting) {
                val json = remember(entry) { entry.exportJson() }
                TextField(value = json, onValueChange = {}, readOnly = true,
                    modifier = Modifier.fillMaxWidth(), maxLines = 6)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(text = if (exporting) "收起" else "查看JSON", modifier = Modifier.weight(1f),
                    onClick = { exporting = !exporting })
                TextButton(text = "复制JSON", modifier = Modifier.weight(1f),
                    onClick = { copy(entry.exportJson(), "蓝图JSON已复制") })
            }
        }
    }
}

@Composable
private fun BlueprintForm(layout: WorldLayout, existing: WorldBlueprint?, cancel: () -> Unit, save: (WorldBlueprint) -> Unit) {
    val p = plannerPaint()
    var name by rememberSaveable { mutableStateOf(existing?.name.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(existing?.description.orEmpty()) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.fillMaxWidth().panel(p).padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BlueprintPreview(layout, Modifier.fillMaxWidth().height(132.dp))
            Caption(layout.summary(), size = 13, color = p.accent, bold = true)
            if (layout.modules.isNotEmpty()) Caption(remember(layout) {
                layout.modules.groupingBy { it.kind.label }.eachCount().entries.joinToString("，") { "${it.key}x${it.value}" }
            }, size = 13, lines = 5, color = p.muted)
            TextField(value = name, onValueChange = { name = it }, label = "蓝图名称", singleLine = true,
                modifier = Modifier.fillMaxWidth())
            TextField(value = description, onValueChange = { description = it }, label = "说明", minLines = 2,
                maxLines = 5, modifier = Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            TextButton(text = "取消", modifier = Modifier.weight(1f), onClick = cancel)
            TextButton(text = "保存", modifier = Modifier.weight(1f), enabled = name.isNotBlank(),
                colors = ButtonDefaults.textButtonColorsPrimary(),
                onClick = { save(WorldBlueprint(name.trim(), description.trim(), layout)) })
        }
    }
}

private fun WorldLayout.summary() = "${modules.size}台设备，${belts.size}节传送带，${pipes.size}节管线"

@Composable
private fun BlueprintPreview(layout: WorldLayout, modifier: Modifier) {
    val p = plannerPaint()
    val measurer = rememberTextMeasurer()
    val signals = remember {
        PlannerSignals(WorldSnapshot(0L, emptyList(), emptyList(), emptyList(), emptyList(), WorldCorePlacement(0, 0, 0)))
    }
    val draft = remember(layout) { layout.blueprintDraft() }
    val bounds = remember(draft) { draft.blueprintBounds() }
    Canvas(modifier.background(p.board, RoundedCornerShape(14.dp)).padding(10.dp)) {
        val (low, high) = bounds
        val cell = minOf(size.width / (high.x - low.x + 1), size.height / (high.y - low.y + 1), 46.dp.toPx())
        val origin = center - (low.point + high.point) * (cell / 2f)
        if (cell <= 0f) return@Canvas
        for (belt in layout.belts) {
            drawTrack(origin + belt.cell.beltCell().point * cell, cell, belt.type, Signal.Idle, p)
        }
        for (device in draft.devices) {
            drawMapDevice(device, origin + device.center.point * cell, cell, 0, p, signals, measurer,
                name = null, caption = null, status = null, icons = true, hints = false)
        }
        for ((tile, type) in draft.pipes) {
            val at = origin + tile.point * cell
            drawNetworkPipe(at, at, cell, type, Signal.Idle, p, tint = null, focus = null)
        }
    }
}

private fun WorldLayout.blueprintDraft() = BeltDraft(
    devices = modules.mapIndexed { i, m ->
        BeltDevice(i.toLong() + 1, m.kind, BeltCell(m.x, m.y), m.turns, m.configuration, m.name)
    },
    belts = belts.associate { it.cell.beltCell() to it.type },
    pipes = pipes.associate { it.cell.beltCell() to it.type },
)

private fun BeltDraft.blueprintBounds(): Pair<BeltCell, BeltCell> {
    val points = devices.flatMap { device ->
        listOf(BeltCell(device.box.left, device.box.top), BeltCell(device.box.right, device.box.bottom))
    } + belts.keys + pipes.keys
    return BeltCell(points.minOf { it.x }, points.minOf { it.y }) to BeltCell(points.maxOf { it.x }, points.maxOf { it.y })
}

@Composable
private fun BlueprintMap(entry: WorldBlueprint, insets: PaddingValues, close: () -> Unit, place: () -> Unit) {
    val p = plannerPaint()
    val draft = remember(entry) { entry.layout.blueprintDraft() }
    val (low, high) = remember(draft) { draft.blueprintBounds() }
    val emptyWorld = remember {
        WorldSnapshot(0L, emptyList(), emptyList(), emptyList(), emptyList(), WorldCorePlacement(0, 0, 0))
    }
    val direction = LocalLayoutDirection.current
    BoxWithConstraints(Modifier.fillMaxSize().background(p.board)) {
        val size = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val area = with(LocalDensity.current) {
            Rect(insets.calculateLeftPadding(direction).toPx(), (insets.calculateTopPadding() + 64.dp).toPx(),
                size.width - insets.calculateRightPadding(direction).toPx(),
                size.height - (insets.calculateBottomPadding() + 72.dp).toPx())
        }
        val unit = with(LocalDensity.current) { plannerCellSize.toPx() }
        fun fit(yaw: Float): BeltCamera {
            val sideways = (yaw / 90f).roundToInt() % 2 != 0
            val width = high.x - low.x + 1
            val height = high.y - low.y + 1
            val zoom = minOf(area.width / (if (sideways) height else width),
                area.height / (if (sideways) width else height)) * .9f / unit
            return BeltCamera(zoom = zoom.coerceIn(.001f, 4f), yaw = yaw).centered((low.point + high.point) / 2f)
        }
        val editor = remember(draft, area, unit) { BeltEditorState(BeltSession(camera = fit(0f)), draft) }
        fun back() {
            if (editor.selected != null) editor.select(null) else close()
        }
        BackHandler { back() }
        val target = editor.yawTarget
        LaunchedEffect(editor, target) {
            if (target == null) return@LaunchedEffect
            animate(editor.camera.yaw, target, animationSpec = tween(220)) { angle, _ ->
                if (editor.yawTarget == target) editor.camera = editor.camera.copy(yaw = angle)
            }
            if (editor.yawTarget == target) {
                editor.camera = editor.camera.copy(yaw = target % 360f)
                editor.yawTarget = null
            }
        }
        val camera = editor.camera
        val view = remember(editor, camera, size) {
            PlannerScene3D(camera, size, unit * camera.zoom, area,
                minimumZoom = minOf(.5f, fit(0f).zoom, fit(90f).zoom))
        }
        WorldBeltCanvas(editor, emptyWorld, view, true, plannerShortcuts, emptyList(),
            showDeviceNames = true, showDeviceIcons = true)
        Column(Modifier.fillMaxSize().padding(insets)) {
            Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(Modifier.weight(1f, fill = false).padding(end = 8.dp).panel(p).padding(end = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ToolIcon("back", "返回蓝图库", onClick = close)
                    Caption(entry.name, size = 15, bold = true)
                }
                ToolCluster {
                    ToolIcon("rotate-ccw", "视角左转90度") { editor.turnLeft() }
                    ToolIcon("maximize", "查看全图") {
                        editor.yawTarget = null
                        editor.camera = fit(editor.camera.alignedYaw)
                        editor.select(null)
                    }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                view.attachment(editor)?.let {
                    WorldPlannerInspector(editor, emptyWorld, it - area.topLeft, true) {}
                }
            }
            Row(Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ToolCluster {
                    ToolIcon("minus", "缩小") { editor.camera = view.transform(camera, area.center, Offset.Zero, .8f) }
                    Caption("${(camera.zoom * 100).roundToInt()}%", size = 12, color = p.muted)
                    ToolIcon("plus", "放大") { editor.camera = view.transform(camera, area.center, Offset.Zero, 1.25f) }
                }
                TextButton(text = "放置蓝图", modifier = Modifier.weight(1f), onClick = place,
                    colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}
