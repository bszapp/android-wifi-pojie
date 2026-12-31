package io.github.bszapp.wifitoolbox.ui.world

import android.util.Log
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.drawscope.Stroke
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionSteps
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import androidx.compose.ui.Alignment
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.contract.world.*
import io.github.bszapp.wifitoolbox.contract.world.modules.androidNetwork.AndroidNetworkKind
import io.github.bszapp.wifitoolbox.contract.world.modules.networkInterface.NetworkInterfaceKind
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleKinds
import io.github.bszapp.wifitoolbox.ui.world.modules.worldModuleUis
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.RunningTaskCard
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import top.yukonga.miuix.kmp.basic.TabRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarDuration
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.window.WindowDialog

internal val LocalMapController = androidx.compose.runtime.staticCompositionLocalOf<IWorldController?> { null }

@Composable
internal fun WorldRoutesScreen(controller: IWorldController, bottom: Dp) {
    val snapshot by controller.snapshot.collectAsStateWithLifecycle()
    val state = snapshot
    val commands = rememberWorldCommands()
    if (state == null) {
        Scaffold(topBar = { TopAppBar(title = "路由") }) { padding ->
            Box(Modifier.padding(padding)) { BasicComponent(title = "正在读取路由世界") }
        }
        return
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalMapController provides controller) {
        WorldBeltEditor(world = state, commands = commands, bottom = bottom, applyPatch = controller::patch)
    }
    commands.FailureDialog()
}

@Composable
internal fun WorldFunctionsScreen(
    controller: IWorldController, bottom: Dp, active: Boolean, qr: WifiQrNetwork?,
    consumeQr: () -> Unit, onScanQr: () -> Unit,
) {
    val snapshot by controller.snapshot.collectAsStateWithLifecycle()
    val state = snapshot
    var selectedId by rememberSaveable { mutableStateOf<Long?>(null) }
    var qrOwner by rememberSaveable { mutableStateOf<Long?>(null) }
    val modules = state?.modules.orEmpty().filter { it.kind.panel && it.kind in worldModuleUis }
    val selected = modules.find { it.id == selectedId } ?: modules.firstOrNull()
    LaunchedEffect(selected?.id) { selectedId = selected?.id }
    LaunchedEffect(qr, modules.map { it.id }) {
        if (qr != null && modules.none { it.id == qrOwner }) consumeQr()
    }
    val navigation: @Composable () -> Unit = {
        WorldFeatureMenu(modules.map { entry ->
            ListPageMenuOption(entry.id, entry.title(), selected = selected?.id == entry.id) { selectedId = entry.id }
        })
    }
    if (state == null || selected == null) {
        Scaffold(topBar = { TopAppBar(title = "功能", navigationIcon = { navigation() }) }) { padding ->
            if (state == null) Box(Modifier.padding(padding)) { BasicComponent(title = "正在读取路由世界") }
        }
        return
    }
    key(selected.id) {
        worldModuleUis.getValue(selected.kind).Content(
            controller, state, selected, navigation, bottom, active,
            qr.takeIf { qrOwner == selected.id }, consumeQr,
        ) {
                qrOwner = selected.id
                onScanQr()
        }
    }
}

internal interface ModuleTaskSource {
    suspend fun tasks(): WorldTaskList
    suspend fun task(taskId: Long): WorldTaskState
    suspend fun stop(taskId: Long)
}

internal class ModuleTaskPanel(private val source: ModuleTaskSource) {
    var rows by mutableStateOf(emptyList<WorldTaskState>())
    var tracked by mutableStateOf<Map<Long, WorldTaskState>>(emptyMap())
    var error by mutableStateOf<String?>(null)
    var selected by mutableStateOf<Long?>(null)

    private var startsAfter: Long? = null
    private var startSlot: String? = null
    private var readSequence = 0L
    private var appliedRead = 0L

    suspend fun refresh() {
        val sequence = ++readSequence
        val updated = source.tasks().tasks
        val trackedTask = selected?.let { source.task(it) }
        if (sequence < appliedRead) return
        appliedRead = sequence
        rows = updated
        trackedTask?.let { tracked = tracked + (it.id to it) }
        error = null
        startsAfter?.let { previous ->
            updated.find { it.slot == startSlot && it.id > previous }?.let {
                selected = it.id
                tracked = tracked + (it.id to it)
                startsAfter = null
            }
        }
    }

    suspend fun watchStart(slot: String) {
        refresh()
        startSlot = slot
        startsAfter = rows.firstOrNull { it.slot == slot }?.id ?: 0L
    }
    fun waitingForStart() = startsAfter != null
    fun endStartWatch() { startsAfter = null }

