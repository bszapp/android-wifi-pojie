package io.github.bszapp.wifitoolbox.ui.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import io.github.bszapp.wifitoolbox.contract.task.TaskExecutionState
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.SecurityAuditTrackedTask
import io.github.bszapp.wifitoolbox.ui.model.MergedWifiGroup
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListAction
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListItemExtension
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListLabel
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListPageExtension
import io.github.bszapp.wifitoolbox.ui.widget.wifilist.WifiListStatus

internal fun securityAuditWifiListExtension(
    model: PskSecurityAuditUiState,
    tasks: List<SecurityAuditTrackedTask>,
    history: List<AuditHistoryRecord>,
): WifiListPageExtension {
    val runningRecords = tasks.asSequence()
        .filter { it.snapshot.state == TaskExecutionState.RUNNING }
        .flatMap { it.records.asSequence() }
        .filter { it.active }
        .toList()
    val latestRecords = tasks.maxByOrNull { it.snapshot.taskId }?.records.orEmpty()
    val successfulPools = latestRecords.asSequence()
        .filterIsInstance<AuditRecord.Dictionary>()
        .filter { it.state == PskSecurityAuditNetworkState.SUCCEEDED }
        .map { it.ssid to (it.groupId ?: it.id) }
        .toSet()
    val results = latestRecords.filter { record ->
        when (record.state) {
            PskSecurityAuditNetworkState.SUCCEEDED -> record.password != null
            PskSecurityAuditNetworkState.ERROR -> true
            PskSecurityAuditNetworkState.STOPPED -> record !is AuditRecord.Dictionary ||
                (record.ssid to (record.groupId ?: record.id)) !in successfulPools
            else -> false
        }
    }.groupBy { it.ssid }.mapValues { (_, values) -> values.maxBy { it.updatedAt } }

    return object : WifiListPageExtension {
        override val prioritizedNetworkIds = runningRecords.map(AuditRecord::ssid).distinct()
        override val bottomAction = WifiListAction(
            text = "手动输入网络名称",
            icon = Icons.Outlined.PlayArrow,
            onClick = model::manualNetwork,
        )

        override fun item(group: MergedWifiGroup): WifiListItemExtension {
            val dictionaryGroups = runningRecords.filterIsInstance<AuditRecord.Dictionary>()
                .filter { it.ssid == group.ssid }
                .groupBy { it.groupId ?: it.id }
                .values
                .filter { members -> members.any { it.active } }
            val pinRecords = runningRecords.filterIsInstance<AuditRecord.Wps>()
                .filter { it.ssid == group.ssid }
            val active = dictionaryGroups.isNotEmpty() || pinRecords.isNotEmpty()
            val result = results[group.ssid]
            val primary = WifiListAction(
                text = when {
                    !active -> "运行"
                    pinRecords.size + dictionaryGroups.size > 1 -> "停止全部"
                    else -> "停止"
                },
                icon = if (active) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
                onClick = {
                    if (active) {
                        pinRecords.forEach { model.stopRecord(it.id) }
                        if (dictionaryGroups.isNotEmpty()) model.stopDictionaryNetwork(group.ssid)
                    } else {
                        model.openNetwork(group.ssid, group.savedWifiList.isNotEmpty())
                    }
                },
            )
            return WifiListItemExtension(
                labels = if (history.any { it.ssid == group.ssid }) {
                    listOf(WifiListLabel("history", "有历史"))
                } else emptyList(),
                status = result?.let {
                    WifiListStatus(
                        text = when (it.state) {
                            PskSecurityAuditNetworkState.SUCCEEDED -> "连接成功：${it.password}"
                            PskSecurityAuditNetworkState.STOPPED -> "执行中断(index=${it.lastAttemptIndex})"
                            else -> "执行异常，请查看输出"
                        },
                        positive = it.state == PskSecurityAuditNetworkState.SUCCEEDED,
                    )
                },
                primaryAction = primary,
                menuActions = if (active) listOf(WifiListAction(
                    text = "追加任务",
                    icon = Icons.Outlined.PlayArrow,
                    onClick = { model.openNetwork(group.ssid, group.savedWifiList.isNotEmpty(), append = true) },
                )) else emptyList(),
                footer = if (active) ({
                    if (pinRecords.isNotEmpty()) WpsAuditInlines(records = pinRecords) { model.stopRecord(it.id) }
                    if (dictionaryGroups.isNotEmpty()) DictionaryAuditInlineGroups(
                        groups = dictionaryGroups,
                        onStopGroup = { model.stopGroup(group.ssid, it) },
                        onAddMember = model::addMember,
                        onRemoveMember = model::stopRecord,
                    )
                }) else null,
            )
        }
    }
}
