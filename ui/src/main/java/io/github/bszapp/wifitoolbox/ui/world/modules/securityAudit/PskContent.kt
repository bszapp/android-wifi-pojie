package io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage as ConnectWifiStage
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionFailureConditions
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedHandshakeAttemptsCondition
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedHandshakeTimeoutCondition
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.VerticalAlignBottom
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.bszapp.wifitoolbox.contract.task.*
import io.github.bszapp.wifitoolbox.contract.settings.AuditLogPanelConfig
import io.github.bszapp.wifitoolbox.contract.AppControllerProvider
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditTrackedTask
import io.github.bszapp.wifitoolbox.ui.component.SingleOverlayBottomSheet
import io.github.bszapp.wifitoolbox.ui.component.RawLogView
import io.github.bszapp.wifitoolbox.ui.component.WeakPasswordResult
import io.github.bszapp.wifitoolbox.ui.component.LegacyTabRow
import io.github.bszapp.wifitoolbox.ui.model.*
import io.github.bszapp.wifitoolbox.ui.navigation.LocalNavigator
import io.github.bszapp.wifitoolbox.ui.navigation.Route
import io.github.bszapp.wifitoolbox.ui.theme.LocalEnableBlur
import io.github.bszapp.wifitoolbox.ui.util.BlurredBar
import io.github.bszapp.wifitoolbox.ui.util.rememberBlurBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.text.style.TextOverflow
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToLong

