package io.github.bszapp.wifitoolbox.ui.world

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.LogicMatch
import io.github.bszapp.wifitoolbox.contract.world.WorldConfiguration
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun WorldSettingsDialog(
    configuration: WorldConfiguration,
    busy: Boolean,
    onDismiss: () -> Unit,
    onApply: (WorldConfiguration) -> Unit,
) {
    var draft by rememberSaveable(configuration) { mutableStateOf(configuration) }
    var limit by rememberSaveable(configuration) {
        mutableStateOf((configuration as? WorldConfiguration.Valve)?.limit?.toString().orEmpty())
    }
    val validLimit = limit.isEmpty() || (limit.toIntOrNull() ?: -1) >= 0
    val title = when (configuration) {
        is WorldConfiguration.Filter -> "允许通过的类型"
        is WorldConfiguration.Valve -> "单向阀需求限额"
        is WorldConfiguration.Generator -> "逻辑发生器"
        is WorldConfiguration.Calculator -> "逻辑计算器真值表"
    }
    WindowDialog(show = true, title = title, onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (val value = draft) {
                is WorldConfiguration.Filter -> TypeOptions(value.types) { draft = value.copy(types = it) }
                is WorldConfiguration.Valve -> {
                    TextField(
                        value = limit,
                        onValueChange = { limit = it },
                        label = "每个输入数据流的需求限额",
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                    )
                    Text(
                        text = if (validLimit) "留空表示不限额，填0表示不申请供给" else "请输入有效的非负整数",
                        style = MiuixTheme.textStyles.footnote1,
                        color = if (validLimit) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.error,
                    )
                }
                is WorldConfiguration.Generator -> {
                    TabRow(
                        tabs = listOf("任意", "全部", "严格"),
                        selectedTabIndex = value.match.ordinal,
                        onTabSelected = { draft = value.copy(match = LogicMatch.entries[it]) },
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    )
                    Text(
                        text = when (value.match) {
                            LogicMatch.ANY -> "输入含任意一种选中类型时输出逻辑流"
                            LogicMatch.ALL -> "输入含全部选中类型时输出逻辑流"
                            LogicMatch.EXACT -> "输入类型与选中类型完全相同时输出逻辑流"
                        },
                        style = MiuixTheme.textStyles.footnote1,
                    )
                    TypeOptions(value.types) { draft = value.copy(types = it) }
                }
                is WorldConfiguration.Calculator -> TruthTable(value) { draft = it }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(text = "取消", onClick = onDismiss, modifier = Modifier.weight(1f))
                TextButton(
                    text = "应用",
                    modifier = Modifier.weight(1f),
                    enabled = !busy && validLimit,
                    onClick = {
                        val updated = if (draft is WorldConfiguration.Valve) {
                            WorldConfiguration.Valve(limit.toIntOrNull())
                        } else draft
                        onApply(updated)
                    },
                )
            }
        }
    }
}

@Composable
private fun TypeOptions(types: Set<FlowType>, onChange: (Set<FlowType>) -> Unit) {
    FlowType.entries.forEach { type ->
        CheckboxPreference(
            title = type.label,
            checked = type in types,
            onCheckedChange = { checked -> onChange(if (checked) types + type else types - type) },
            insideMargin = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun TruthTable(value: WorldConfiguration.Calculator, onChange: (WorldConfiguration.Calculator) -> Unit) {
    Row(Modifier.fillMaxWidth()) {
        listOf("输入A", "输入B", "输出C", "输出D").forEach {
            Text(it, modifier = Modifier.weight(1f), textAlign = TextAlign.Center, style = MiuixTheme.textStyles.body2)
        }
    }
    value.rows.forEachIndexed { index, row ->
        val a = index / 2
        val b = index % 2
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(a.toString(), modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
            Text(b.toString(), modifier = Modifier.weight(1f), textAlign = TextAlign.Center)
            listOf("C" to row.c, "D" to row.d).forEach { (output, checked) ->
                Box(
                    Modifier.weight(1f).height(48.dp)
                        .semantics { contentDescription = "A为$a，B为$b，输出$output" }
                        .toggleable(checked, role = Role.Checkbox) { next ->
                            val rows = value.rows.toMutableList()
                            rows[index] = if (output == "C") row.copy(c = next) else row.copy(d = next)
                            onChange(value.copy(rows = rows))
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Checkbox(state = ToggleableState(checked), onClick = null)
                }
            }
        }
    }
}
