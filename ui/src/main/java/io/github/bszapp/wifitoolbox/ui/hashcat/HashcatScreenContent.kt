package io.github.bszapp.wifitoolbox.ui.hashcat

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatKernelSnapshot
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatKernelState
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatKernelStep
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatMode
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatNetwork
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestCredential
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestProtocol
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatTaskSnapshot
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatTaskState
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import io.github.bszapp.wifitoolbox.ui.dictionary.DictionaryResource
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableBlur
import io.github.bszapp.wifitoolbox.ui.util.BlurredBar
import io.github.bszapp.wifitoolbox.ui.util.rememberBlurBackdrop
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.FloatingActionButton
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.icon.extended.MoreCircle
import top.yukonga.miuix.kmp.theme.MiuixTheme

enum class HashcatSheetPage { INPUT, DICTIONARIES, SPEED_TEST, DETAIL, HANDSHAKE }

data class HashcatSheetState(
    val show: Boolean = false,
    val page: HashcatSheetPage = HashcatSheetPage.INPUT,
    val input: String = "",
    val selectedDictionaryIds: Set<String> = emptySet(),
    val speedTestProtocol: HashcatSpeedTestProtocol? = null,
    val speedTestCredential: HashcatSpeedTestCredential? = null,
    val taskId: String? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val mode: HashcatMode = HashcatMode.GPU,
    val handshakeText: String? = null,
)

/** 独立的预编译管理弹层状态，与任务管理完全解耦。 */
data class HashcatPrecompileState(
    val show: Boolean = false,
    val triggerReason: String? = null,
    val busy: Boolean = false,
    val message: String? = null,
)

/** Hashcat页面的动作集；ViewModel负责，QA用空实现渲染。 */
interface HashcatScreenActions {
    fun open()
    fun dismiss()
    fun input(value: String)
    fun setMode(mode: HashcatMode)
    fun next()
    fun previous()
    fun select(id: String)
    fun run()
    fun inspect(id: String)
    fun retryTask(id: String)
    fun reselectDictionaries(id: String)
    fun deleteTask(id: String)
    fun toggleTask(id: String)
    fun viewHandshake(id: String)
    fun exportDictionary(id: String)
    fun pickFile()
    fun openSpeedTest()
    fun selectSpeedTestProtocol(protocol: HashcatSpeedTestProtocol)
    fun selectSpeedTestCredential(credential: HashcatSpeedTestCredential)
    /** 创建服务端合成的速度测试任务并直接运行。 */
    fun speedTest()
    fun openPrecompile()
    fun dismissPrecompile()
    fun compileKernels()
    fun clearKernels()
}

