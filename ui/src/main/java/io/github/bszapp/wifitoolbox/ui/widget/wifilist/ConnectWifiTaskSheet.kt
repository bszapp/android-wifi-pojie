package io.github.bszapp.wifitoolbox.ui.widget.wifilist

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionFailureConditions as ConnectWifiFailureFlags
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage as ConnectWifiStage
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionConfig as ConnectWifiTaskConfig
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectWifiTaskInput
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectWifiTaskPayload
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectWifiTaskProgress
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectWifiTaskType
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectWifiTarget
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.connectWifi
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedHandshakeAttemptsCondition as HandshakeAttemptsExceededFlag
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedHandshakeTimeoutCondition as HandshakeTimeoutFlag
import io.github.bszapp.wifitoolbox.contract.task.TaskExecutionState
import io.github.bszapp.wifitoolbox.contract.task.TaskLogEntry
import io.github.bszapp.wifitoolbox.contract.task.TaskLogState
import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.TaskSnapshot
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionTrackedTask
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.RadioButton
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import io.github.bszapp.wifitoolbox.ui.component.PreviewSheetHost
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import io.github.bszapp.wifitoolbox.ui.component.RandomMacButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

internal sealed interface ConnectWifiSheetContent {
    data class Network(val ssid: String, val initialPassword: String = "") : ConnectWifiSheetContent

    data object Task : ConnectWifiSheetContent
}

internal sealed interface ConnectWifiSheetSubmission {
    data class SaveAndConnect(
        val password: String,
        val config: ConnectWifiTaskConfig,
    ) : ConnectWifiSheetSubmission
}

private enum class ConnectWifiSheetStep {
    CONFIGURATION,
    RUNNING,
    COMPLETED,
}

private enum class ConnectWifiAnimatedPage {
    CONFIGURATION,
    TASK,
}

@Preview(name = "连接 Wi-Fi · 配置密码", showBackground = true, widthDp = 411, heightDp = 891)
@Composable
internal fun ConnectWifiTaskSheetConfigPreview() {
    PreviewSheetHost {
        ConnectWifiTaskSheet(
            content = ConnectWifiSheetContent.Network(
                ssid = "ChinaNet-Home-2.4G",
                initialPassword = "",
            ),
            trackedTask = null,
            isSubmitting = false,
            dismissRequested = false,
            onSubmit = {},
            onStop = {},
            onDismiss = {},
        )
    }
}

@Preview(name = "连接 Wi-Fi · 任务进行中", showBackground = true, widthDp = 411, heightDp = 891)
@Composable
internal fun ConnectWifiTaskSheetTaskPreview() {
    PreviewSheetHost {
        ConnectWifiTaskSheet(
            content = ConnectWifiSheetContent.Task,
            trackedTask = ConnectionTrackedTask(
                snapshot = TaskSnapshot(
                    taskId = 5,
                    request = TaskStartRequest.connectWifi(
                        input = ConnectWifiTaskInput(
                            type = ConnectWifiTaskType.CONNECT_TO_NETWORK,
                            target = ConnectWifiTarget.TemporaryNetwork(
                                ssid = "ChinaNet-Home-2.4G",
                                password = "abc12345",
                            ),
                        ),
                        config = ConnectWifiTaskConfig(
                            timeoutMillis = 60_000L,
                            failureFlags = ConnectWifiFailureFlags(
                                passwordError = false,
                                handshakeAttemptsExceeded = null,
                                handshakeTimeout = null,
                            ),
                        ),
                    ),
                    state = TaskExecutionState.RUNNING,
                    progress = ConnectWifiTaskProgress(
                        stage = ConnectWifiStage.WPA_HANDSHAKE_2_OF_4,
                    ),
                ),
                logs = TaskLogState(
                    scopeTaskId = 5,
                    lineCount = 4,
                    latestId = 4L,
                    entries = listOf(
                        TaskLogEntry(5, 0, 0, 0L, "开始任务：连接 ChinaNet-Home-2.4G"),
                        TaskLogEntry(5, 1, 1, 1_200L, "已保存临时网络配置"),
                        TaskLogEntry(5, 2, 2, 2_600L, "WPA 握手 1/4 完成"),
                        TaskLogEntry(5, 3, 3, 4_100L, "WPA 握手 2/4 完成"),
                    ),
                ),
            ),
            isSubmitting = false,
            dismissRequested = false,
            onSubmit = {},
            onStop = {},
            onDismiss = {},
        )
    }
}

