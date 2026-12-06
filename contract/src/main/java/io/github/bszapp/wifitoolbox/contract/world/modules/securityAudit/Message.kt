package io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdateRequest
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import kotlinx.parcelize.Parcelize

@Parcelize
data class SecurityAuditRunPasswords(
    val request: TaskStartRequest,
    val taskCount: Int,
) : Parcelable

@Parcelize
data class SecurityAuditJoinPasswords(
    val request: TaskStartRequest,
    val taskCount: Int,
) : Parcelable

@Parcelize
data class SecurityAuditRunPins(val request: TaskStartRequest) : Parcelable

@Parcelize
class SecurityAuditReadCurrentTask : Parcelable

@Parcelize
data class SecurityAuditReadTaskIds(val offset: Int) : Parcelable

@Parcelize
data class SecurityAuditReadTask(val taskId: Long) : Parcelable

@Parcelize
data class SecurityAuditReadRecords(val taskId: Long, val fromIndex: Int) : Parcelable

@Parcelize
data class SecurityAuditReadLogRange(val taskId: Long) : Parcelable

@Parcelize
data class SecurityAuditReadLogs(
    val taskId: Long,
    val fromIdInclusive: Long,
    val toIdInclusive: Long,
) : Parcelable

@Parcelize
data class SecurityAuditStopTask(val taskId: Long) : Parcelable

@Parcelize
data class SecurityAuditUpdateTask(
    val taskId: Long,
    val update: TaskUpdateRequest,
) : Parcelable

@Parcelize
class SecurityAuditReadScan : Parcelable

@Parcelize
class SecurityAuditReadManagedInputs : Parcelable

@Parcelize
class SecurityAuditReadSavedNetworks : Parcelable

@Parcelize
class SecurityAuditRequestScan : Parcelable

@Parcelize
data class SecurityAuditLong(val value: Long) : Parcelable

@Parcelize
data class SecurityAuditLongs(val values: LongArray) : Parcelable

@Parcelize
data class SecurityAuditBoolean(val value: Boolean) : Parcelable

@Parcelize
data class SecurityAuditManagedInputs(
    val values: List<WorldManagedInputState>,
) : Parcelable

@Parcelize
data class SecurityAuditScanResult(val error: String?) : Parcelable