@Composable
fun HashcatScreenContent(
    tasks: List<HashcatTaskSnapshot>,
    connected: Boolean,
    sheet: HashcatSheetState,
    precompile: HashcatPrecompileState = HashcatPrecompileState(),
    dictionaries: List<DictionaryResource>,
    kernels: HashcatKernelSnapshot?,
    snackbarHostState: SnackbarHostState,
    actions: HashcatScreenActions,
) {
    val navigator = LocalNavigator.current
    val scrollBehavior = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop(LocalEnableBlur.current)
    val barColor = if (backdrop != null) Color.Transparent else MiuixTheme.colorScheme.surface
    val safeBottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    val sheetHeight = (LocalConfiguration.current.screenHeightDp * 0.82f).dp
    val activeTasks = remember(tasks) { tasks.filter { it.active || it.state == HashcatTaskState.PAUSED } }
    val settledTasks = remember(tasks) { tasks.filter { it.evaluationFinished() || it.state == HashcatTaskState.FAILED } }

    Scaffold(
        topBar = {
            BlurredBar(backdrop) {
                TopAppBar(
                    color = barColor,
                    title = "WPA Hashcat",
                    scrollBehavior = scrollBehavior,
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            val layoutDirection = LocalLayoutDirection.current
                            Icon(
                                modifier = Modifier.graphicsLayer {
                                    if (layoutDirection == LayoutDirection.Rtl) scaleX = -1f
                                },
                                imageVector = MiuixIcons.Back,
                                contentDescription = "返回",
                                tint = MiuixTheme.colorScheme.onBackground,
                            )
                        }
                    },
                    actions = {
                        IconButton(onClick = actions::openPrecompile) {
                            Icon(
                                imageVector = MiuixIcons.MoreCircle,
                                contentDescription = "预编译管理",
                                tint = MiuixTheme.colorScheme.onBackground,
                            )
                        }
                    },
                )
            }
        },
        contentWindowInsets = WindowInsets.systemBars
            .add(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Horizontal),
        snackbarHost = { SnackbarHost(state = snackbarHostState) },
    ) { padding ->
        Box(
            (if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                .fillMaxSize(),
        ) {
            val layoutDirection = LocalLayoutDirection.current
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                contentPadding = PaddingValues(
                    start = padding.calculateStartPadding(layoutDirection) + 12.dp,
                    end = padding.calculateEndPadding(layoutDirection) + 12.dp,
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom = padding.calculateBottomPadding() + safeBottom + 88.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!connected) {
                    item(key = "offline") {
                        OfflineNoticeRow()
                    }
                }
                if (tasks.isEmpty()) {
                    item(key = "empty") {
                        HashcatEmptyState(onOpen = actions::open)
                    }
                }
                if (activeTasks.isNotEmpty()) {
                    item(key = "active-header") {
                        SectionHeader(title = "进行中", count = activeTasks.size)
                    }
                    item(key = "active-group") {
                        TaskGroupCard(
                            tasks = activeTasks,
                            connected = connected,
                            busy = sheet.busy,
                            onInspect = actions::inspect,
                            onToggle = actions::toggleTask,
                            onRetry = actions::retryTask,
                            onReselect = actions::reselectDictionaries,
                        )
                    }
                }
                if (settledTasks.isNotEmpty()) {
                    item(key = "settled-header") {
                        SectionHeader(
                            title = "已完成",
                            count = settledTasks.size,
                            modifier = Modifier.padding(top = if (activeTasks.isNotEmpty()) 6.dp else 0.dp),
                        )
                    }
                    item(key = "settled-group") {
                        TaskGroupCard(
                            tasks = settledTasks,
                            connected = connected,
                            busy = sheet.busy,
                            onInspect = actions::inspect,
                            onToggle = actions::toggleTask,
                            onRetry = actions::retryTask,
                            onReselect = actions::reselectDictionaries,
                        )
                    }
                }
            }
            FloatingActionButton(
                onClick = actions::open,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = safeBottom + 16.dp),
            ) {
                Icon(
                    Icons.Filled.PlayArrow,
                    contentDescription = "新建任务",
                    tint = MiuixTheme.colorScheme.onPrimary,
                )
            }
        }
    }

    SingleOverlayBottomSheet(
        show = sheet.show && !precompile.show,
        title = when {
            sheet.page == HashcatSheetPage.DETAIL -> "任务详情"
            sheet.page == HashcatSheetPage.DICTIONARIES && sheet.taskId != null -> "重选字典"
            sheet.page == HashcatSheetPage.DICTIONARIES -> "选择字典"
            sheet.page == HashcatSheetPage.SPEED_TEST -> "速度测试"
            sheet.page == HashcatSheetPage.HANDSHAKE -> "原始握手"
            else -> "新建任务"
        },
        onDismissRequest = actions::dismiss,
    ) {
        AnimatedContent(
            targetState = sheet.page,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = sheetHeight),
            contentAlignment = Alignment.TopStart,
            transitionSpec = {
                val movingForward = targetState.ordinal > initialState.ordinal
                (slideInHorizontally(tween(240)) { width -> if (movingForward) width else -width } togetherWith
                    slideOutHorizontally(tween(240)) { width -> if (movingForward) -width else width })
                    .using(SizeTransform(clip = true) { _, _ -> tween(240) })
            },
            label = "HashcatSheetPage",
        ) { page ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = sheetHeight),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    contentPadding = PaddingValues(bottom = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    when (page) {
                        HashcatSheetPage.INPUT -> itemsInput(sheet, actions)
                        HashcatSheetPage.DICTIONARIES -> itemsDictionaries(sheet, dictionaries, actions)
                        HashcatSheetPage.SPEED_TEST -> itemsSpeedTest(sheet, actions)
                        HashcatSheetPage.DETAIL -> itemsDetail(sheet, tasks, connected, actions)
                        HashcatSheetPage.HANDSHAKE -> itemsHandshake(sheet)
                    }
                    sheet.message?.let { message ->
                        item(key = "sheet-message") { SheetMessage(message) }
                    }
                }
                SheetBottomActions(page, sheet, tasks, connected, actions)
                Spacer(Modifier.height(safeBottom))
            }
        }
    }

    SingleOverlayBottomSheet(
        show = precompile.show,
        title = "预编译管理",
        onDismissRequest = actions::dismissPrecompile,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = sheetHeight),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
                contentPadding = PaddingValues(bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                precompile.triggerReason?.let { reason ->
                    item(key = "precompile-trigger-reason") {
                        SheetMessage(reason)
                    }
                }
                itemsPrecompile(kernels, checking = precompile.busy && kernels == null)
                precompile.message?.let { message ->
                    item(key = "precompile-message") { SheetMessage(message) }
                }
            }
            PrecompileBottomActions(precompile, connected, kernels, actions)
            Spacer(Modifier.height(safeBottom))
        }
    }
}

// ── 列表页 ────────────────────────────────────────────────────────────────────

@Composable
private fun OfflineNoticeRow() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MiuixTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            Icons.Rounded.ErrorOutline,
            contentDescription = null,
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.size(16.dp),
        )
        Text(
            "服务未连接，仅可查看历史",
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun SectionHeader(title: String, count: Int, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SmallTitle(
            text = title,
            insideMargin = PaddingValues(start = 12.dp, top = 4.dp, bottom = 2.dp),
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = "${count}项",
            modifier = Modifier.padding(end = 12.dp, top = 4.dp, bottom = 2.dp),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun HashcatEmptyState(onOpen: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 96.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(MiuixTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Rounded.Memory,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.size(32.dp),
            )
        }
        Text("暂无任务", style = MiuixTheme.textStyles.title4)
        Button(
            onClick = onOpen,
            cornerRadius = 50.dp,
            colors = ButtonDefaults.buttonColorsPrimary(),
            insideMargin = PaddingValues(horizontal = 24.dp, vertical = 11.dp),
        ) {
            Text("新建任务")
        }
    }
}

/** 分组任务卡：参考下载管理紧凑列表行，所有历史直接展示无需二级页面。 */
@Composable
private fun TaskGroupCard(
    tasks: List<HashcatTaskSnapshot>,
    connected: Boolean,
    busy: Boolean,
    onInspect: (String) -> Unit,
    onToggle: (String) -> Unit,
    onRetry: (String) -> Unit,
    onReselect: (String) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        tasks.forEachIndexed { index, task ->
            HashcatTaskRow(
                task = task,
                connected = connected,
                busy = busy,
                onInspect = { onInspect(task.id) },
                onToggle = { onToggle(task.id) },
                onRetry = { onRetry(task.id) },
                onReselect = { onReselect(task.id) },
            )
            if (index < tasks.lastIndex) {
                HorizontalDivider(modifier = Modifier.padding(start = 72.dp, end = 16.dp))
            }
        }
    }
}

