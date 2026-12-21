package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.LogicMatch
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.WorldBeltFlow
import io.github.bszapp.wifitoolbox.contract.world.modules.BuiltinContract
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleContract
import kotlin.math.roundToInt

private val Ink = Color(0xff334155)
private val Muted = Color(0xff64748b)
private val Line = Color(0xffd4dce7)
private val Outline = Color(0xffbdc8d9)
private val Surface = Color(0xfff4f6f9)
private val Danger = Color(0xffc23a3a)
private val Accent = Color(0xff1f7fb3)
private val PortGold = Color(0xffb88a2f)
private val PanelShape = RoundedCornerShape(8.dp)
private val FieldShape = RoundedCornerShape(6.dp)

@Composable
internal fun WorldPlannerInspector(editor: BeltEditorState, world: WorldSnapshot, busy: Boolean) {
    if (!editor.configuring) return
    val hit = editor.selected ?: return
    val cell = hit.cell
    if (cell != null) {
        WorldBeltInspector(editor, editor.draft.beltFlows[cell].orEmpty(), cell, busy)
        return
    }
    val device = hit.device ?: return
    fun close() {
        editor.sourceIndex = null
        editor.configuring = false
    }

    key(device.id) {
        var maximized by remember { mutableStateOf(false) }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize().pointerInput(editor) { detectTapGestures { close() } })
            val size = if (maximized) Modifier.fillMaxSize() else {
                Modifier.padding(8.dp).sizeIn(maxWidth = 1180.dp, maxHeight = 760.dp).fillMaxSize()
            }
            Column(size.inspectorWindow()) {
                Row(
                    Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    InspectorText("设备属性", Modifier.weight(1f), 15, bold = true)
                    WindowButton(if (maximized) "copy" else "square", if (maximized) "还原" else "最大化") {
                        maximized = !maximized
                    }
                    WindowButton("x", "关闭", ::close)
                }
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(Line))
                BoxWithConstraints(Modifier.fillMaxSize().padding(10.dp)) {
                    if (maxWidth >= 640.dp) {
                        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            DeviceBlueprint(device, Modifier.weight(5f).fillMaxHeight()) { editor.sourceIndex = it }
                            DeviceProperties(editor, device, Modifier.weight(4f).fillMaxHeight(), ::close)
                        }
                    } else {
                        val previewHeight = minOf(maxWidth, 320.dp)
                        Column(
                            Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            DeviceBlueprint(device, Modifier.fillMaxWidth().height(previewHeight)) {
                                editor.sourceIndex = it
                            }
                            DeviceProperties(editor, device, Modifier.fillMaxWidth(), ::close)
                        }
                    }
                }
            }
            if (device.isCore) editor.sourceIndex?.let { SourceChooser(editor, it, world.interfaces) }
        }
    }
}

@Composable
private fun WorldBeltInspector(
    editor: BeltEditorState,
    flows: List<WorldBeltFlow>,
    cell: BeltCell?,
    busy: Boolean,
) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().pointerInput(editor) { detectTapGestures { editor.configuring = false } })
        Column(
            Modifier.padding(12.dp).widthIn(max = 420.dp).fillMaxWidth().inspectorWindow().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                InspectorText("传送带", Modifier.weight(1f), 16, bold = true)
                WindowButton("x", "关闭") { editor.configuring = false }
            }
            InspectorSection("当前数据流") {
                if (flows.isEmpty()) {
                    InspectorText("暂无数据流", color = Muted)
                } else {
                    flows.forEach { flow ->
                        InspectorText("${flow.name}（${flow.type.label}，数据流${flow.id}）")
                    }
                }
            }
            cell?.let { InspectorText("选中坐标${it.x},${it.y}", color = Muted) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    InspectorAction("收纳传送带", "trash-2", compact = false, enabled = !busy && cell != null) {
                        editor.removeSelectedBelt()
                    }
                }
                Box(Modifier.weight(1f)) {
                    InspectorAction("收纳整条产线", "trash-2", compact = false, enabled = !busy) {
                        editor.removeSelectedBeltComponent()
                    }
                }
            }
        }
    }
}

private fun Modifier.inspectorWindow() = shadow(18.dp, PanelShape).background(Color.White)
    .border(1.dp, Line, PanelShape).pointerInput(Unit) { detectTapGestures {} }

@Composable
private fun InspectorText(
    text: String,
    modifier: Modifier = Modifier,
    size: Int = 13,
    color: Color = Ink,
    bold: Boolean = false,
    centered: Boolean = false,
) {
    BasicText(
        text, modifier, maxLines = 1, overflow = TextOverflow.Ellipsis,
        style = TextStyle(
            color = color, fontSize = size.sp,
            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
        ),
    )
}

