package io.github.bszapp.wifitoolbox.ui.world

import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import androidx.compose.ui.Alignment
import io.github.bszapp.wifitoolbox.ui.model.WifiQrNetwork
import io.github.bszapp.wifitoolbox.contract.world.*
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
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

@Composable
internal fun WorldRoutesScreen(controller: IWorldController, bottom: Dp) {
    val snapshot by controller.snapshot.collectAsStateWithLifecycle()
    val state = snapshot
    val commands = rememberWorldCommands()
    var focusAt by remember { mutableStateOf<Offset?>(null) }
    var addAt by remember { mutableStateOf<Offset?>(null) }
    var moduleId by remember { mutableStateOf<Long?>(null) }
    var connectionId by remember { mutableStateOf<String?>(null) }

    Scaffold(topBar = { TopAppBar(title = "路由") }) { padding ->
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding(), bottom = bottom)) {
            if (state == null) {
                BasicComponent(title = "正在读取路由世界")
            } else {
                WorldRouteCanvas(
                    world = state, busy = commands.busy, focusAt = focusAt, onFocusHandled = { focusAt = null },
                    onAdd = { addAt = it }, onModule = { moduleId = it }, onConnection = { connectionId = it },
                    onConnect = { from, to -> commands.run { controller.connect(listOf(from, to)) } },
                    onMove = { id, point -> commands.run { controller.move(id, point.x.roundToInt(), point.y.roundToInt()) } },
                )
            }
        }
    }
    val selected = state?.modules?.find { it.id == moduleId }
    if (state != null && selected != null) {
        WindowDialog(show = true, title = selected.title(), onDismissRequest = { moduleId = null }) {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text = selected.status.label)
                state.errors[selected.id]?.let { Text(text = it) }
                Text(text = "支持的配方", style = MiuixTheme.textStyles.headline1)
                selected.kind.recipes.forEach { recipe ->
                    val current = selected.recipe == recipe && selected.status == ModuleStatus.WORKING
                    WorldRecipeRow(recipe, current)
                }
                io.github.bszapp.wifitoolbox.ui.world.modules.worldModuleUi(selected.kind).RouteActions(
                    selected, commands.busy,
                    { action, argument, value ->
                        commands.run { controller.action(selected.id, action, argument, value) }
                    },
                    {
                        moduleId = null
                        commands.run { controller.remove(selected.id) }
                    },
                )
                if (!selected.kind.external) {
                    TextButton(text = "删除模块", enabled = !commands.busy, onClick = {
                        commands.run { controller.remove(selected.id); moduleId = null }
                    })
                }
            }
        }
    }
    val connection = state?.connections?.find { it.id == connectionId }
    if (state != null && connection != null) {
        val fromPort = connection.ports.firstOrNull { it.side == WorldPortSide.RIGHT } ?: connection.ports.firstOrNull()
        val toPort = connection.ports.firstOrNull { it.side == WorldPortSide.LEFT && it != fromPort }
            ?: connection.ports.firstOrNull { it != fromPort }
        val from = fromPort?.let { port -> state.modules.find { it.id == port.moduleId } }
        val to = toPort?.let { port -> state.modules.find { it.id == port.moduleId } }
        val title = connection.types.joinToString("+") { it.label }.ifEmpty { "空类型" }
        WindowDialog(show = true, title = title, onDismissRequest = { connectionId = null }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (from != null && to != null) Text(text = "从" + from.title() + "到" + to.title())
                if (connection.readOnly) Text(text = "系统只读映射")
                else TextButton(text = "拔线", enabled = !commands.busy, onClick = {
                    commands.run { controller.disconnect(connection.id); connectionId = null }
                })
            }
        }
    }
    WindowDialog(show = addAt != null, title = "添加模块", onDismissRequest = { addAt = null }) {
        LazyColumn {
            items(io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleKinds.filterNot { it.external },
                key = { it.id }) { kind ->
                BasicComponent(title = kind.label, onClick = {
                    val position = addAt
                    addAt = null
                    if (position != null && state != null) commands.run {
                        controller.add(kind, position.x.roundToInt(), position.y.roundToInt())
                        focusAt = position
                    }
                })
            }
        }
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
    val modules = state?.modules.orEmpty().filter { it.kind.panel }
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
    key(selected.id, selected.recipe) {
        io.github.bszapp.wifitoolbox.ui.world.modules.worldModuleUi(selected.kind).Content(
            controller, state, selected, navigation, bottom, active,
            qr.takeIf { qrOwner == selected.id }, consumeQr,
        ) {
                qrOwner = selected.id
                onScanQr()
        }
    }
}

@Composable
private fun WorldNullRecipePanel(module: WorldModule, navigation: @Composable () -> Unit, bottom: Dp) {
    Scaffold(topBar = { TopAppBar(title = module.title(), navigationIcon = navigation) }) { padding ->
        Box(Modifier.fillMaxSize().padding(top = padding.calculateTopPadding(), bottom = bottom))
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
                    if (page == 0) Column {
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
        if (busy) return
        busy = true
        scope.launch {
            try {
                work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                message = failure.message ?: "操作未完成"
            } finally {
                busy = false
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

