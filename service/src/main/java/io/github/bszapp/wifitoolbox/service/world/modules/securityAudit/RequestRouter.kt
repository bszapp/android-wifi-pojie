package io.github.bszapp.wifitoolbox.service.world.modules.securityAudit

import android.net.wifi.WifiConfiguration
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.task.TaskLogTransport
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*
import io.github.bszapp.wifitoolbox.service.FlowCommandResult

/** 安全测试业务圈的请求路由；宿主生命周期与流接入留在 Interface.kt。 */
internal class SecurityAuditRequestRouter(
    private val auditTasks: WorldAuditTasks,
    private val prepare: () -> Unit,
    private val scanState: () -> WorldScan,
    private val scan: () -> FlowCommandResult,
    private val managedInputStates: () -> List<WorldManagedInputState>,
    private val savedWifiConfigurations: () -> List<WifiConfiguration>,
) {
    fun handle(
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? = when (request) {
        is SecurityAuditRunPasswords -> {
            prepare()
            val dictionary = requireNotNull(attachment) { "弱密码检测请求缺少字典附件" }
            PagedDataTransport.encode(SecurityAuditLong(
                auditTasks.runPasswords(request.request, dictionary, request.taskCount),
            ))
        }
        is SecurityAuditJoinPasswords -> {
            require(attachment == null) { "共享候选池请求不接受附件" }
            prepare()
            PagedDataTransport.encode(SecurityAuditLong(
                auditTasks.joinPasswords(request.request, request.taskCount),
            ))
        }
        is SecurityAuditRunPins -> {
            require(attachment == null) { "PIN检测请求不接受附件" }
            prepare()
            PagedDataTransport.encode(SecurityAuditLong(
                auditTasks.runPins(request.request),
            ))
        }
        is SecurityAuditReadCurrentTask -> PagedDataTransport.encode(
            SecurityAuditLong(auditTasks.current()),
        )
        is SecurityAuditReadTaskIds -> PagedDataTransport.encode(
            SecurityAuditLongs(auditTasks.taskIds(request.offset)),
        )
        is SecurityAuditReadTask -> PagedDataTransport.encode(
            auditTasks.snapshot(request.taskId),
        )
        is SecurityAuditReadRecords -> PagedDataTransport.encode(
            auditTasks.records(request.taskId, request.fromIndex),
        )
        is SecurityAuditReadLogRange -> PagedDataTransport.encode(
            auditTasks.range(request.taskId).let {
                SecurityAuditLongs(longArrayOf(
                    it.generation,
                    it.oldestAvailableId,
                    it.latestId,
                    it.lineCount.toLong(),
                ))
            },
        )
        is SecurityAuditReadLogs -> TaskLogTransport.encode(
            auditTasks.logs(
                request.taskId,
                request.fromIdInclusive,
                request.toIdInclusive,
            ),
        )
        is SecurityAuditStopTask -> PagedDataTransport.encode(
            SecurityAuditBoolean(auditTasks.stop(request.taskId)),
        )
        is SecurityAuditUpdateTask -> PagedDataTransport.encode(
            SecurityAuditBoolean(auditTasks.update(request.taskId, request.update)),
        )
        is SecurityAuditReadScan -> PagedDataTransport.encode(scanState())
        is SecurityAuditReadManagedInputs -> PagedDataTransport.encode(
            SecurityAuditManagedInputs(managedInputStates()),
        )
        is SecurityAuditReadSavedNetworks -> PagedDataTransport.encode(
            SavedWifiList(savedWifiConfigurations()),
        )
        is SecurityAuditRequestScan -> {
            val result = scan()
            PagedDataTransport.encode(SecurityAuditScanResult(result.message.takeUnless { result.success }))
        }
        else -> null
    }
}