@Composable
private fun HashcatTaskRow(
    task: HashcatTaskSnapshot,
    connected: Boolean,
    busy: Boolean,
    onInspect: () -> Unit,
    onToggle: () -> Unit,
    onRetry: () -> Unit,
    onReselect: () -> Unit,
) {
    val isActiveOrPaused = task.active || task.state == HashcatTaskState.PAUSED
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onInspect)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        HashcatTaskIcon(task.state)
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(if (isActiveOrPaused) 5.dp else 3.dp),
        ) {
            Text(
                primaryNetworkName(task),
                style = MiuixTheme.textStyles.headline2.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (isActiveOrPaused) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        compactTaskCounts(task),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .padding(end = 8.dp),
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        compactActiveState(task),
                        style = MiuixTheme.textStyles.footnote1,
                        color = if (task.state == HashcatTaskState.RUNNING) {
                            MiuixTheme.colorScheme.primary
                        } else {
                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                        },
                        maxLines = 1,
                        softWrap = false,
                        textAlign = TextAlign.End,
                    )
                }
                LinearProgressIndicator(
                    progress = task.taskFraction(),
                    height = 4.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                CompactSettledMeta(task)
            }
        }
        TaskRowActionButton(
            task = task,
            connected = connected,
            busy = busy,
            onInspect = onInspect,
            onToggle = onToggle,
            onRetry = onRetry,
            onReselect = onReselect,
        )
    }
}

@Composable
private fun CompactSettledMeta(task: HashcatTaskSnapshot) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (task.state) {
            HashcatTaskState.SUCCEEDED -> {
                Text(
                    "${task.findings.size}个弱密码",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                    maxLines = 1,
                    softWrap = false,
                )
                if (task.computeDurationMillis > 0) {
                    MetaText(formatDuration(task.computeDurationMillis))
                }
            }
            HashcatTaskState.EXHAUSTED -> {
                MetaText("未发现")
                if (task.computeDurationMillis > 0) {
                    MetaText(formatDuration(task.computeDurationMillis))
                }
            }
            HashcatTaskState.FAILED -> {
                Text(
                    "运行失败",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            else -> Unit
        }
        MetaText(formatShortDate(task.createdAt))
    }
}

@Composable
private fun TaskRowActionButton(
    task: HashcatTaskSnapshot,
    connected: Boolean,
    busy: Boolean,
    onInspect: () -> Unit,
    onToggle: () -> Unit,
    onRetry: () -> Unit,
    onReselect: () -> Unit,
) {
    when (task.state) {
        HashcatTaskState.RUNNING -> HashcatPillButton(
            text = "暂停",
            style = PillStyle.PRIMARY,
            enabled = connected && !busy,
            onClick = onToggle,
        )
        HashcatTaskState.PAUSING -> HashcatPillButton(
            text = "暂停中",
            style = PillStyle.NEUTRAL,
            enabled = false,
            onClick = {},
        )
        HashcatTaskState.PAUSED -> HashcatPillButton(
            text = "继续",
            style = PillStyle.PRIMARY,
            enabled = connected && !busy,
            onClick = onToggle,
        )
        HashcatTaskState.SUCCEEDED -> HashcatPillButton(
            text = "查看",
            style = PillStyle.PRIMARY,
            enabled = true,
            onClick = onInspect,
        )
        HashcatTaskState.EXHAUSTED -> HashcatPillButton(
            text = "重选",
            style = PillStyle.NEUTRAL,
            enabled = connected && !busy,
            onClick = onReselect,
        )
        HashcatTaskState.FAILED -> HashcatPillButton(
            text = "重试",
            style = PillStyle.PRIMARY,
            enabled = connected && !busy,
            onClick = onRetry,
        )
    }
}

// ── 弹层底部操作栏 ────────────────────────────────────────────────────────────