@Composable
fun PskSecurityAuditSheets(model: PskSecurityAuditUiState) {
    val form by model.sheet.collectAsStateWithLifecycle()
    val dictionaries by model.dictionaries.collectAsStateWithLifecycle()
    val history by model.history.collectAsStateWithLifecycle()
    val auditTasks by model.auditTasks.collectAsStateWithLifecycle()
    val managedSources by model.availableManagedSources.collectAsStateWithLifecycle()
    val sharedSources = auditTasks.filter { it.snapshot.state == TaskExecutionState.RUNNING }
        .flatMap { it.records }.filterIsInstance<AuditRecord.Dictionary>()
        .filter { it.active }.distinctBy { it.groupId ?: it.id }
    val safeBottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    val maxHeight = LocalConfiguration.current.screenHeightDp.dp * .8f
    SingleOverlayBottomSheet(
        show = form.show, title = when (form.page) {
            PskSecurityAuditSheetPage.TYPE -> "创建安全测试任务"
            PskSecurityAuditSheetPage.CONFIGURATION -> "安全测试运行行为"
            PskSecurityAuditSheetPage.DICTIONARIES -> "选择字典"
            PskSecurityAuditSheetPage.DETAIL -> "弱密码检测详情"
            PskSecurityAuditSheetPage.SAVED -> "已保存的网络"
            PskSecurityAuditSheetPage.RECOVERY -> "未完成的弱密码检测"
            PskSecurityAuditSheetPage.MANUAL -> "手动输入网络名称"
        }, onDismissRequest = model::dismiss
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            LazyColumn(
                Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 8.dp)
            ) {
                when (form.page) {
                    PskSecurityAuditSheetPage.TYPE -> item {
                        Text(form.ssid, style = MiuixTheme.textStyles.subtitle)
                        Text("任务类型", style = MiuixTheme.textStyles.subtitle)
                        Card(Modifier.fillMaxWidth()) {
                            AuditChoice("弱密码检测", false, { model.selectTaskType(AuditRecordKind.DICTIONARY) }, "使用字典尝试网络密码")
                            AuditChoice("PIN检测", false, { model.selectTaskType(AuditRecordKind.WPS) }, "检查WPS弱PIN和随机数缺陷")
                        }
                    }
                    PskSecurityAuditSheetPage.CONFIGURATION -> item {
                        UnifiedAuditConfiguration(form.config, model::changeConfig, managedSources)
                    }

                    PskSecurityAuditSheetPage.DICTIONARIES -> {
                        item {
                            Text(form.ssid, style = MiuixTheme.textStyles.subtitle)
                            AuditDisclosure("字典处理规则",
                                "可选择多个普通字典。按选择顺序合并，去除空白、重复和少于八个字符的密码。")
                        }
                        if (sharedSources.isNotEmpty()) {
                            item {
                                Text("使用已有测试的字典", style = MiuixTheme.textStyles.subtitle)
                            }
                            items(sharedSources, key = { "shared-${it.id}" }) { source ->
                                Card(Modifier.fillMaxWidth()) {
                                    BasicComponent(
                                        title = source.ssid,
                                        summary = "已尝试 ${source.poolCompleted ?: source.completed} 项，共 ${source.total} 项",
                                        onClick = { model.selectSharedSource(source.id) },
                                        endActions = {
                                            RadioButton(
                                                selected = form.sharedSourceRecordId == source.id,
                                                onClick = { model.selectSharedSource(source.id) })
                                        })
                                }
                            }
                            item {
                                Text(
                                    "或选择新的普通字典",
                                    style = MiuixTheme.textStyles.subtitle
                                )
                            }
                        }
                        if (form.busy) item { Text("加载中") }
                        else if (dictionaries.isEmpty()) item { Text("请先在资源管理中添加普通字典。") }
                        items(dictionaries.sortedBy { resource ->
                            form.selectedIds.indexOf(resource.id).takeIf { it >= 0 }
                                ?: Int.MAX_VALUE
                        }, key = { it.id }) { resource ->
                            Card(Modifier.fillMaxWidth()) {
                                AuditChoice(
                                    resource.name ?: resource.id,
                                    resource.id in form.selectedIds,
                                    { model.selectDictionary(resource.id) },
                                    resource.description
                                )
                            }
                        }
                        item {
                            Text(
                                "可尝试密码 ${form.candidateCount} 项",
                                style = MiuixTheme.textStyles.subtitle
                            )
                            AuditSlider("同时运行", form.taskCount.toLong(), 1, 8, 1, "项") {
                                model.changeTaskCount(it.toInt())
                            }
                            AuditDisclosure("多项测试", "各项测试独立排队，共用选中的密码字典。")
                            var expanded by rememberSaveable { mutableStateOf(false) }
                            TextButton(
                                if (expanded) "收起处理日志" else "展开处理日志",
                                onClick = { expanded = !expanded })
                            AnimatedVisibility(expanded) {
                                Column {
                                    form.preparationLog.forEach {
                                        Text(
                                            it,
                                            style = MiuixTheme.textStyles.footnote1
                                        )
                                    }
                                }
                            }
                        }
                    }

                    PskSecurityAuditSheetPage.MANUAL -> item {
                        TextField(
                            value = form.ssid,
                            onValueChange = model::changeSsid,
                            label = "SSID",
                            singleLine = true
                        )
                    }

                    PskSecurityAuditSheetPage.SAVED -> item {
                        Text("发现已保存密码", style = MiuixTheme.textStyles.subtitle)
                        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp)) {
                            Text(form.ssid, style = MiuixTheme.textStyles.subtitle)
                            Text("密码", style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                            Text(form.savedPassword ?: "未读取到密码", style = MiuixTheme.textStyles.body1)
                        }
                        TextButton(
                            "直接尝试",
                            model::useSavedPassword,
                            Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.textButtonColorsPrimary()
                        )
                        TextButton(
                            "重新运行",
                            model::rerunAfterSaved,
                            Modifier.fillMaxWidth()
                        )
                    }

                    PskSecurityAuditSheetPage.RECOVERY -> item {
                        val previous = history.filterIsInstance<AuditHistoryRecord.Dictionary>()
                            .firstOrNull { it.id == form.recordId }
                        Text("发现未完成的历史", style = MiuixTheme.textStyles.subtitle)
                        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp)) {
                            Text(form.ssid, style = MiuixTheme.textStyles.subtitle)
                            Text("已尝试 ${previous?.completed ?: 0} 项，共 ${previous?.total ?: 0} 项",
                                style = MiuixTheme.textStyles.body2)
                        }
                        TextButton(
                            "继续测试",
                            { previous?.let { model.resumeHistory(it.id) } },
                            Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.textButtonColorsPrimary()
                        )
                        TextButton(
                            "重新选择字典",
                            model::chooseDictionaries,
                            Modifier.fillMaxWidth()
                        )
                    }

                    PskSecurityAuditSheetPage.DETAIL -> {
                        val record = history.filterIsInstance<AuditHistoryRecord.Dictionary>()
                            .firstOrNull { it.ssid == form.ssid }
                        if (record == null) item { Text("暂无记录") }
                        else {
                            item { Text(record.ssid, style = MiuixTheme.textStyles.title3) }
                            item { AuditRecordDetails(record) }
                            if (record.password == null && record.completed < record.total) item {
                                TextButton(
                                    "从此记录继续",
                                    { model.resumeHistory(record.id) },
                                    Modifier.fillMaxWidth()
                                )
                            }
                            record.password?.let { password ->
                                item {
                                    WeakPasswordResult(
                                        record.id,
                                        record.dictionaryPosition?.toLong(),
                                        password
                                    )
                                }
                            }
                        }
                    }

                }
                form.message?.let { message ->
                    item {
                        Text(
                            message,
                            style = MiuixTheme.textStyles.body2
                        )
                    }
                }
                if (form.page == PskSecurityAuditSheetPage.DICTIONARIES) {
                    if (form.saved && !form.useSavedPassword) item {
                        Text(
                            "系统API控制流参与评估时会更新此网络的保存配置。每轮结束保留配置；停止、字典耗尽或执行异常时删除，成功时保留。不恢复测试前的密码。",
                            style = MiuixTheme.textStyles.body2,
                        )
                    }
                    item {
                        val activeRecords = auditTasks.filter { it.snapshot.state == TaskExecutionState.RUNNING }
                            .flatMap { it.records }.count { it is AuditRecord.Dictionary && it.active }
                        if (activeRecords > 0) Text("当前有 $activeRecords 项正在测试",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                }
            }
            // 配置页修改即时生效，不再提供关闭/应用按钮；拖拽或返回即可关闭。
            if (form.page != PskSecurityAuditSheetPage.CONFIGURATION) Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TextButton("关闭", onClick = model::dismiss, modifier = Modifier.weight(1f))
                when (form.page) {
                    PskSecurityAuditSheetPage.DICTIONARIES -> TextButton(
                        if (form.busy) "准备中" else "运行",
                        onClick = model::requestRun,
                        enabled = !form.busy && form.candidateCount > 0,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.textButtonColorsPrimary()
                    )

                    PskSecurityAuditSheetPage.DETAIL -> Unit
                    PskSecurityAuditSheetPage.SAVED, PskSecurityAuditSheetPage.RECOVERY -> Unit
                    PskSecurityAuditSheetPage.MANUAL -> TextButton(
                        "下一步", model::selectManualNetwork,
                        Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary()
                    )

                    PskSecurityAuditSheetPage.CONFIGURATION -> Unit
                    PskSecurityAuditSheetPage.TYPE -> Unit
                }
            }
            Spacer(Modifier.height(safeBottom))
        }
    }

}