@Composable
internal fun ConnectWifiTaskSheet(
    content: ConnectWifiSheetContent,
    trackedTask: ConnectionTrackedTask?,
    isSubmitting: Boolean,
    dismissRequested: Boolean,
    onSubmit: (ConnectWifiSheetSubmission) -> Unit,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
    routedSource: (@Composable () -> Unit)? = null,
    routedAddress: (@Composable () -> Unit)? = null,
) {
    /*
     * 内部保存显示状态。
     * 关闭时先让 OverlayBottomSheet 完成退场动画，
     * 然后再通过 onDismissFinished 通知外部移除内容。
     */
    var showSheet by remember {
        mutableStateOf(true)
    }

    LaunchedEffect(dismissRequested) {
        if (dismissRequested) showSheet = false
    }

    /*
     * 配置切换为任务时仍保留配置页及其输入状态，
     * 供 AnimatedContent 完成旧页面退场动画。
     */
    val initialInput = remember {
        content.takeUnless { it is ConnectWifiSheetContent.Task }
    }

    val inputContent = content.takeUnless { it is ConnectWifiSheetContent.Task }
        ?: initialInput

    val formState = remember(inputContent) {
        ConnectWifiConfigurationFormState().apply {
            val initial = (inputContent as? ConnectWifiSheetContent.Network)?.initialPassword.orEmpty()
            password = initial
        }
    }

    val taskContent = content as? ConnectWifiSheetContent.Task
    val snapshot = trackedTask?.snapshot
    val progress = snapshot?.progress as? ConnectWifiTaskProgress
    val taskType = (
        snapshot?.request?.payload as? ConnectWifiTaskPayload
        )?.request?.input?.type ?: when (inputContent) {
        is ConnectWifiSheetContent.Network -> ConnectWifiTaskType.CONNECT_TO_NETWORK
        else -> null
    }

    /*
     * Task 页面刚打开但快照还未加载时，也视为运行中。
     */
    val running = taskContent != null && (
            snapshot == null ||
                    snapshot.state == TaskExecutionState.RUNNING
            )

    val step = when {
        content !is ConnectWifiSheetContent.Task -> {
            ConnectWifiSheetStep.CONFIGURATION
        }

        running -> {
            ConnectWifiSheetStep.RUNNING
        }

        else -> {
            ConnectWifiSheetStep.COMPLETED
        }
    }

    /*
     * 运行中和完成状态映射到同一个 TASK 页面。
     * 因此 RUNNING -> COMPLETED 只会普通重组，
     * 不会再次播放页面滑动或高度切换动画。
     */
    val animatedPage = when (step) {
        ConnectWifiSheetStep.CONFIGURATION -> {
            ConnectWifiAnimatedPage.CONFIGURATION
        }

        ConnectWifiSheetStep.RUNNING,
        ConnectWifiSheetStep.COMPLETED,
            -> {
            ConnectWifiAnimatedPage.TASK
        }
    }

    val bottomPadding = WindowInsets.safeDrawing
        .asPaddingValues()
        .calculateBottomPadding()

    val requestDismiss = {
        showSheet = false
    }

    SingleOverlayBottomSheet(
        show = showSheet,
        title = when {
            content is ConnectWifiSheetContent.Network -> "连接网络"
            taskType != null -> taskType.displayName()
            else -> "连接网络"
        },
        allowDismiss = true,
        enableNestedScroll = true,
        renderInRootScaffold = true,
        onDismissRequest = requestDismiss,
        onDismissFinished = onDismiss,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = bottomPadding + 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            /*
             * fill = false：
             *
             * 内容较少时按实际高度显示；
             * 内容较多时最多占用 Sheet 剩余高度；
             * 底部按钮始终固定，不参与滚动。
             */
            AnimatedContent(
                targetState = animatedPage,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(
                        weight = 1f,
                        fill = false,
                    ),
                contentAlignment = Alignment.TopStart,
                transitionSpec = {
                    val movingForward =
                        targetState.ordinal > initialState.ordinal

                    val enterTransition = slideInHorizontally(
                        animationSpec = tween(
                            durationMillis =
                                PAGE_TRANSITION_DURATION_MILLIS,
                        ),
                    ) { fullWidth ->
                        if (movingForward) {
                            fullWidth
                        } else {
                            -fullWidth
                        }
                    }

                    val exitTransition = slideOutHorizontally(
                        animationSpec = tween(
                            durationMillis =
                                PAGE_TRANSITION_DURATION_MILLIS,
                        ),
                    ) { fullWidth ->
                        if (movingForward) {
                            -fullWidth
                        } else {
                            fullWidth
                        }
                    }

                    (enterTransition togetherWith exitTransition).using(
                        SizeTransform(
                            clip = true,
                        ) { _, _ ->
                            tween(
                                durationMillis =
                                    PAGE_TRANSITION_DURATION_MILLIS,
                            )
                        },
                    )
                },
                label = "ConnectWifiSheetPage",
            ) { page ->
                when (page) {
                    ConnectWifiAnimatedPage.CONFIGURATION -> {
                        inputContent?.let {
                            ConnectWifiConfigurationContent(
                                content = it,
                                formState = formState,
                                routedSource = routedSource,
                                routedAddress = routedAddress,
                            )
                        }
                    }

                    ConnectWifiAnimatedPage.TASK -> {
                        ConnectWifiTaskLogContent(
                            taskId = trackedTask?.snapshot?.taskId,
                            taskType = taskType,
                            running = running,
                            entries = trackedTask
                                ?.logs
                                ?.entries
                                .orEmpty(),
                        )
                    }
                }
            }

            /*
             * 底部操作区在 AnimatedContent 和滚动容器之外。
             */
            ConnectWifiSheetActions(
                step = step,
                progress = progress,
                isSubmitting = isSubmitting,
                formState = formState,
                inputContent = inputContent,
                onSubmit = onSubmit,
                onStop = onStop,
                onDismiss = requestDismiss,
            )
        }
    }
}