@Composable
private fun WindowButton(icon: String, label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(30.dp).clip(CircleShape).background(Surface).border(1.dp, Outline, CircleShape)
            .semantics { contentDescription = label }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { PlannerIcon(icon, 16.dp) }
}

@Composable
private fun DeviceBlueprint(device: BeltDevice, modifier: Modifier, onPort: (Int) -> Unit) {
    val image = rememberPlannerImage("blueprint-view/sprites/${plannerSprite(device.kind)}.webp")
    val texture = rememberPlannerImage("textures/scanline-45deg-50opacity.webp")
    val stripes = remember(texture) { ShaderBrush(ImageShader(texture, TileMode.Repeated, TileMode.Repeated)) }
    BoxWithConstraints(
        modifier.background(Surface, PanelShape).border(1.dp, Line, PanelShape).padding(8.dp),
        contentAlignment = Alignment.Center,
    ) {
        // 核心占九格，四周各留四格放置端口引线和编号。
        val extent = minOf(maxWidth, maxHeight)
        val cell = extent / 17
        val labelDistance = minOf(cell * 5.9f, extent / 2 - 19.dp)
        Box(Modifier.size(extent).clip(FieldShape).background(Color(0xffeef3f8)), contentAlignment = Alignment.Center) {
            Canvas(Modifier.matchParentSize()) {
                val step = size.width / 17f
                val side = step * 9
                val factor = side / maxOf(image.width, image.height)
                val bounds = Size(image.width * factor, image.height * factor)
                val origin = Offset(center.x - bounds.width / 2, center.y - bounds.height / 2)
                drawRect(stripes, origin, bounds, alpha = .45f, colorFilter = ColorFilter.tint(Color(0xff7dd3fc)))
                drawImage(
                    image,
                    dstOffset = IntOffset(origin.x.roundToInt(), origin.y.roundToInt()),
                    dstSize = IntSize(bounds.width.roundToInt(), bounds.height.roundToInt()),
                    filterQuality = FilterQuality.Medium,
                )
                val grid = Color(0x385c6773)
                repeat(18) { index ->
                    val at = step * index
                    drawLine(grid, Offset(at, 0f), Offset(at, size.height), 1.dp.toPx())
                    drawLine(grid, Offset(0f, at), Offset(size.width, at), 1.dp.toPx())
                }
                if (device.isCore) repeat(6) { index ->
                    val direction = if (index < 3) -1 else 1
                    val y = center.y + (index % 3 - 1) * 3 * step
                    val start = Offset(center.x + direction * step * 4.58f, y)
                    drawLine(PortGold, start, Offset(center.x + direction * labelDistance.toPx(), y), 1.5.dp.toPx())
                    drawCircle(PortGold, 4.5.dp.toPx(), start)
                    drawCircle(Color.White, 3.dp.toPx(), start)
                }
            }
            if (device.isCore) repeat(6) { index ->
                val x = if (index < 3) -labelDistance else labelDistance
                val y = cell * ((index % 3 - 1) * 3)
                Box(
                    Modifier.offset(x, y).size(36.dp, 23.dp).clip(FieldShape).background(Color.White)
                        .border(1.dp, PortGold, FieldShape).clickable { onPort(index) },
                    contentAlignment = Alignment.Center,
                ) { InspectorText("P${index + 1}", size = 12, bold = true) }
            }
        }
    }
}