@Composable
internal fun AuditChoice(
    title: String,
    checked: Boolean,
    onClick: () -> Unit,
    summary: String? = null
) {
    BasicComponent(title = title, summary = summary, onClick = onClick, endActions = {
        Checkbox(if (checked) ToggleableState.On else ToggleableState.Off, onClick = onClick)
    })
}

@Composable
internal fun AuditDisclosure(title: String, detail: String) {
    var expanded by rememberSaveable(title) { mutableStateOf(false) }
    TextButton(if (expanded) "收起$title" else "了解$title", onClick = { expanded = !expanded })
    AnimatedVisibility(expanded) {
        Text(detail, style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
}

@Composable
internal fun UnifiedAuditConfiguration(
    config: PskSecurityAuditConfig,
    onChange: (PskSecurityAuditConfig) -> Unit,
    managedSources: List<String>? = null,
) {
    val connection = config.connection
    val flags = connection.failureFlags
    val failureIndex = when {
        flags.handshakeAttemptsExceeded != null -> 2
        flags.handshakeTimeout != null -> 1
        else -> 0
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (managedSources != null) {
            val selectedCount = managedSources.count { it !in config.managedSourceBlacklist }
            AuditSectionHeader(
                title = "控制流",
                tip = "选择参与并发调度的managed控制流，未选中的线路不会分配任务。新增线路默认启用。",
                trailing = {
                    if (managedSources.isNotEmpty()) {
                        Text(
                            text = "已选$selectedCount/${managedSources.size}",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        if (managedSources.size > 1) {
                            val allSelected = selectedCount == managedSources.size
                            Text(
                                text = if (allSelected) "反选" else "全选",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable {
                                        val nextBlacklist = if (allSelected) {
                                            managedSources.distinct()
                                        } else {
                                            emptyList()
                                        }
                                        onChange(config.copy(managedSourceBlacklist = nextBlacklist))
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                    }
                },
            )
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.secondaryContainer),
                insideMargin = PaddingValues(12.dp),
            ) {
                if (managedSources.isEmpty()) {
                    Text(
                        text = "暂无可用managed控制流",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                } else {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        managedSources.forEach { source ->
                            val selected = source !in config.managedSourceBlacklist
                            AuditFilterChip(
                                label = source,
                                selected = selected,
                                onClick = {
                                    val blacklist = if (selected) {
                                        config.managedSourceBlacklist + source
                                    } else {
                                        config.managedSourceBlacklist - source
                                    }
                                    onChange(config.copy(managedSourceBlacklist = blacklist.distinct()))
                                },
                            )
                        }
                    }
                }
            }
        }

        AuditSectionHeader(
            title = "通用调度",
            tip = "弱密码检测和PIN检测共用这里的时间上限、重试冷却与MAC策略。",
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.secondaryContainer),
        ) {
            AuditSliderPreference(
                title = "单次超时",
                value = connection.timeoutMillis,
                min = 1000L,
                max = 15000L,
                step = 500L,
                format = { "${it}ms" },
                onCommit = { onChange(config.copy(connection = connection.copy(timeoutMillis = it))) },
            )
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            AuditSliderPreference(
                title = "重试冷却",
                value = config.cooldownBaseMillis,
                min = 0L,
                max = 8000L,
                step = 500L,
                format = { if (it == 0L) "关闭" else "${it}ms" },
                onCommit = { onChange(config.copy(cooldownBaseMillis = it)) },
            )
            HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "MAC策略",
                    style = MiuixTheme.textStyles.headline1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                TabRowWithContour(
                    tabs = listOf("设备MAC", "异常更换", "每次更换"),
                    selectedTabIndex = config.macMode.ordinal,
                    onTabSelected = { onChange(config.copy(macMode = PskSecurityAuditMacMode.entries[it])) },
                    height = 36.dp,
                    minWidth = 72.dp,
                    maxWidth = 120.dp,
                    colors = TabRowDefaults.tabRowColors(
                        backgroundColor = MiuixTheme.colorScheme.surfaceContainer,
                        selectedBackgroundColor = MiuixTheme.colorScheme.primary,
                        contentColor = MiuixTheme.colorScheme.onSurfaceSecondary,
                        selectedContentColor = MiuixTheme.colorScheme.onPrimary,
                    ),
                )
            }
            AnimatedVisibility(visible = config.macMode == PskSecurityAuditMacMode.ON_FAILURE) {
                Column {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    AuditSliderPreference(
                        title = "更换阈值",
                        value = config.macChangeThreshold.toLong(),
                        min = 1L,
                        max = 5L,
                        step = 1L,
                        format = { "连续${it}次" },
                        onCommit = { onChange(config.copy(macChangeThreshold = it.toInt())) },
                    )
                }
            }
        }

        AuditSectionHeader(
            title = "弱密码判定",
            tip = "设置弱密码检测中提前判定当前密码错误并切换下一个候选的条件。",
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.secondaryContainer),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TabRowWithContour(
                    tabs = listOf("密码错误", "握手超时", "握手超次"),
                    selectedTabIndex = failureIndex,
                    onTabSelected = {
                        onChange(config.copy(connection = connection.copy(failureFlags = when (it) {
                            0 -> ManagedConnectionFailureConditions(true, null, null)
                            1 -> ManagedConnectionFailureConditions(false, null,
                                ManagedHandshakeTimeoutCondition(config.handshakeTimeoutMillis))
                            else -> ManagedConnectionFailureConditions(false,
                                ManagedHandshakeAttemptsCondition(config.maxHandshakeAttempts), null)
                        })))
                    },
                    height = 36.dp,
                    minWidth = 72.dp,
                    maxWidth = 120.dp,
                    colors = TabRowDefaults.tabRowColors(
                        backgroundColor = MiuixTheme.colorScheme.surfaceContainer,
                        selectedBackgroundColor = MiuixTheme.colorScheme.primary,
                        contentColor = MiuixTheme.colorScheme.onSurfaceSecondary,
                        selectedContentColor = MiuixTheme.colorScheme.onPrimary,
                    ),
                )
            }
            AnimatedVisibility(visible = failureIndex == 1) {
                Column {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    AuditSliderPreference(
                        title = "握手超时",
                        value = flags.handshakeTimeout?.handshakeStepTimeoutMillis ?: 1500L,
                        min = 500L,
                        max = 5000L,
                        step = 250L,
                        format = { "${it}ms" },
                        onCommit = {
                            onChange(config.copy(
                                handshakeTimeoutMillis = it,
                                connection = connection.copy(
                                    failureFlags = flags.copy(
                                        handshakeTimeout = ManagedHandshakeTimeoutCondition(it),
                                    ),
                                ),
                            ))
                        },
                    )
                }
            }
            AnimatedVisibility(visible = failureIndex == 2) {
                Column {
                    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    AuditSliderPreference(
                        title = "最大握手次数",
                        value = (flags.handshakeAttemptsExceeded?.maxHandshakeAttempts ?: 1).toLong(),
                        min = 1L,
                        max = 5L,
                        step = 1L,
                        format = { "${it}次" },
                        onCommit = {
                            onChange(config.copy(
                                maxHandshakeAttempts = it.toInt(),
                                connection = connection.copy(
                                    failureFlags = flags.copy(
                                        handshakeAttemptsExceeded = ManagedHandshakeAttemptsCondition(it.toInt()),
                                    ),
                                ),
                            ))
                        },
                    )
                }
            }
        }

        AuditSectionHeader(
            title = "诊断",
            tip = "开启后在任务详情中保留完整的连接与握手日志，便于排查异常。",
        )
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.secondaryContainer),
        ) {
            SwitchPreference(
                title = "详细日志",
                summary = "记录完整连接与握手过程",
                checked = config.detailedLogging,
                onCheckedChange = { onChange(config.copy(detailedLogging = it)) },
            )
        }
    }
}