@Stable
private class ConnectWifiConfigurationFormState {
    var password by mutableStateOf("")
    var timeout by mutableStateOf("15000")

    /*
     * 默认勾选密码错误。
     */
    var passwordError by mutableStateOf(true)

    var handshakeAttemptsEnabled by mutableStateOf(false)
    var maxHandshakeAttempts by mutableStateOf("1")

    var handshakeTimeoutEnabled by mutableStateOf(false)
    var handshakeTimeout by mutableStateOf("1000")

    var validationMessage by mutableStateOf<String?>(null)

    fun createSubmission(content: ConnectWifiSheetContent): ConnectWifiSheetSubmission? =
        if (content is ConnectWifiSheetContent.Network) createConfig()?.let {
            ConnectWifiSheetSubmission.SaveAndConnect(password, it)
        } else null

    fun createConfig(): ConnectWifiTaskConfig? {
        val totalMillis = timeout.toLongOrNull()
        val maxAttempts = maxHandshakeAttempts.toIntOrNull()
        val handshakeMillis = handshakeTimeout.toLongOrNull()

        validationMessage = when {
            totalMillis == null || totalMillis <= 0L -> {
                "总超时需大于 0"
            }

            handshakeAttemptsEnabled &&
                    (maxAttempts == null || maxAttempts <= 0) -> {
                "最大次数需大于 0"
            }

            handshakeTimeoutEnabled &&
                    (handshakeMillis == null ||
                            handshakeMillis <= 0L) -> {
                "握手超时需大于 0"
            }

            else -> null
        }

        if (validationMessage != null) {
            return null
        }

        return ConnectWifiTaskConfig(
            timeoutMillis = requireNotNull(totalMillis),
            failureFlags = ConnectWifiFailureFlags(
                passwordError = passwordError,
                handshakeAttemptsExceeded = if (
                    handshakeAttemptsEnabled
                ) {
                    HandshakeAttemptsExceededFlag(
                        maxHandshakeAttempts =
                            requireNotNull(maxAttempts),
                    )
                } else {
                    null
                },
                handshakeTimeout = if (
                    handshakeTimeoutEnabled
                ) {
                    HandshakeTimeoutFlag(
                        handshakeStepTimeoutMillis =
                            requireNotNull(handshakeMillis),
                    )
                } else {
                    null
                },
            ),
        )
    }
}