    @Composable
    fun Detail(commands: WorldCommands) {
        val task = selected?.let { tracked[it] ?: rows.find { row -> row.id == it } } ?: return
        val pager = rememberPagerState { 2 }
        val scope = rememberCoroutineScope()
        SingleOverlayBottomSheet(show = true, title = task.title, onDismissRequest = { selected = null }) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TabRow(tabs = listOf("任务状态", "运行日志"), selectedTabIndex = pager.currentPage,
                    onTabSelected = { scope.launch { pager.animateScrollToPage(it) } })
                HorizontalPager(pager, Modifier.fillMaxWidth().height(280.dp), verticalAlignment = Alignment.Top) { page ->
                    val steps = task.detail as? ConnectionSteps
                    if (page == 0 && steps != null) ConnectionTimeline(task, steps)
                    else if (page == 0) Column {
                        BasicComponent(title = task.phase.label, summary = task.stage)
                        if (task.target.isNotEmpty()) BasicComponent(title = "目标", summary = task.target)
                    } else LazyColumn(reverseLayout = true) {
                        items(task.events.asReversed()) { event ->
                            val time = android.text.format.DateFormat.format("HH:mm:ss", event.time).toString()
                            BasicComponent(title = event.text, summary = time)
                        }
                    }
                }
                if (task.phase == WorldTaskPhase.RUNNING) {
                    TextButton("停止", { commands.runTaskCommand {
                        source.stop(task.id)
                        refresh()
                    } }, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun ConnectionTimeline(task: WorldTaskState, steps: ConnectionSteps) {
    val labels = buildList {
        add("关联")
        if (steps.secured) for (index in 1..4) add("WPA握手阶段$index")
        add("协商IP")
        add("连接成功")
    }
    val finished = task.phase == WorldTaskPhase.SUCCEEDED
    val running = task.phase == WorldTaskPhase.RUNNING
    val current = when {
        finished -> labels.lastIndex
        steps.secured -> steps.stage.ordinal
        steps.stage == io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage.IP_NEGOTIATION -> 1
        else -> 0
    }
    val progress by animateFloatAsState(current.toFloat(), tween(320), label = "网络连接进度")
    val pulse = if (running) rememberInfiniteTransition(label = "当前阶段").animateFloat(
        initialValue = .25f, targetValue = .95f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "阶段呼吸").value else 1f
    val colors = MiuixTheme.colorScheme
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
        Text(task.target, style = MiuixTheme.textStyles.title3, maxLines = 1)
        for ((i, label) in labels.withIndex()) {
            val ink = when {
                i == current && !running && !finished -> colors.error
                i <= current -> colors.primary
                else -> colors.onSurfaceVariantActions
            }
            androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().height(32.dp), verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.weight(.12f).height(32.dp)) {
                    if (i < labels.lastIndex) {
                        val end = center + Offset(0f, size.height)
                        drawLine(colors.onSurfaceVariantActions, center, end, 1.dp.toPx())
                        drawLine(colors.primary, center, center + Offset(0f, size.height * (progress - i).coerceIn(0f, 1f)), 2.dp.toPx())
                    }
                    drawCircle(colors.surface, 6.dp.toPx())
                    if (i == current && running) drawCircle(ink.copy(alpha = pulse), 8.dp.toPx(), style = Stroke(1.5.dp.toPx()))
                    drawCircle(ink, 4.dp.toPx())
                }
                Text(label, Modifier.weight(.65f), color = if (i == current) ink else colors.onSurface, fontSize = 14.sp)
                Text(when { i < current || finished && i == current -> "完成"; i == current -> task.phase.label; else -> "" },
                    Modifier.weight(.23f), color = ink, fontSize = 13.sp)
            }
        }
        if (!finished && !running) Text(task.stage, color = colors.error, fontSize = 14.sp)
    }
}

@Composable
internal fun rememberModuleTasks(source: ModuleTaskSource, active: Boolean): ModuleTaskPanel {
    val panel = remember(source) { ModuleTaskPanel(source) }
    LaunchedEffect(active, panel) {
        if (!active) return@LaunchedEffect
        while (true) {
            try { panel.refresh() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) { panel.error = error.message ?: "读取任务失败" }
            delay(500)
        }
    }
    return panel
}

internal fun androidx.compose.foundation.lazy.LazyListScope.moduleTaskItems(panel: ModuleTaskPanel) {
    panel.error?.let { item { BasicComponent(title = "读取任务失败", summary = it) } }
    items(panel.rows.filter { it.phase == WorldTaskPhase.RUNNING }, key = { "task-" + it.id }) { task ->
        RunningTaskCard(task.id, task.stage, { panel.selected = task.id },
            title = task.title + "（" + task.phase.label + "）")
    }
}

internal class WorldCommands(private val scope: kotlinx.coroutines.CoroutineScope) {
    val snackbarHostState = SnackbarHostState()
    var busy by mutableStateOf(false)
        private set
    private var message by mutableStateOf<String?>(null)

    fun run(work: suspend () -> Unit) {
        if (busy) {
            Log.w("WorldCommands", "世界命令被忙碌状态忽略")
            return
        }
        busy = true
        scope.launch {
            Log.i("WorldCommands", "世界命令开始")
            try {
                work()
            } catch (cancelled: CancellationException) {
                Log.w("WorldCommands", "世界命令被取消", cancelled)
                throw cancelled
            } catch (failure: Exception) {
                Log.e("WorldCommands", "世界命令失败", failure)
                message = failure.message ?: "操作未完成"
            } finally {
                busy = false
                Log.i("WorldCommands", "世界命令结束")
            }
        }
    }

    fun runScan(work: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                work()?.takeIf(String::isNotBlank)?.let { failure ->
                    snackbarHostState.showSnackbar(failure, duration = SnackbarDuration.Long)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                snackbarHostState.showSnackbar(
                    failure.message ?: "扫描未完成",
                    duration = SnackbarDuration.Long,
                )
            } finally {
                busy = false
            }
        }
    }

    fun runTaskCommand(work: suspend () -> Unit) {
        scope.launch {
            try {
                work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = failure.message ?: "操作未完成"
            }
        }
    }

    fun report(failure: Exception) {
        message = failure.message ?: "操作未完成"
    }

    @Composable
    fun FailureDialog() {
        WindowDialog(show = message != null, title = "操作失败", onDismissRequest = { message = null }) {
            Text(text = message.orEmpty())
            TextButton(text = "确定", modifier = Modifier.fillMaxWidth(), onClick = { message = null })
        }
    }
}

@Composable
internal fun rememberWorldCommands(): WorldCommands {
    val scope = rememberCoroutineScope()
    return remember(scope) { WorldCommands(scope) }
}

internal fun WorldModule.title() = if (kind.external) name else "$name（$id）"