@Composable
private fun DeviceProperties(editor: BeltEditorState, device: BeltDevice, modifier: Modifier, close: () -> Unit) {
    BoxWithConstraints(modifier.border(1.dp, Outline).background(Color(0xfffafafa)).padding(10.dp)) {
        val compact = maxWidth < 340.dp
        val scroll = if (constraints.hasBoundedHeight) Modifier.verticalScroll(rememberScrollState()) else Modifier
        Column(Modifier.fillMaxWidth().then(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth().background(Surface, FieldShape).border(1.dp, Outline, FieldShape)
                    .padding(horizontal = 12.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    InspectorText(device.label, size = 15, bold = true)
                    BasicText(
                        "设备编号${device.id}",
                        style = TextStyle(fontSize = 10.sp, color = Color(0xff8795a8), fontFamily = FontFamily.Monospace),
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                InspectorAction("移动", "move", compact = compact) {
                    close()
                    editor.move(device)
                }
                if (!device.isCore && device.kind?.let { worldModuleContract(it) !is BuiltinContract } == true) {
                    InspectorAction("打开模块", "external-link", compact = compact) {
                    close()
                    editor.openModule(device)
                }
                }
                InspectorAction("删除", "trash-2", compact = compact, enabled = !device.isCore) {
                    close()
                    editor.removeSelection()
                }
            }
            if (device.isCore) {
                InspectorSection("出口网卡") {
                    val avatar = rememberPlannerImage("3d-top-view/avatar/${plannerSprite(device.kind)}.webp")
                    repeat(6) { index ->
                        val source = editor.draft.sources[index]
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(FieldShape).background(Surface)
                                .border(1.dp, Outline, FieldShape).clickable { editor.sourceIndex = index }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                Modifier.size(56.dp, 32.dp).background(Color.White, FieldShape)
                                    .border(1.dp, PortGold.copy(alpha = .55f), FieldShape),
                                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Image(avatar, null, Modifier.size(22.dp))
                                InspectorText("P${index + 1}", size = 12, bold = true)
                            }
                            if (source == null) {
                                Canvas(Modifier.size(22.dp)) {
                                    val dash = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 2.dp.toPx()))
                                    drawCircle(Muted, 9.dp.toPx(), style = Stroke(1.6.dp.toPx(), pathEffect = dash))
                                }
                            } else PlannerIcon("check", 22.dp, Accent)
                            InspectorText(source.sourceLabel(), Modifier.weight(1f))
                            InspectorAction("清除", "trash-2", compact, source != null, small = true) {
                                editor.chooseSource(index, null)
                            }
                        }
                    }
                }
            } else device.configuration?.let { configuration ->
                DeviceConfiguration(configuration) { editor.configure(device, it) }
            }
        }
    }
}

@Composable
private fun InspectorAction(
    label: String,
    icon: String,
    compact: Boolean,
    enabled: Boolean = true,
    small: Boolean = false,
    onClick: () -> Unit,
) {
    val color = if (icon == "trash-2") Danger else Ink
    val height = if (small) 32.dp else 36.dp
    val width = if (compact) height else if (small) 61.dp else 82.dp
    Row(
        Modifier.size(width, height).alpha(if (enabled) 1f else .58f).clip(FieldShape)
            .background(if (small) Color.White else Color(0xfff0f3f7))
            .border(1.dp, if (small) Color(0xffceadb5) else Outline, FieldShape)
            .semantics { if (compact) contentDescription = label }
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PlannerIcon(icon, 14.dp, color)
        if (!compact) InspectorText(label, size = 12, color = color)
    }
}

@Composable
private fun InspectorSection(title: String, content: @Composable () -> Unit) {
    var expanded by remember { mutableStateOf(true) }
    Column(Modifier.fillMaxWidth().clip(PanelShape).background(Color.White).border(1.dp, Outline, PanelShape)) {
        Row(
            Modifier.fillMaxWidth().height(40.dp).clickable { expanded = !expanded }.padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            PlannerIcon(if (expanded) "chevron-down" else "chevron-right", 14.dp, Muted)
            InspectorText(title, size = 14, bold = true)
        }
        if (expanded) {
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(Line))
            Column(Modifier.fillMaxWidth().padding(9.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                content()
            }
        }
    }
}

private fun String?.sourceLabel() = when (this) {
    null -> "未选择"
    "" -> "系统WiFi管理"
    else -> this
}

