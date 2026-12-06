package io.github.bszapp.wifitoolbox.service.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.task.TaskLogTransport
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*
import io.github.bszapp.wifitoolbox.contract.wifilist.SavedWifiList
import io.github.bszapp.wifitoolbox.service.FlowCommandResult
import io.github.bszapp.wifitoolbox.service.WorldRuntime
import io.github.bszapp.wifitoolbox.service.world.modules.WorldServiceModule

internal object SecurityAuditServiceModule : WorldServiceModule {
    override val contract = SecurityAuditModule

    override fun instance(runtime: WorldRuntime): WorldServiceModule = SecurityAuditRuntime(runtime)
}

internal interface SecurityAuditService : WorldServiceModule {
    fun auditTasks(): WorldAuditTasks
    fun prepare(world: String, module: Long)
}

private class SecurityAuditRuntime(private val runtime: WorldRuntime) : SecurityAuditService {
    override val contract = SecurityAuditModule
    private val auditTasks = WorldAuditTasks(
        router = runtime.router,
        flows = runtime.flows,
        terminals = runtime.terminalManager(),
        androidApi = runtime::androidService,
        scanResults = { module -> runtime.scanState(runtime.router.id, module).results },
        logs = runtime::taskLogs,
        reportError = runtime::report,
    )

    override fun auditTasks(): WorldAuditTasks = auditTasks

    override fun prepare(world: String, module: Long) {
        check(runtime.router.securityAuditReady(world, module)) { "漏洞检测模块未进入AUDIT配方" }
    }

    override fun activitySummary(): String? = auditTasks.activitySummary()

    override fun setContainerAvailable(available: Boolean) {
        if (!available) auditTasks.stopAll()
    }

    override fun detachInvalid() = auditTasks.detachInvalid()
    override fun close() = auditTasks.close()

    override fun scanState(runtime: WorldRuntime, world: String, module: Long): WorldScan =
        runtime.consumerScanState(world, module)

    override fun scan(runtime: WorldRuntime, world: String, module: Long): FlowCommandResult =
        runtime.scanConsumer(world, module)

    override fun actionLabel(action: WorldAction): String? =
        if (action == SecurityAuditScanAction) "扫描" else null

    override fun logsAction(action: WorldAction): Boolean = action != SecurityAuditScanAction

    override fun action(runtime: WorldRuntime, world: String, module: Long, action: WorldAction,
        argument: String, value: String): Boolean {
        if (action != SecurityAuditScanAction) return false
        val result = scan(runtime, world, module)
        check(result.success) { result.message ?: "扫描失败" }
        return true
    }

    override fun removed(runtime: WorldRuntime, module: Long) {
        auditTasks.remove(module)
    }

    override fun request(
        runtime: WorldRuntime,
        world: String,
        module: Long,
        request: Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor? = when (request) {
        is SecurityAuditRunPasswords -> {
            prepare(world, module)
            val dictionary = requireNotNull(attachment) { "弱密码检测请求缺少字典附件" }
            PagedDataTransport.encode(SecurityAuditLong(
                auditTasks.runPasswords(world, module, request.request, dictionary, request.taskCount),
            ))
        }
        is SecurityAuditJoinPasswords -> {
            require(attachment == null) { "共享候选池请求不接受附件" }
            prepare(world, module)
            PagedDataTransport.encode(SecurityAuditLong(
                auditTasks.joinPasswords(world, module, request.request, request.taskCount),
            ))
        }
        is SecurityAuditRunPins -> {
            require(attachment == null) { "PIN检测请求不接受附件" }
            prepare(world, module)
            PagedDataTransport.encode(SecurityAuditLong(
                auditTasks.runPins(world, module, request.request),
            ))
        }
        is SecurityAuditReadCurrentTask -> PagedDataTransport.encode(
            SecurityAuditLong(auditTasks.current(world, module)),
        )
        is SecurityAuditReadTaskIds -> PagedDataTransport.encode(
            SecurityAuditLongs(auditTasks.taskIds(world, module, request.offset)),
        )
        is SecurityAuditReadTask -> PagedDataTransport.encode(
            auditTasks.snapshot(world, module, request.taskId),
        )
        is SecurityAuditReadRecords -> PagedDataTransport.encode(
            auditTasks.records(world, module, request.taskId, request.fromIndex),
        )
        is SecurityAuditReadLogRange -> PagedDataTransport.encode(
            auditTasks.range(world, module, request.taskId).let {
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
                world,
                module,
                request.taskId,
                request.fromIdInclusive,
                request.toIdInclusive,
            ),
        )
        is SecurityAuditStopTask -> PagedDataTransport.encode(
            SecurityAuditBoolean(auditTasks.stop(world, module, request.taskId)),
        )
        is SecurityAuditUpdateTask -> PagedDataTransport.encode(
            SecurityAuditBoolean(auditTasks.update(world, module, request.taskId, request.update)),
        )
        is SecurityAuditReadScan -> PagedDataTransport.encode(scanState(runtime, world, module))
        is SecurityAuditReadManagedInputs -> PagedDataTransport.encode(
            SecurityAuditManagedInputs(runtime.managedInputStates(world, module)),
        )
        is SecurityAuditReadSavedNetworks -> PagedDataTransport.encode(
            SavedWifiList(runtime.savedWifiConfigurations()),
        )
        is SecurityAuditRequestScan -> {
            val result = scan(runtime, world, module)
            PagedDataTransport.encode(SecurityAuditScanResult(result.message.takeUnless { result.success }))
        }
        else -> null
    }
}