@Composable
private fun ConnectWifiConfigurationContent(
    routedSource: (@Composable () -> Unit)?,
    routedAddress: (@Composable () -> Unit)?,
    content: ConnectWifiSheetContent,
    formState: ConnectWifiConfigurationFormState,
) {
    /*
     * 配置页只有中间表单参与滚动。
     * LazyColumn 内容较少时会按内容高度显示，
     * 超出 Sheet 可用高度后才开始滚动。
     */
    LazyColumn(
        modifier = Modifier
            .fillMaxWidth()
            .scrollEndHaptic()
            .overScrollVertical(),
        contentPadding = PaddingValues(0.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (content is ConnectWifiSheetContent.Network) {
            item(key = "configuration-summary") {
                Text(content.ssid, style = MiuixTheme.textStyles.title3)
            }
            item(key = "network-password") {
                TextField(value = formState.password, onValueChange = {
                    formState.password = it
                    formState.validationMessage = null
                }, label = "密码", singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            if (routedSource != null) item(key = "routed-source") { routedSource() }
            if (routedAddress != null) item(key = "routed-address") { routedAddress() }
            item(
                key = "total-timeout",
            ) {
                NumberField(
                    value = formState.timeout,
                    onValueChange = {
                        formState.timeout = it
                        formState.validationMessage = null
                    },
                    label = "总超时（毫秒）",
                )
            }

            item(
                key = "failure-flags-title",
            ) {
                Text(
                    text = "失败标志",
                    modifier = Modifier.padding(start = 4.dp),
                    color = MiuixTheme.colorScheme.onSurface,
                    style = MiuixTheme.textStyles.subtitle,
                )
            }

            item(
                key = "failure-flags",
            ) {
            /*
             * 三个失败选项合并为同一个 Miuix Card。
             */
                Card(
                    modifier = Modifier.fillMaxWidth(),
                ) {
                FailureFlagRow(
                    title = "密码错误",
                    checked = formState.passwordError,
                    onCheckedChange = {
                        formState.passwordError = it
                    },
                )

                FailureFlagRow(
                    title = "握手超次",
                    checked = formState.handshakeAttemptsEnabled,
                    onCheckedChange = {
                        formState.handshakeAttemptsEnabled = it
                        formState.validationMessage = null
                    },
                )

                AnimatedVisibility(
                    visible =
                        formState.handshakeAttemptsEnabled,
                    enter = expandVertically(
                        animationSpec = tween(
                            durationMillis =
                                EXPAND_DURATION_MILLIS,
                        ),
                        expandFrom = Alignment.Top,
                    ) + fadeIn(
                        animationSpec = tween(
                            durationMillis =
                                EXPAND_DURATION_MILLIS,
                        ),
                    ),
                    exit = shrinkVertically(
                        animationSpec = tween(
                            durationMillis =
                                EXPAND_DURATION_MILLIS,
                        ),
                        shrinkTowards = Alignment.Top,
                    ) + fadeOut(
                        animationSpec = tween(
                            durationMillis =
                                EXPAND_DURATION_MILLIS,
                        ),
                    ),
                ) {
                    NumberField(
                        value =
                            formState.maxHandshakeAttempts,
                        onValueChange = {
                            formState.maxHandshakeAttempts = it
                            formState.validationMessage = null
                        },
                        label = "最大次数",
                        modifier = Modifier.padding(
                            start = 16.dp,
                            end = 16.dp,
                            bottom = 12.dp,
                        ),
                    )
                }

                FailureFlagRow(
                    title = "握手超时",
                    checked = formState.handshakeTimeoutEnabled,
                    onCheckedChange = {
                        formState.handshakeTimeoutEnabled = it
                        formState.validationMessage = null
                    },
                )

                AnimatedVisibility(
                    visible =
                        formState.handshakeTimeoutEnabled,
                    enter = expandVertically(
                        animationSpec = tween(
                            durationMillis =
                                EXPAND_DURATION_MILLIS,
                        ),
                        expandFrom = Alignment.Top,
                    ) + fadeIn(
                        animationSpec = tween(
                            durationMillis =
                                EXPAND_DURATION_MILLIS,
                        ),
                    ),
                    exit = shrinkVertically(
                        animationSpec = tween(
                            durationMillis =
                                EXPAND_DURATION_MILLIS,
                        ),
                        shrinkTowards = Alignment.Top,
                    ) + fadeOut(
                        animationSpec = tween(
                            durationMillis =
                                EXPAND_DURATION_MILLIS,
                        ),
                    ),
                ) {
                    NumberField(
                        value = formState.handshakeTimeout,
                        onValueChange = {
                            formState.handshakeTimeout = it
                            formState.validationMessage = null
                        },
                        label = "单步超时（毫秒）",
                        modifier = Modifier.padding(
                            start = 16.dp,
                            end = 16.dp,
                            bottom = 12.dp,
                        ),
                    )
                }
                }
            }
        }

        formState.validationMessage?.let { message ->
            item(
                key = "validation-message",
            ) {
                Text(
                    text = message,
                    modifier = Modifier.padding(
                        horizontal = 4.dp,
                    ),
                    color = MiuixTheme.colorScheme.error,
                    style = MiuixTheme.textStyles.body2,
                )
            }
        }
    }
}

@Composable
private fun ConnectWifiTaskLogContent(
    taskId: Long?,
    taskType: ConnectWifiTaskType?,
    running: Boolean,
    entries: List<TaskLogEntry>,
) {
    val listState = rememberLazyListState()
    val lastLogId = entries.lastOrNull()?.taskLineId

    /*
     * 新日志到达后直接定位到最后一项。
     * 使用 scrollToItem，不播放滚动动画。
     */
    LaunchedEffect(lastLogId) {
        if (entries.isNotEmpty()) {
            listState.scrollToItem(entries.lastIndex)
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = taskType?.displayName() ?: "连接到网络",
            color = MiuixTheme.colorScheme.onSurface,
            style = MiuixTheme.textStyles.title3,
        )

        Text(
            text = taskId?.let {
                if (running) "任务运行中 · #$it" else "任务已结束 · #$it"
            } ?: "正在载入任务",
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            style = MiuixTheme.textStyles.body2,
        )

        /*
         * 运行和完成状态共用同一个固定高度日志区域。
         */
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .height(TASK_LOG_HEIGHT),
        ) {
            io.github.bszapp.wifitoolbox.ui.component.ImmediateContent(
                targetState = entries,
                contentKey = { it.isEmpty() },
                label = "connect-wifi-task-log",
            ) { visibleEntries ->
            if (visibleEntries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "暂无日志",
                        color = MiuixTheme
                            .colorScheme
                            .onSurfaceVariantSummary,
                        style = MiuixTheme.textStyles.body2,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .scrollEndHaptic()
                        .overScrollVertical(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement =
                        Arrangement.spacedBy(8.dp),
                ) {
                    items(
                        items = visibleEntries,
                        key = {
                            it.taskLineId
                        },
                    ) { entry ->
                        Text(
                            text = entry.text,
                            color =
                                MiuixTheme.colorScheme.onSurface,
                            style = MiuixTheme.textStyles.body2,
                            overflow = TextOverflow.Visible,
                        )
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun ConnectWifiSheetActions(
    step: ConnectWifiSheetStep,
    progress: ConnectWifiTaskProgress?,
    isSubmitting: Boolean,
    formState: ConnectWifiConfigurationFormState,
    inputContent: ConnectWifiSheetContent?,
    onSubmit: (ConnectWifiSheetSubmission) -> Unit,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    when (step) {
        ConnectWifiSheetStep.CONFIGURATION -> {
            Row(
                modifier = Modifier.fillMaxWidth(),
            ) {
                TextButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )

                Spacer(
                    modifier = Modifier.width(20.dp),
                )

                TextButton(
                    text = if (isSubmitting) {
                        "提交中"
                    } else {
                        "连接"
                    },
                    onClick = {
                        if (isSubmitting) {
                            return@TextButton
                        }

                        inputContent
                            ?.let(formState::createSubmission)
                            ?.let(onSubmit)
                    },
                    enabled = !isSubmitting,
                    modifier = Modifier.weight(1f),
                    colors =
                        ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }

        ConnectWifiSheetStep.RUNNING -> {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement =
                    Arrangement.spacedBy(10.dp),
            ) {
                /*
                 * 当前步骤只在运行中显示，
                 * 并固定在停止按钮上方。
                 */
                Text(
                    text = "当前步骤 · ${progress?.stage.displayName()}",
                    modifier = Modifier.padding(
                        horizontal = 4.dp,
                    ),
                    color = MiuixTheme
                        .colorScheme
                        .onSurfaceVariantSummary,
                    style = MiuixTheme.textStyles.body2,
                )

                /*
                 * 运行状态只有停止按钮。
                 */
                TextButton(
                    text = "停止",
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth(),
                    colors =
                        ButtonDefaults.textButtonColorsPrimary(),
                )
            }
        }

        ConnectWifiSheetStep.COMPLETED -> {
            /*
             * 完成状态不再显示当前步骤。
             */
            TextButton(
                text = "关闭",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                colors =
                    ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

@Composable
private fun FailureFlagRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    BasicComponent(
        title = title,
        role = Role.Switch,
        onClick = {
            onCheckedChange(!checked)
        },
        endActions = {
            /*
             * 点击行为由整个 BasicComponent 处理，
             * 避免 Switch 与整行重复触发。
             */
            Switch(
                checked = checked,
                onCheckedChange = null,
            )
        },
    )
}

@Composable
private fun NumberField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    TextField(
        value = value,
        onValueChange = {
            onValueChange(
                it.filter(Char::isDigit),
            )
        },
        modifier = modifier.fillMaxWidth(),
        label = label,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Number,
        ),
        singleLine = true,
    )
}

private fun ConnectWifiStage?.displayName(): String = when (this) {
    ConnectWifiStage.ROUTER_COMMUNICATION -> {
        "与路由器建立通信"
    }

    ConnectWifiStage.WPA_HANDSHAKE_1_OF_4 -> {
        "WPA 握手 1/4"
    }

    ConnectWifiStage.WPA_HANDSHAKE_2_OF_4 -> {
        "WPA 握手 2/4"
    }

    ConnectWifiStage.WPA_HANDSHAKE_3_OF_4 -> {
        "WPA 握手 3/4"
    }

    ConnectWifiStage.WPA_HANDSHAKE_4_OF_4 -> {
        "WPA 握手 4/4"
    }

    ConnectWifiStage.IP_NEGOTIATION -> "获取 IP 地址"

    null -> {
        "加载中"
    }
}

private fun ConnectWifiTaskType.displayName(): String = when (this) {
    ConnectWifiTaskType.USE_SAVED_NETWORK -> "连接到网络"
    ConnectWifiTaskType.CONNECT_TO_NETWORK -> "连接到网络"
}

private const val PAGE_TRANSITION_DURATION_MILLIS = 320
private const val EXPAND_DURATION_MILLIS = 240

private val TASK_LOG_HEIGHT = 240.dp