@Composable
private fun SourceChooser(editor: BeltEditorState, index: Int, interfaces: List<String>) {
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .38f)), contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().pointerInput(editor) { detectTapGestures { editor.sourceIndex = null } })
        Column(
            Modifier.padding(8.dp).widthIn(max = 340.dp).fillMaxWidth()
                .shadow(18.dp, PanelShape).background(Color.White).border(1.dp, Line, PanelShape).padding(14.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                InspectorText("P${index + 1}选择网卡", Modifier.weight(1f), 15, bold = true)
                WindowButton("x", "关闭") { editor.sourceIndex = null }
            }
            val choices = listOf(null, "") + interfaces.filter(String::isNotEmpty).distinct().sorted()
            Column(
                Modifier.fillMaxWidth().padding(top = 10.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (choice in choices) {
                    val selected = choice == editor.draft.sources[index]
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(FieldShape)
                            .background(if (selected) Color(0xffe3f1fb) else Surface)
                            .border(1.dp, if (selected) Accent else Line, FieldShape)
                            .clickable(role = Role.RadioButton) {
                                editor.chooseSource(index, choice)
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        InspectorText(choice.sourceLabel(), Modifier.weight(1f))
                        if (selected) PlannerIcon("check", 16.dp, Accent)
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceConfiguration(value: WorldConfiguration, update: (WorldConfiguration) -> Unit) {
    when (value) {
        is WorldConfiguration.Filter -> InspectorSection("允许通过的类型") {
            TypeSelection(value.types) { update(value.copy(types = it)) }
        }
        is WorldConfiguration.Valve -> InspectorSection("单向阀需求限额") {
            var input by remember { mutableStateOf(value.limit?.toString().orEmpty()) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                InspectorText("每个输入数据流的需求限额", Modifier.weight(1f))
                BasicTextField(
                    value = input,
                    onValueChange = { text ->
                        val limit = text.toIntOrNull()
                        if (text.isEmpty() || (limit != null && limit >= 0)) {
                            input = text
                            update(value.copy(limit = limit))
                        }
                    },
                    modifier = Modifier.width(92.dp).border(1.dp, Outline, FieldShape).padding(8.dp)
                        .semantics { contentDescription = "需求限额" },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    textStyle = TextStyle(color = Ink, fontSize = 13.sp, textAlign = TextAlign.End),
                )
            }
            InspectorText("留空表示不限额，填0表示不申请供给", size = 12, color = Muted)
        }
        is WorldConfiguration.Generator -> InspectorSection("逻辑发生器") {
            Row(Modifier.fillMaxWidth().background(Surface, FieldShape).border(1.dp, Line, FieldShape).padding(3.dp)) {
                LogicMatch.entries.forEach { mode ->
                    val selected = mode == value.match
                    val label = when (mode) {
                        LogicMatch.ANY -> "任意"
                        LogicMatch.ALL -> "全部"
                        LogicMatch.EXACT -> "严格"
                    }
                    Box(
                        Modifier.weight(1f).height(30.dp).clip(FieldShape)
                            .background(if (selected) Color.White else Color.Transparent)
                            .selectable(selected, role = Role.Tab) { update(value.copy(match = mode)) },
                        contentAlignment = Alignment.Center,
                    ) { InspectorText(label, color = if (selected) Ink else Muted, bold = selected) }
                }
            }
            val description = when (value.match) {
                LogicMatch.ANY -> "输入含任意一种选中类型时输出逻辑流"
                LogicMatch.ALL -> "输入含全部选中类型时输出逻辑流"
                LogicMatch.EXACT -> "输入类型与选中类型完全相同时输出逻辑流"
            }
            BasicText(description, style = TextStyle(color = Muted, fontSize = 12.sp))
            TypeSelection(value.types) { update(value.copy(types = it)) }
        }
        is WorldConfiguration.Calculator -> InspectorSection("逻辑计算器真值表") {
            Row(Modifier.fillMaxWidth()) {
                listOf("输入A", "输入B", "输出C", "输出D").forEach {
                    InspectorText(it, Modifier.weight(1f), centered = true)
                }
            }
            value.rows.forEachIndexed { index, row ->
                val a = index / 2
                val b = index % 2
                Row(Modifier.fillMaxWidth().background(Surface, FieldShape), verticalAlignment = Alignment.CenterVertically) {
                    InspectorText(a.toString(), Modifier.weight(1f), centered = true)
                    InspectorText(b.toString(), Modifier.weight(1f), centered = true)
                    listOf("C" to row.c, "D" to row.d).forEach { (output, checked) ->
                        Box(
                            Modifier.weight(1f).height(40.dp).semantics { contentDescription = "A为$a，B为$b，输出$output" }
                                .toggleable(checked, role = Role.Checkbox) { next ->
                                    val rows = value.rows.toMutableList()
                                    rows[index] = if (output == "C") row.copy(c = next) else row.copy(d = next)
                                    update(value.copy(rows = rows))
                                },
                            contentAlignment = Alignment.Center,
                        ) { InspectorCheck(checked) }
                    }
                }
            }
        }
    }
}

@Composable
private fun TypeSelection(types: Set<FlowType>, onChange: (Set<FlowType>) -> Unit) {
    FlowType.entries.forEach { type ->
        val checked = type in types
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(FieldShape).background(Surface)
                .toggleable(checked, role = Role.Checkbox) { onChange(if (it) types + type else types - type) }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            InspectorText(type.label, Modifier.weight(1f))
            InspectorCheck(checked)
        }
    }
}

@Composable
private fun InspectorCheck(checked: Boolean) {
    Box(
        Modifier.size(18.dp).background(if (checked) Accent else Color.White, FieldShape)
            .border(1.dp, if (checked) Accent else Outline, FieldShape),
        contentAlignment = Alignment.Center,
    ) { if (checked) PlannerIcon("check", 14.dp, Color.White) }
}
