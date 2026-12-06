@file:JvmName("SecurityAuditTaskContract")

package io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.TaskRequestPayload
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import io.github.bszapp.wifitoolbox.contract.task.TaskUpdatePayload
import kotlinx.parcelize.Parcelize

@Parcelize
data class SecurityAuditProgress(
    val revision: Long,
    val networkCount: Int,
    val config: PskSecurityAuditConfig,
    val pinConfig: WpsSecurityAuditConfig,
    val windows: List<String> = emptyList(),
) : TaskProgress()

@Parcelize
data class PskSecurityAuditProgress(
    val revision: Long,
    val networkCount: Int,
    val config: PskSecurityAuditConfig,
    val windows: List<String> = emptyList(),
) : TaskProgress()

@Parcelize
data class WpsSecurityAuditProgress(
    val revision: Long,
    val networkCount: Int,
    val config: WpsSecurityAuditConfig,
) : TaskProgress()

@Parcelize
data class SecurityAuditRequest(
    val config: PskSecurityAuditConfig,
    val pinConfig: WpsSecurityAuditConfig,
) : TaskRequestPayload()

@Parcelize
data class PskSecurityAuditRequest(
    val input: PskSecurityAuditTaskInput,
) : TaskRequestPayload()

@Parcelize
data class WpsSecurityAuditRequest(
    val input: WpsSecurityAuditTaskInput,
) : TaskRequestPayload()

@Parcelize
data class PskSecurityAuditRemove(
    val ssid: String,
    val mac: String? = null,
) : TaskUpdatePayload()

@Parcelize
data class PskSecurityAuditStopRecord(
    val recordId: String,
) : TaskUpdatePayload()

@Parcelize
data class PskSecurityAuditStopGroup(
    val ssid: String,
    val groupId: String,
) : TaskUpdatePayload()

@Parcelize
data class PskSecurityAuditConfigure(
    val config: PskSecurityAuditConfig,
) : TaskUpdatePayload()

@Parcelize
data class WpsSecurityAuditAdd(
    val targets: List<WpsSecurityAuditTarget>,
) : TaskUpdatePayload()

@Parcelize
data class WpsSecurityAuditConfigure(
    val config: WpsSecurityAuditConfig,
) : TaskUpdatePayload()

fun wpsSecurityAuditStartRequest(input: WpsSecurityAuditTaskInput) = TaskStartRequest(
    payload = WpsSecurityAuditRequest(input),
)