@Composable
private fun AuditSectionHeader(
    title: String,
    tip: String,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    var showTip by rememberSaveable(title) { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SmallTitle(
                text = title,
                insideMargin = PaddingValues(start = 4.dp, top = 6.dp, end = 4.dp, bottom = 6.dp),
            )
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = "查看说明",
                tint = if (showTip) MiuixTheme.colorScheme.primary
                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier
                    .size(24.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { showTip = !showTip }
                    .padding(4.dp),
            )
            Spacer(Modifier.weight(1f))
            if (trailing != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    content = trailing,
                )
            }
        }
        AnimatedVisibility(visible = showTip) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
                shape = RoundedCornerShape(10.dp),
                color = MiuixTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
            ) {
                Text(
                    text = tip,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun AuditFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val backgroundColor = if (selected) {
        MiuixTheme.colorScheme.tertiaryContainer
    } else {
        MiuixTheme.colorScheme.surfaceContainer
    }
    val borderColor = if (selected) {
        MiuixTheme.colorScheme.primary.copy(alpha = 0.48f)
    } else {
        MiuixTheme.colorScheme.outline.copy(alpha = 0.55f)
    }
    val contentColor = if (selected) {
        MiuixTheme.colorScheme.onTertiaryContainer
    } else {
        MiuixTheme.colorScheme.onSurfaceSecondary
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = backgroundColor,
        contentColor = contentColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = 32.dp)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
            }
            Text(
                text = label,
                style = MiuixTheme.textStyles.footnote1,
                color = contentColor,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AuditSliderPreference(
    title: String,
    value: Long,
    min: Long,
    max: Long,
    step: Long,
    format: (Long) -> String,
    onCommit: (Long) -> Unit,
) {
    var draft by remember(value) { mutableLongStateOf(value) }
    SliderPreference(
        title = title,
        value = draft.toFloat(),
        valueText = format(draft),
        valueRange = min.toFloat()..max.toFloat(),
        steps = ((max - min) / step - 1).toInt().coerceAtLeast(0),
        hapticEffect = SliderDefaults.SliderHapticEffect.Step,
        onValueChange = { raw ->
            draft = ((raw / step).roundToLong() * step).coerceIn(min, max)
        },
        onValueChangeFinished = {
            if (draft != value) onCommit(draft)
        },
    )
}

@Composable
internal fun AuditSlider(
    title: String, value: Long, min: Long, max: Long, step: Long, unit: String,
    valueText: String? = null, onChange: (Long) -> Unit
) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, style = MiuixTheme.textStyles.body2)
            Text(
                valueText ?: if (unit == "ms") "${value}毫秒" else "$value$unit",
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary
            )
        }
        Slider(
            value = value.toFloat(), onValueChange = { onChange((it / step).roundToLong() * step) },
            valueRange = min.toFloat()..max.toFloat(), steps = ((max - min) / step - 1).toInt()
        )
    }
}