@Composable
private fun PrecompileBottomActions(
    precompile: HashcatPrecompileState,
    connected: Boolean,
    kernels: HashcatKernelSnapshot?,
    actions: HashcatScreenActions,
) {
    if (kernels?.state == HashcatKernelState.COMPILING) {
        TextButton(
            text = "停止",
            onClick = actions::clearKernels,
            enabled = connected && !precompile.busy,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColors(
                color = MiuixTheme.colorScheme.errorContainer,
                textColor = MiuixTheme.colorScheme.error,
            ),
        )
    } else {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TextButton(
                text = "清除编译结果",
                onClick = actions::clearKernels,
                enabled = connected && !precompile.busy,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColors(
                    color = MiuixTheme.colorScheme.errorContainer,
                    textColor = MiuixTheme.colorScheme.error,
                ),
            )
            TextButton(
                text = if (kernels?.state == HashcatKernelState.FAILED) "重试编译" else "编译内核",
                onClick = actions::compileKernels,
                enabled = connected && !precompile.busy,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

@Composable
private fun SheetBottomActions(
    page: HashcatSheetPage,
    sheet: HashcatSheetState,
    tasks: List<HashcatTaskSnapshot>,
    connected: Boolean,
    actions: HashcatScreenActions,
) {
    when (page) {
        HashcatSheetPage.INPUT -> TextButton(
            text = "下一步",
            onClick = actions::next,
            enabled = !sheet.busy,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColorsPrimary(),
        )
        HashcatSheetPage.DICTIONARIES -> Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TextButton(
                text = if (sheet.taskId == null) "上一步" else "返回",
                onClick = actions::previous,
                modifier = Modifier.weight(1f),
                enabled = !sheet.busy,
            )
            TextButton(
                text = when {
                    sheet.busy -> "处理中"
                    sheet.taskId == null -> "运行"
                    else -> "重新运行"
                },
                onClick = actions::run,
                enabled = connected && !sheet.busy,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
        HashcatSheetPage.SPEED_TEST -> Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TextButton(
                text = "上一步",
                onClick = actions::previous,
                modifier = Modifier.weight(1f),
                enabled = !sheet.busy,
            )
            TextButton(
                text = if (sheet.busy) "准备中" else "开始测试",
                onClick = actions::speedTest,
                enabled = connected && !sheet.busy && sheet.speedTestProtocol != null && sheet.speedTestCredential != null,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
        HashcatSheetPage.DETAIL -> tasks.firstOrNull { it.id == sheet.taskId }?.let { task ->
            when {
                task.active || task.state == HashcatTaskState.PAUSED -> TextButton(
                    text = pauseResumeLabel(task.state),
                    onClick = { actions.toggleTask(task.id) },
                    enabled = connected && !sheet.busy && task.state != HashcatTaskState.PAUSING,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
                task.state == HashcatTaskState.FAILED -> TextButton(
                    text = "重试",
                    onClick = { actions.retryTask(task.id) },
                    enabled = connected && !sheet.busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
                else -> TextButton(
                    text = "重选字典",
                    onClick = { actions.reselectDictionaries(task.id) },
                    enabled = connected && !sheet.busy,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }
        HashcatSheetPage.HANDSHAKE -> TextButton(
            text = "返回",
            onClick = actions::previous,
            enabled = !sheet.busy,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// ── 弹层：预编译管理页 ───────────────────────────────────────────────────────

private fun LazyListScope.itemsPrecompile(kernels: HashcatKernelSnapshot?, checking: Boolean) {
    when {
        kernels != null && kernels.state == HashcatKernelState.COMPILING -> {
            item(key = "prep-summary") {
                SheetPanel {
                    Column(
                        Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            IconBadge(
                                icon = Icons.Rounded.Memory,
                                tint = MiuixTheme.colorScheme.primary,
                                background = MiuixTheme.colorScheme.primary.copy(alpha = 0.12f),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text("正在编译", style = MiuixTheme.textStyles.headline2.copy(fontWeight = FontWeight.Medium))
                                Text(
                                    compactKernelStage(kernels),
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                kernelStepCount(kernels),
                                style = MiuixTheme.textStyles.subtitle,
                                color = MiuixTheme.colorScheme.primary,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        LinearProgressIndicator(
                            progress = kernels.progressFraction,
                            height = 4.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            if (kernels.steps.isNotEmpty()) {
                item(key = "prep-steps") {
                    SheetPanel {
                        KernelStepList(kernels.steps)
                    }
                }
            }
        }
        kernels != null && kernels.state == HashcatKernelState.FAILED -> {
            item(key = "prep-failed") {
                SheetPanel {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        IconBadge(
                            icon = Icons.Rounded.ErrorOutline,
                            tint = MiuixTheme.colorScheme.error,
                            background = MiuixTheme.colorScheme.errorContainer,
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("编译失败", style = MiuixTheme.textStyles.headline2.copy(fontWeight = FontWeight.Medium))
                            Text(
                                kernels.error ?: "未知错误",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
        kernels != null && kernels.state == HashcatKernelState.READY -> {
            item(key = "prep-ready") {
                SheetPanel {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        IconBadge(
                            icon = Icons.Rounded.Check,
                            tint = MiuixTheme.colorScheme.primary,
                            background = MiuixTheme.colorScheme.primary.copy(alpha = 0.12f),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                "内核已就绪",
                                style = MiuixTheme.textStyles.headline2.copy(fontWeight = FontWeight.Medium),
                            )
                            Text(
                                "GPU内核缓存可用，可直接运行GPU任务",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
        }
        else -> {
            item(key = "prep-idle") {
                SheetPanel {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        IconBadge(
                            icon = Icons.Rounded.Memory,
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            background = MiuixTheme.colorScheme.secondaryContainer,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                if (checking) "检查内核状态" else "内核未编译",
                                style = MiuixTheme.textStyles.headline2.copy(fontWeight = FontWeight.Medium),
                            )
                            Text(
                                "首次编译后自动缓存复用",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KernelStepList(steps: List<HashcatKernelStep>) {
    val hasRunning = steps.any { it.isRunning }
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(hasRunning) {
        while (hasRunning) {
            nowMillis = System.currentTimeMillis()
            delay(500L)
        }
    }
    Column(Modifier.fillMaxWidth()) {
        steps.forEachIndexed { index, step ->
            KernelStepRow(step, nowMillis = nowMillis)
            if (index < steps.lastIndex) {
                HorizontalDivider(modifier = Modifier.padding(start = 42.dp, end = 16.dp))
            }
        }
    }
}

/** 单个内核步骤行：完成勾、进行中旋转与实时耗时、未开始空心点。 */
@Composable
private fun KernelStepRow(step: HashcatKernelStep, nowMillis: Long) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            when {
                step.isFinished -> Icon(
                    Icons.Rounded.Check,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                step.isRunning -> InfiniteProgressIndicator(modifier = Modifier.size(16.dp))
                else -> Box(
                    Modifier
                        .size(14.dp)
                        .clip(CircleShape)
                        .border(1.5.dp, MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.5f), CircleShape),
                )
            }
        }
        Column(
            modifier = Modifier
                .padding(start = 10.dp)
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                step.label,
                style = MiuixTheme.textStyles.body2,
                color = if (step.isPending) {
                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                } else {
                    MiuixTheme.colorScheme.onBackground
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val detail = step.detail
            if (!detail.isNullOrBlank()) {
                Text(
                    detail,
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (step.isRunning) {
                        MiuixTheme.colorScheme.primary
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            if (step.isPending) "待进行" else formatStepElapsed(step, nowMillis),
            modifier = Modifier.padding(start = 10.dp),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            softWrap = false,
        )
    }
}

// ── 弹层：输入页 ─────────────────────────────────────────────────────────────

private fun LazyListScope.itemsInput(sheet: HashcatSheetState, actions: HashcatScreenActions) {
    item(key = "input-mode") {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TabRowWithContour(
                tabs = listOf("GPU", "CPU"),
                selectedTabIndex = if (sheet.mode == HashcatMode.GPU) 0 else 1,
                onTabSelected = { index -> actions.setMode(if (index == 0) HashcatMode.GPU else HashcatMode.CPU) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = if (sheet.mode == HashcatMode.GPU) "GPU模式使用OpenCL加速"
                else "CPU模式直接运行",
                modifier = Modifier.padding(horizontal = 4.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
    item(key = "input-field") {
        TextField(
            value = sheet.input,
            onValueChange = actions::input,
            label = "hc22000文本",
            modifier = Modifier.fillMaxWidth(),
            maxLines = 6,
        )
    }
    item(key = "input-actions") {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SheetActionChip(
                icon = Icons.Rounded.UploadFile,
                label = "选择文件",
                enabled = !sheet.busy,
                primary = true,
                onClick = actions::pickFile,
                modifier = Modifier.weight(1f),
            )
            SheetActionChip(
                icon = Icons.Rounded.Speed,
                label = "速度测试",
                enabled = !sheet.busy,
                primary = false,
                onClick = actions::openSpeedTest,
                modifier = Modifier.weight(1f),
            )
        }
    }
    item(key = "input-preview") {
        ParsedNetworksPreview(sheet.input)
    }
}

@Composable
private fun SheetActionChip(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = if (primary) MiuixTheme.colorScheme.primary.copy(alpha = 0.12f) else MiuixTheme.colorScheme.secondaryContainer
    val fg = if (primary) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackground
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) fg else MiuixTheme.colorScheme.disabledOnSurface,
            modifier = Modifier.size(18.dp),
        )
        Text(
            label,
            style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
            color = if (enabled) fg else MiuixTheme.colorScheme.disabledOnSurface,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ParsedNetworksPreview(input: String) {
    val networks = remember(input) { HashcatNetwork.fromHandshake(input) }
    SheetPanel {
        if (networks.isEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    Icons.Rounded.Wifi,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    "未识别到握手记录",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        } else {
            Column(Modifier.fillMaxWidth()) {
                networks.take(4).forEachIndexed { index, network ->
                    KeyValueRow(label = network.ssid, value = network.mac, labelEmphasis = true)
                    if (index < minOf(networks.size, 4) - 1 || networks.size > 4) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
                if (networks.size > 4) {
                    Text(
                        "共${networks.size}个网络",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}

// ── 弹层：字典选择页 ─────────────────────────────────────────────────────────

private fun LazyListScope.itemsDictionaries(
    sheet: HashcatSheetState,
    dictionaries: List<DictionaryResource>,
    actions: HashcatScreenActions,
) {
    if (sheet.taskId != null) {
        item(key = "dict-mode") {
            TabRowWithContour(
                tabs = listOf("GPU", "CPU"),
                selectedTabIndex = if (sheet.mode == HashcatMode.GPU) 0 else 1,
                onTabSelected = { index -> actions.setMode(if (index == 0) HashcatMode.GPU else HashcatMode.CPU) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    if (dictionaries.isEmpty()) {
        item(key = "dict-empty") {
            SheetPanel {
                Text(
                    "暂无可用普通字典",
                    modifier = Modifier.padding(16.dp),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        return
    }
    item(key = "dict-group") {
        SheetPanel {
            Column(Modifier.fillMaxWidth()) {
                dictionaries.forEachIndexed { index, dictionary ->
                    val checked = dictionary.id in sheet.selectedDictionaryIds
                    BasicComponent(
                        title = dictionary.name ?: dictionary.id,
                        summary = dictionary.description,
                        onClick = { actions.select(dictionary.id) },
                        endActions = {
                            Checkbox(
                                state = if (checked) ToggleableState.On else ToggleableState.Off,
                                onClick = { actions.select(dictionary.id) },
                            )
                        },
                    )
                    if (index < dictionaries.lastIndex) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
    }
    item(key = "dict-count") {
        Text(
            if (sheet.selectedDictionaryIds.isEmpty()) "未选择字典" else "已选${sheet.selectedDictionaryIds.size}个字典，自动合并去重",
            modifier = Modifier.padding(horizontal = 4.dp),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

// ── 弹层：速度测试协议与包类型选择页 ───────────────────────────────────────────────

private fun LazyListScope.itemsSpeedTest(sheet: HashcatSheetState, actions: HashcatScreenActions) {
    item(key = "speedtest-hint") {
        Text(
            "选择握手协议与包类型，随机密码位于字典第100000行",
            modifier = Modifier.padding(horizontal = 4.dp),
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
    item(key = "speedtest-protocol") {
        SmallTitle(text = "握手协议")
        SheetPanel {
            Column(Modifier.fillMaxWidth()) {
                val protocols = listOf(
                    HashcatSpeedTestProtocol.WPA1 to "WPA1-TKIP",
                    HashcatSpeedTestProtocol.WPA2 to "WPA2-CCMP（通常情况）",
                    HashcatSpeedTestProtocol.WPA2_80211W to "WPA2-802.11w",
                )
                protocols.forEachIndexed { index, (protocol, title) ->
                    val checked = sheet.speedTestProtocol == protocol
                    BasicComponent(
                        title = title,
                        onClick = { actions.selectSpeedTestProtocol(protocol) },
                        endActions = {
                            Checkbox(
                                state = if (checked) ToggleableState.On else ToggleableState.Off,
                                onClick = { actions.selectSpeedTestProtocol(protocol) },
                            )
                        },
                    )
                    if (index < protocols.lastIndex) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
    }
    item(key = "speedtest-credential") {
        SmallTitle(text = "包类型")
        SheetPanel {
            Column(Modifier.fillMaxWidth()) {
                val credentials = listOf(
                    HashcatSpeedTestCredential.PMKID to "PMKID的WPA*01",
                    HashcatSpeedTestCredential.EAPOL to "EAPOL的WPA*02（通常情况）",
                )
                credentials.forEachIndexed { index, (credential, summary) ->
                    val checked = sheet.speedTestCredential == credential
                    BasicComponent(
                        title = credential.name,
                        summary = summary,
                        onClick = { actions.selectSpeedTestCredential(credential) },
                        endActions = {
                            Checkbox(
                                state = if (checked) ToggleableState.On else ToggleableState.Off,
                                onClick = { actions.selectSpeedTestCredential(credential) },
                            )
                        },
                    )
                    if (index < credentials.lastIndex) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
    }
}

// ── 弹层：任务详情页 ─────────────────────────────────────────────────────────

private fun LazyListScope.itemsDetail(
    sheet: HashcatSheetState,
    tasks: List<HashcatTaskSnapshot>,
    connected: Boolean,
    actions: HashcatScreenActions,
) {
    val task = tasks.firstOrNull { it.id == sheet.taskId }
    if (task == null) {
        item(key = "detail-loading") {
            Text("加载中", style = MiuixTheme.textStyles.body2)
        }
        return
    }
    item(key = "detail-card") {
        SheetPanel {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HashcatTaskIcon(task.state)
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            primaryNetworkName(task),
                            style = MiuixTheme.textStyles.title4,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            formatTaskTime(task.createdAt),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    HashcatStateChip(task.state)
                }
                if (task.active || task.state == HashcatTaskState.PAUSED) {
                    Column(
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                task.step,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                taskPercent(task),
                                style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                                color = MiuixTheme.colorScheme.primary,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                        LinearProgressIndicator(
                            progress = task.taskFraction(),
                            height = 4.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (task.stepTotal > 0) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                MetaText(if (task.stepUnit == "PBKDF2") "本批PBKDF2" else "当前步骤")
                                Spacer(Modifier.weight(1f))
                                MetaText("${task.stepCompleted}/${task.stepTotal}${if (task.stepUnit == "BYTES") "B" else ""}")
                            }
                            LinearProgressIndicator(
                                progress = (task.stepCompleted.toFloat() / task.stepTotal).coerceIn(0f, 1f),
                                height = 3.dp,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                DetailRows(task)
            }
        }
    }
    task.error?.let { errorText ->
        item(key = "detail-error") {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MiuixTheme.colorScheme.errorContainer)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Text(
                    errorText,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                )
            }
        }
    }
    if (task.findings.isNotEmpty()) {
        item(key = "detail-findings-title") {
            SmallTitle(
                text = "弱密码",
                insideMargin = PaddingValues(start = 4.dp, top = 2.dp, bottom = 0.dp),
            )
        }
        item(key = "detail-findings-group") {
            SheetPanel {
                Column(Modifier.fillMaxWidth()) {
                    task.findings.forEachIndexed { index, finding ->
                        FindingRow(
                            key = "${task.id}:${finding.dictionaryPosition}",
                            position = finding.dictionaryPosition,
                            password = finding.password,
                        )
                        if (index < task.findings.lastIndex) {
                            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        }
                    }
                }
            }
        }
    }
    item(key = "detail-files") {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SheetActionChip(
                icon = Icons.Rounded.Description,
                label = "查看握手",
                enabled = !sheet.busy,
                primary = false,
                onClick = { actions.viewHandshake(task.id) },
                modifier = Modifier.weight(1f),
            )
            SheetActionChip(
                icon = Icons.Rounded.Download,
                label = "导出字典",
                enabled = !sheet.busy,
                primary = false,
                onClick = { actions.exportDictionary(task.id) },
                modifier = Modifier.weight(1f),
            )
        }
    }
    item(key = "detail-secondary") {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (task.active || task.state == HashcatTaskState.PAUSED || task.state == HashcatTaskState.FAILED) {
                TextButton(
                    text = "重选字典",
                    onClick = { actions.reselectDictionaries(task.id) },
                    enabled = connected && !sheet.busy,
                    modifier = Modifier.weight(1f),
                )
            }
            TextButton(
                text = "删除任务",
                onClick = { actions.deleteTask(task.id) },
                enabled = !sheet.busy && (connected || !task.active),
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.textButtonColors(
                    color = MiuixTheme.colorScheme.errorContainer,
                    textColor = MiuixTheme.colorScheme.error,
                ),
            )
        }
    }
}

// ── 弹层：原始握手页 ─────────────────────────────────────────────────────────

private fun LazyListScope.itemsHandshake(sheet: HashcatSheetState) {
    val text = sheet.handshakeText
    when {
        text == null -> item(key = "handshake-loading") {
            SheetPanel {
                Text(
                    "正在读取握手文本",
                    modifier = Modifier.padding(16.dp),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
        !text.isNullOrEmpty() -> item(key = "handshake-content") {
            SheetPanel {
                SelectionContainer {
                    Text(
                        text = text.trimEnd('\r', '\n'),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace),
                        color = MiuixTheme.colorScheme.onBackground,
                    )
                }
            }
        }
        else -> item(key = "handshake-empty") {
            SheetPanel {
                Text(
                    "未找到握手文本",
                    modifier = Modifier.padding(16.dp),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}

@Composable
private fun FindingRow(key: String, position: Long, password: String) {
    var visible by rememberSaveable(key, password) { mutableStateOf(true) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = if (visible) password else "********",
                style = MiuixTheme.textStyles.headline2.copy(fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            MetaText("字典第${position}位")
        }
        HashcatPillButton(
            text = if (visible) "隐藏" else "显示",
            style = if (visible) PillStyle.NEUTRAL else PillStyle.PRIMARY,
            enabled = true,
            onClick = { visible = !visible },
        )
    }
}

@Composable
private fun DetailRows(task: HashcatTaskSnapshot) {
    val rows = buildList {
        add("计算模式" to if (task.mode == HashcatMode.GPU) "GPU" else "CPU")
        if (task.total > 0) {
            add("进度" to "${task.completed}/${task.total}${if (task.progressUnit == "BYTES") "B" else ""}")
        }
        if (task.active || task.state == HashcatTaskState.PAUSED) {
            add("剩余时间" to (task.remainingSeconds?.let(::formatRemainingSeconds) ?: "--"))
            add("当前速度" to if (task.speed > 0) "${formatSpeed(task.speed)} H/s" else "--")
        } else {
            if (task.computeDurationMillis > 0) add("计算耗时" to formatDuration(task.computeDurationMillis))
            if (task.averageSpeed > 0) add("平均速度" to "${formatSpeed(task.averageSpeed)} H/s")
        }
        if (task.dictionaryNames.isNotEmpty()) {
            add("字典" to task.dictionaryNames.joinToString("，"))
        }
        if (task.networks.size == 1) {
            add("MAC" to task.networks.first().mac)
        } else if (task.networks.size > 1) {
            add("网络数量" to "${task.networks.size}个")
        }
        if (task.devices.isNotBlank()) add("计算设备" to task.devices)
        if ((task.active || task.state == HashcatTaskState.PAUSED) && task.candidates.isNotBlank()) {
            add("候选范围" to task.candidates.replace("\n", " "))
        }
    }
    Column(Modifier.fillMaxWidth()) {
        rows.forEachIndexed { index, (label, value) ->
            KeyValueRow(label = label, value = value)
            if (index < rows.lastIndex) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            }
        }
    }
}

// ── 通用视觉组件 ─────────────────────────────────────────────────────────────

@Composable
private fun SheetPanel(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MiuixTheme.colorScheme.surface),
    ) {
        content()
    }
}

@Composable
private fun KeyValueRow(label: String, value: String, labelEmphasis: Boolean = false) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            label,
            style = if (labelEmphasis) MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium) else MiuixTheme.textStyles.body2,
            color = if (labelEmphasis) MiuixTheme.colorScheme.onBackground else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            value,
            modifier = Modifier.weight(1f),
            style = MiuixTheme.textStyles.body2,
            color = if (labelEmphasis) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.onBackground,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun HashcatTaskIcon(state: HashcatTaskState) {
    val colors = MiuixTheme.colorScheme
    val (icon, tint, bg) = when (state) {
        HashcatTaskState.RUNNING -> Triple(Icons.Rounded.Memory, colors.primary, colors.primary.copy(alpha = 0.12f))
        HashcatTaskState.PAUSING, HashcatTaskState.PAUSED -> Triple(Icons.Rounded.Pause, colors.onSurfaceVariantSummary, colors.secondaryContainer)
        HashcatTaskState.SUCCEEDED -> Triple(Icons.Rounded.Key, colors.primary, colors.primary.copy(alpha = 0.14f))
        HashcatTaskState.EXHAUSTED -> Triple(Icons.Rounded.Check, colors.onSurfaceVariantSummary, colors.secondaryContainer)
        HashcatTaskState.FAILED -> Triple(Icons.Rounded.ErrorOutline, colors.error, colors.errorContainer)
    }
    IconBadge(icon = icon, tint = tint, background = bg)
}

@Composable
private fun IconBadge(icon: ImageVector, tint: Color, background: Color) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(background),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
    }
}

private enum class PillStyle { PRIMARY, NEUTRAL }

@Composable
private fun HashcatPillButton(
    text: String,
    style: PillStyle,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val background = when {
        !enabled -> colors.secondaryContainer.copy(alpha = 0.5f)
        style == PillStyle.PRIMARY -> colors.primary.copy(alpha = 0.12f)
        else -> colors.secondaryContainer
    }
    val textColor = when {
        !enabled -> colors.disabledOnSurface
        style == PillStyle.PRIMARY -> colors.primary
        else -> colors.onSurfaceSecondary
    }
    Box(
        modifier = Modifier
            .widthIn(min = 58.dp)
            .clip(RoundedCornerShape(50))
            .background(background)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
            color = textColor,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun HashcatStateChip(state: HashcatTaskState) {
    val colors = MiuixTheme.colorScheme
    val (tint, background) = when (state) {
        HashcatTaskState.RUNNING, HashcatTaskState.SUCCEEDED -> colors.primary to colors.primary.copy(alpha = 0.12f)
        HashcatTaskState.FAILED -> colors.error to colors.errorContainer
        else -> colors.onSurfaceVariantSummary to colors.secondaryContainer
    }
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(background)
            .padding(horizontal = 8.dp, vertical = 3.dp),
    ) {
        Text(stateLabel(state), style = MiuixTheme.textStyles.footnote2.copy(fontWeight = FontWeight.Medium), color = tint, maxLines = 1)
    }
}

@Composable
private fun MetaText(text: String) {
    Text(
        text,
        style = MiuixTheme.textStyles.footnote1,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun SheetMessage(message: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MiuixTheme.colorScheme.errorContainer)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(
            message,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.error,
        )
    }
}

// ── 格式化与工具 ─────────────────────────────────────────────────────────────

private fun primaryNetworkName(task: HashcatTaskSnapshot): String =
    task.networks.firstOrNull()?.ssid ?: "未知网络"

private fun stateLabel(state: HashcatTaskState): String = when (state) {
    HashcatTaskState.RUNNING -> "运行中"
    HashcatTaskState.PAUSING -> "暂停中"
    HashcatTaskState.PAUSED -> "已暂停"
    HashcatTaskState.SUCCEEDED -> "已成功"
    HashcatTaskState.EXHAUSTED -> "未发现"
    HashcatTaskState.FAILED -> "运行失败"
}

private fun HashcatTaskSnapshot.evaluationFinished() =
    state == HashcatTaskState.SUCCEEDED || state == HashcatTaskState.EXHAUSTED

private fun HashcatTaskSnapshot.taskFraction(): Float =
    if (total > 0) (completed.toFloat() / total).coerceIn(0f, 1f) else 0f

private fun compactTaskCounts(task: HashcatTaskSnapshot): String =
    if (task.total > 0) {
        val unit = if (task.progressUnit == "BYTES") "B" else ""
        "${formatCompactNumber(task.completed)}/${formatCompactNumber(task.total)}$unit"
    } else {
        task.step
    }

private fun compactActiveState(task: HashcatTaskSnapshot): String = when (task.state) {
    HashcatTaskState.PAUSED -> "已暂停"
    HashcatTaskState.PAUSING -> "暂停中"
    HashcatTaskState.RUNNING -> if (task.speed > 0) "${formatCompactSpeed(task.speed)} H/s" else taskPercent(task)
    else -> stateLabel(task.state)
}

private fun taskPercent(task: HashcatTaskSnapshot): String =
    if (task.total > 0) {
        String.format(Locale.ROOT, "%.1f", task.completed.toDouble() * 100 / task.total) + "%"
    } else {
        "--"
    }

private fun formatCompactNumber(value: Long): String = when {
    value >= 1_000_000 -> String.format(Locale.ROOT, "%.1fM", value / 1_000_000.0)
    value >= 1_000 -> String.format(Locale.ROOT, "%.1fK", value / 1_000.0)
    else -> value.toString()
}

private fun formatCompactSpeed(speed: Long): String = formatCompactNumber(speed)

private fun formatRemainingSeconds(seconds: Long): String {
    val remaining = seconds.coerceAtLeast(0)
    if (remaining < 60) return "${remaining}秒"
    val hours = remaining / 3600
    val minutes = (remaining % 3600) / 60
    val secs = remaining % 60
    return if (hours > 0) "${hours}小时${minutes}分" else "${minutes}分${secs}秒"
}

private fun formatDuration(millis: Long): String =
    if (millis > 0) {
        val seconds = millis / 1000.0
        if (seconds < 60) String.format(Locale.ROOT, "%.1f", seconds) + "秒"
        else formatRemainingSeconds(seconds.toLong())
    } else {
        "--"
    }

private fun formatSpeed(speed: Long): String =
    String.format(Locale.ROOT, "%,d", speed)

private fun formatStepElapsed(step: HashcatKernelStep, nowMillis: Long): String {
    val start = step.startedAt ?: return "待进行"
    val end = step.finishedAt ?: nowMillis
    val seconds = (end - start).coerceAtLeast(0) / 1000.0
    return String.format(Locale.ROOT, "%.1f", seconds) + "秒"
}

private fun compactKernelStage(kernels: HashcatKernelSnapshot): String {
    val running = kernels.steps.firstOrNull { it.isRunning }
    if (running != null) {
        return running.detail?.takeIf { it.isNotBlank() } ?: running.label
    }
    return if (kernels.stage.isBlank()) "正在编译" else kernels.stage
}

private fun kernelStepCount(kernels: HashcatKernelSnapshot): String =
    if (kernels.steps.isEmpty()) "--" else "${kernels.completedSteps}/${kernels.totalSteps}"

private fun pauseResumeLabel(state: HashcatTaskState): String = when (state) {
    HashcatTaskState.PAUSED -> "继续"
    HashcatTaskState.PAUSING -> "暂停中"
    else -> "暂停"
}

private fun formatTaskTime(time: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(time))

private fun formatShortDate(time: Long): String =
    SimpleDateFormat("MM/dd", Locale.getDefault()).format(Date(time))