@Composable
fun AuditNetworkProgress(records: List<AuditRecord.Dictionary>, onStopRecord: (String) -> Unit,
    onInspectRecord: ((String) -> Unit)? = null) {
    var lastRecords by remember { mutableStateOf(records) }
    if (records.isNotEmpty()) lastRecords = records
    AnimatedVisibility(
        visible = records.isNotEmpty(),
        enter = expandVertically(),
        exit = shrinkVertically()
    ) {
        val members = lastRecords
        val newest = members.maxByOrNull { it.updatedAt } ?: return@AnimatedVisibility
        val statistics = members.maxBy { it.groupElapsedMillis }
        val completed = members.maxOf { it.poolCompleted ?: it.completed }
        val sharedPool = newest.groupId != null
        Column(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f, fill = false), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (members.size == 1) newest.state.label(newest.kind)
                        else "${members.count { it.active }}项测试中",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (members.size > 1) {
                        Text(
                            if (sharedPool) "共享池" else "独立池",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(start = 6.dp),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    statistics.groupAverageAttemptMillis?.takeIf { it > 0 }?.let { cost ->
                        Text(
                            "${60000 / cost}/m",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(start = 6.dp),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                if (members.size == 1 && newest.active) {
                    Text(
                        "停止",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(start = 10.dp)
                            .clickable { onStopRecord(newest.id) },
                    )
                }
            }
            if (newest.state == PskSecurityAuditNetworkState.QUEUED || newest.total <= 0) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.22f)),
                )
            } else {
                LinearProgressIndicator(
                    progress = completed.toFloat() / newest.total,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val status = newest.runStatus()
                Row(Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("已试$completed/${newest.total}", style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    if (status.isNotEmpty()) {
                        Text(status, style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
                val cost = statistics.groupAverageAttemptMillis?.takeIf { it > 0 }
                val remainingMillis = cost?.times((newest.total - completed).coerceAtLeast(0))
                Text(
                    if (remainingMillis != null) {
                        "预计剩余${formatAuditDuration(remainingMillis)}"
                    } else "计算剩余时间",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 8.dp),
                    maxLines = 1,
                    softWrap = false)
            }
            if (members.size > 1) {
                members.forEachIndexed { index, record ->
                    val status = record.runStatus()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f, fill = false), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("第${index + 1}项", style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = if (onInspectRecord != null) Modifier.clickable {
                                    onInspectRecord(record.id)
                                } else Modifier)
                            if (status.isNotEmpty()) {
                                Text(status, style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = if (onInspectRecord != null) Modifier.clickable {
                                        onInspectRecord(record.id)
                                    } else Modifier)
                            }
                        }
                        if (record.active) {
                            Text(
                                "停止",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier
                                    .padding(start = 10.dp)
                                    .clickable { onStopRecord(record.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AuditRecord.Dictionary.runStatus(): String = when (state) {
    PskSecurityAuditNetworkState.CONNECTING ->
        stage?.label() ?: "正在连接路由器"
    PskSecurityAuditNetworkState.QUEUED -> "排队等待可用网卡"
    PskSecurityAuditNetworkState.COOLDOWN -> "冷却中，${auditCooldownRemainingLabel(nextAttemptAt)}"
    else -> state.label()
}

@Composable
private fun AuditRecordDetails(record: AuditHistoryRecord.Dictionary) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(record.historySummary(), style = MiuixTheme.textStyles.subtitle)
        Text("记录时间：${timestamp(record.updatedAt)}", style = MiuixTheme.textStyles.body2)
        Text("已试 ${record.completed} 项，共 ${record.total} 项", style = MiuixTheme.textStyles.body2)
        Text("总用时：${formatAuditDuration(record.groupElapsedMillis)}", style = MiuixTheme.textStyles.body2)
        record.groupAverageAttemptMillis?.let {
            if (it > 0) Text("${60000 / it}/m", style = MiuixTheme.textStyles.body2)
        }
    }
}

@Composable
fun PskSecurityAuditTaskSheet(
    task: SecurityAuditTrackedTask?, onStop: () -> Unit, onDismiss: () -> Unit,
    config: PskSecurityAuditConfig = PskSecurityAuditConfig(),
    logPanel: AuditLogPanelConfig = AuditLogPanelConfig(),
    onDetailedLoggingChanged: (Boolean) -> Unit = {},
    onLogPanelChanged: (AuditLogPanelConfig) -> Unit = {},
    onClearLogPanel: () -> Unit = {},
) {
    var show by rememberSaveable(task?.snapshot?.taskId) { mutableStateOf(true) }
    val running = task?.snapshot?.state == TaskExecutionState.RUNNING
    val safeBottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding()
    SingleOverlayBottomSheet(
        show = show, title = "安全测试",
        onDismissRequest = { show = false }, onDismissFinished = onDismiss
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * .8f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                when {
                    task == null -> "空闲"
                    running -> "运行中"
                    else -> "已结束"
                },
                style = MiuixTheme.textStyles.subtitle,
            )
            AuditTaskLogView(
                task = task,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                logPanel = logPanel,
                onLogPanelChanged = onLogPanelChanged,
                detailedLogging = config.detailedLogging,
                onDetailedLoggingChanged = onDetailedLoggingChanged,
                onClearLogPanel = onClearLogPanel,
            )
            if (running) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text("停止任务")
                }
            }
            Spacer(Modifier.height(safeBottom))
        }
    }
}

@Composable
internal fun AuditTaskLogView(
    task: SecurityAuditTrackedTask?,
    modifier: Modifier = Modifier,
    logPanel: AuditLogPanelConfig = AuditLogPanelConfig(),
    onLogPanelChanged: (AuditLogPanelConfig) -> Unit = {},
    detailedLogging: Boolean? = null,
    onDetailedLoggingChanged: (Boolean) -> Unit = {},
    onClearLogPanel: () -> Unit = {},
) {
    val context = LocalContext.current
    val softWrap = logPanel.softWrap
    val autoScroll = logPanel.autoScroll
    val listState = rememberLazyListState()
    val allEntries = task?.logs?.entries.orEmpty()
    val minIndex = task?.logPanelMinIndex ?: 0L
    val entries = remember(allEntries, minIndex) {
        val match = allEntries.binarySearchBy(minIndex) { it.taskLineId }
        val start = if (match >= 0) match else -match - 1
        allEntries.subList(start, allEntries.size)
    }
    LaunchedEffect(autoScroll, task?.snapshot?.taskId, task?.logs?.generation, minIndex, softWrap, logPanel.fontSizeSp) {
        if (autoScroll && entries.isNotEmpty()) listState.animateScrollToItem(entries.size)
    }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(entries.size.toString() + "项", modifier = Modifier.weight(1f),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            if (detailedLogging != null) Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("详细日志", style = MiuixTheme.textStyles.footnote1)
                Switch(checked = detailedLogging, onCheckedChange = onDetailedLoggingChanged)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            AuditLogAction(Icons.AutoMirrored.Rounded.WrapText, if (softWrap) "关闭自动换行" else "启用自动换行",
                selected = softWrap) { onLogPanelChanged(logPanel.copy(softWrap = !softWrap)) }
            AuditLogAction(Icons.Rounded.VerticalAlignBottom, if (autoScroll) "关闭自动滚动" else "启用自动滚动",
                selected = autoScroll) { onLogPanelChanged(logPanel.copy(autoScroll = !autoScroll)) }
            AuditLogAction(Icons.Rounded.ContentCopy, "复制当前可见日志", enabled = entries.isNotEmpty()) {
                copyAuditLogs(context, entries.joinToString("\n", transform = TaskLogEntry::text))
            }
            AuditLogAction(Icons.Rounded.DeleteSweep, "清空当前可见日志", enabled = entries.isNotEmpty(),
                onClick = onClearLogPanel)
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .border(1.dp, MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = .25f))) {
            key(task?.snapshot?.taskId) {
                RawLogView(
                    entries = entries,
                    text = TaskLogEntry::text,
                    listState = listState,
                    softWrap = softWrap,
                    fontSizeSp = logPanel.fontSizeSp,
                    onFontSizeChanged = { onLogPanelChanged(logPanel.copy(fontSizeSp = it)) },
                    showLineNumbers = true,
                    topPadding = 8.dp,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun AuditLogAction(
    icon: ImageVector,
    description: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(40.dp)) {
        Icon(icon, description, modifier = Modifier.size(22.dp),
            tint = when {
                !enabled -> MiuixTheme.colorScheme.onSurface.copy(alpha = .38f)
                selected -> MiuixTheme.colorScheme.primary
                else -> MiuixTheme.colorScheme.onSurface
            })
    }
}

private fun copyAuditLogs(context: Context, text: String) {
    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .setPrimaryClip(ClipData.newPlainText("安全测试日志", text))
    Toast.makeText(context, "已复制当前可见日志", Toast.LENGTH_SHORT).show()
}

@Composable
fun PskSecurityAuditHistoryScreen(
    route: Route.PskSecurityAuditHistory,
    controller: IWorldController,
    showConfirmation: (String, String, suspend () -> Unit) -> Unit,
) {
    val application = LocalContext.current.applicationContext as android.app.Application
    val scope = rememberCoroutineScope()
    val commands = io.github.bszapp.wifitoolbox.ui.world.rememberWorldCommands()
    val client = remember(controller, route.module) {
        SecurityAuditClient(controller, route.module)
    }
    val taskController = remember(client, application, scope) {
        client.tasks(application, AppControllerProvider.get().settings, scope) { failure ->
            commands.report(failure as? Exception ?: IllegalStateException(failure.message, failure))
        }
    }
    DisposableEffect(taskController) { onDispose(taskController::close) }
    val model = remember(taskController, application, scope) {
        PskSecurityAuditUiState(
            application,
            taskController,
            MutableStateFlow(emptyList()),
            MutableStateFlow<SavedWifiList?>(null),
            MutableStateFlow(emptyList()),
            scope,
        )
    }
    val history by model.history.collectAsStateWithLifecycle()
    PskSecurityAuditHistoryContent(
        history = history,
        onInspect = { record ->
            if (record is AuditHistoryRecord.Dictionary) model.inspect(record.id)
            else model.inspectWps(record.id)
        },
        onDelete = { record ->
            showConfirmation(
                "删除历史记录",
                "删除 ${record.ssid} 的这条弱密码检测记录？",
            ) { model.deleteHistory(record.id) }
        },
    )
    PskSecurityAuditSheets(model)
    WpsAuditSheets(model)
    commands.FailureDialog()
}

@Composable
fun PskSecurityAuditHistoryContent(
    history: List<AuditHistoryRecord>,
    onInspect: (AuditHistoryRecord) -> Unit,
    onDelete: (AuditHistoryRecord) -> Unit,
) {
    val navigator = LocalNavigator.current
    val sorted = remember(history) {
        history.sortedWith(compareByDescending<AuditHistoryRecord> { it.password != null }
            .thenByDescending { it.updatedAt })
    }
    val scroll = MiuixScrollBehavior()
    val backdrop = rememberBlurBackdrop(LocalEnableBlur.current)
    Scaffold(
        topBar = {
            BlurredBar(backdrop) {
                TopAppBar(
                    title = "安全测试历史",
                    color = if (backdrop != null) Color.Transparent else MiuixTheme.colorScheme.surface,
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ArrowBack,
                                "返回"
                            )
                        }
                    },
                    scrollBehavior = scroll
                )
            }
        },
        contentWindowInsets = WindowInsets.systemBars.add(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Horizontal)
    ) { padding ->
        Box(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .scrollEndHaptic()
                    .overScrollVertical()
                    .nestedScroll(scroll.nestedScrollConnection)
                    .padding(horizontal = 12.dp),
                contentPadding = PaddingValues(
                    top = padding.calculateTopPadding() + 12.dp,
                    bottom = WindowInsets.safeDrawing.asPaddingValues()
                        .calculateBottomPadding() + 12.dp
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp), overscrollEffect = null
            ) {
                if (sorted.isEmpty()) item { Text("暂无安全测试历史") }
                items(
                    sorted,
                    key = { if (it is AuditHistoryRecord.Dictionary) "dictionary-${it.ssid}" else "wps-${it.id}" }) { record ->
                    Card(Modifier.fillMaxWidth()) {
                        BasicComponent(
                            onClick = { onInspect(record) }, endActions = {
                                IconButton(onClick = { onDelete(record) }) {
                                    Icon(Icons.Rounded.DeleteOutline, "删除历史")
                                }
                            }) {
                            Text(record.ssid.ifEmpty { "隐藏网络" }, style = MiuixTheme.textStyles.subtitle)
                            Text(if (record.kind == AuditRecordKind.WPS) "PIN检测" else "弱密码检测",
                                style = MiuixTheme.textStyles.footnote1)
                            Text(record.historySummary(), style = MiuixTheme.textStyles.body2)
                            Text(timestamp(record.updatedAt), style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        }
                    }
                }
            }
        }
    }
}

internal fun timestamp(value: Long) =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(value))

internal fun formatAuditDuration(millis: Long): String {
    // 旧版时间格式：不足1分钟为「<1m」，其余按「Xd Xh Xm」拼接。
    val totalMinutes = millis.coerceAtLeast(0) / 60000
    if (totalMinutes < 1) return "<1m"
    val days = totalMinutes / (24 * 60)
    val hours = (totalMinutes % (24 * 60)) / 60
    val minutes = totalMinutes % 60
    val parts = mutableListOf<String>()
    if (days > 0) parts.add("${days}d")
    if (hours > 0 || days > 0) parts.add("${hours}h")
    parts.add("${minutes}m")
    return parts.joinToString(" ")
}

/** 倒计时只在界面刷新，剩余不足一秒时向上取整。 */
@Composable
internal fun auditCooldownRemainingLabel(nextAttemptAt: Long?): String {
    val deadline = nextAttemptAt ?: return "等待重试"
    var now by remember(deadline) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(deadline) {
        while (now < deadline) {
            delay((deadline - now).coerceIn(1L, 1000L))
            now = System.currentTimeMillis()
        }
    }
    val remaining = (deadline - now).coerceAtLeast(0)
    val seconds = remaining / 1000 + if (remaining % 1000 > 0) 1 else 0
    return "剩余${seconds}秒"
}

internal fun PskSecurityAuditNetworkState.label(kind: AuditRecordKind = AuditRecordKind.DICTIONARY) =
    when (this) {
        PskSecurityAuditNetworkState.UNSCHEDULED -> "无调度"
        PskSecurityAuditNetworkState.QUEUED -> "排队中"
        PskSecurityAuditNetworkState.CONNECTING -> if (kind == AuditRecordKind.WPS) "握手中" else "测试中"
        PskSecurityAuditNetworkState.COOLDOWN -> "冷却中"
        PskSecurityAuditNetworkState.SUCCEEDED -> if (kind == AuditRecordKind.WPS) "取得密码" else "发现弱密码"
        PskSecurityAuditNetworkState.EXHAUSTED -> if (kind == AuditRecordKind.WPS) "已结束" else "字典已耗尽"
        PskSecurityAuditNetworkState.STOPPED -> "已停止"
    }

internal fun wpsPhaseLabel(phase: WpsSecurityAuditPhase) = when (phase) {
    WpsSecurityAuditPhase.FAIRY_DUST -> "仙尘阶段"
    WpsSecurityAuditPhase.FIRST_HALF -> "前四位枚举"
    WpsSecurityAuditPhase.SECOND_HALF -> "后三位枚举"
    WpsSecurityAuditPhase.DONE -> "已结束"
}

internal fun AuditHistoryRecord.historySummary(): String = when (this) {
    is AuditHistoryRecord.Dictionary -> when {
        password != null -> "发现弱密码"
        completed >= total -> "字典已耗尽"
        else -> "已试 $completed 项，共 $total 项"
    }

    is AuditHistoryRecord.Wps -> if (password != null) "取得密码" else "${wpsPhaseLabel(phase)}，已记录进度"
}

private fun ConnectWifiStage.label() = when (this) {
    ConnectWifiStage.ROUTER_COMMUNICATION -> "与路由器建立通信"
    ConnectWifiStage.WPA_HANDSHAKE_1_OF_4 -> "握手第一步"
    ConnectWifiStage.WPA_HANDSHAKE_2_OF_4 -> "握手第二步"
    ConnectWifiStage.WPA_HANDSHAKE_3_OF_4 -> "握手第三步"
    ConnectWifiStage.WPA_HANDSHAKE_4_OF_4 -> "握手第四步"
    ConnectWifiStage.IP_NEGOTIATION -> "获取 IP 地址"
}
