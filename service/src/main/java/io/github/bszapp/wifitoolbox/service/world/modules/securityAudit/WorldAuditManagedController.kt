package io.github.bszapp.wifitoolbox.service.world.modules.securityAudit

import io.github.bszapp.wifitoolbox.contract.world.modules.securityAudit.*

import io.github.bszapp.wifitoolbox.service.*
import io.github.bszapp.wifitoolbox.service.world.flow.managed.*

import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONObject
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import kotlinx.coroutines.runBlocking

internal data class ManagedAuditInput(
    val id: String,
    val index: Int,
    val source: String,
    val displayName: String,
    val logSource: String,
    val available: Boolean,
    val supportsWps: Boolean,
)

internal data class ManagedPskAttemptResult(
    val result: ConnectionAttemptResult,
    val durationMillis: Long,
    val configurationPrepared: Boolean,
    val rejectionDescription: String?,
)

internal data class ManagedPinAttemptResult(
    val result: ManagedResult.Wps,
    val durationMillis: Long,
)

internal interface ManagedAuditController : AutoCloseable {
    fun inputs(): List<ManagedAuditInput>
    fun contains(inputId: String): Boolean
    fun validatePasswordEnvironment()
    fun validateWpsEnvironment()
    fun runPsk(inputId: String, ssid: String, password: String, mac: String?, config: PskSecurityAuditConfig,
        sink: ManagedConnectionSink): ManagedPskAttemptResult
    fun runPin(inputId: String, request: JSONObject, timeoutMillis: Long, sink: ManagedConnectionSink,
        onOperation: ((() -> Unit)?) -> Unit,
        onProgress: (WpsHandshakeProgress) -> Unit): ManagedPinAttemptResult
    fun closeUnused(keepInputIds: Set<String>, sink: ManagedConnectionSink)
    fun restoreOrForget(inputId: String, ssid: String, password: String?, sink: ManagedConnectionSink)
}

/** 安全测试模块按每条MANAGED输入线独立持有调度会话。 */
internal class WorldAuditManagedController(
    private val flows: WorldModuleFlows,
    private val androidApi: () -> AndroidApi,
) : ManagedAuditController {
    private inner class InputSession(val connectionUuid: String) {
        val lock = ReentrantLock(true)
    }

    private val sessions = ConcurrentHashMap<String, InputSession>()

    override fun inputs(): List<ManagedAuditInput> =
        managedInputIds().mapIndexedNotNull { index, connectionUuid ->
            runCatching {
                val flow = flows.managedFlow(SecurityAuditInputPort.id, connectionUuid)
                val state = flow.state.value
                ManagedAuditInput(
                    id = connectionUuid,
                    index = index,
                    source = flow.upstreamName,
                    displayName = flow.upstreamName,
                    logSource = flow.upstreamName,
                    available = state.available,
                    supportsWps = state.supportsWps,
                )
            }.getOrNull()
        }

    override fun contains(inputId: String): Boolean =
        inputId in managedInputIds()

    private fun managedInputIds(): List<String> = flows.inputs(SecurityAuditInputPort.id)
        .filter { it.type == FlowType.MANAGED }
        .map { it.id }

    override fun validatePasswordEnvironment() {
        inputs().forEach { input ->
            check(flows.managedFlow(SecurityAuditInputPort.id, input.id).state.value.available) { "MANAGED输入尚未就绪" }
        }
    }

    override fun validateWpsEnvironment() {
        if (inputs().none(ManagedAuditInput::supportsWps)) return
        inputs().filter(ManagedAuditInput::supportsWps).forEach { input ->
            check(flows.managedFlow(SecurityAuditInputPort.id, input.id).state.value.supportsWps) { "所选MANAGED输入不支持WPS" }
        }
    }

    private fun resolve(inputId: String): Pair<ManagedFlow, InputSession> {
        check(contains(inputId)) { "安全测试模块的MANAGED输入已移除" }
        val flow = flows.managedFlow(SecurityAuditInputPort.id, inputId)
        val session = sessions.compute(inputId) { _, existing ->
            when {
                existing == null -> InputSession(inputId)
                existing.connectionUuid == inputId -> existing
                else -> error("MANAGED输入的控制后端已变更")
            }
        } ?: error("无法创建MANAGED控制会话")
        return flow to session
    }

    override fun runPsk(
        inputId: String,
        ssid: String,
        password: String,
        mac: String?,
        config: PskSecurityAuditConfig,
        sink: ManagedConnectionSink,
    ): ManagedPskAttemptResult {
        val callStartedAt = SystemClock.elapsedRealtime()
        val resolveStartedAt = callStartedAt
        val (flow, session) = resolve(inputId)
        val resolveFinishedAt = SystemClock.elapsedRealtime()
        if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
            Log.d(
                "WorldAuditPerfTest",
                "audit.resolve input=$inputId resolveMs=${resolveFinishedAt - resolveStartedAt}",
            )
        }
        val lockStartedAt = SystemClock.elapsedRealtime()
        session.lock.lockInterruptibly()
        val lockAcquiredAt = SystemClock.elapsedRealtime()
        if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
            Log.d(
                "WorldAuditPerfTest",
                "audit.lock input=$inputId waitMs=${lockAcquiredAt - lockStartedAt}",
            )
        }
        try {
            sink.ensureRunning()
            check(contains(inputId)) { "MANAGED输入已变更" }
            val validatedAt = SystemClock.elapsedRealtime()
            if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                Log.d(
                    "WorldAuditPerfTest",
                    "audit.validate input=$inputId validationMs=${validatedAt - lockAcquiredAt}",
                )
            }
            val started = SystemClock.elapsedRealtime()
            val connection = config.connection
            val operationCreateStartedAt = SystemClock.elapsedRealtime()
            val operation = flow.execute(ManagedCommand.Connect(ManagedConnectRequest(
                mode = ManagedConnectionMode.NEW,
                ssid = ssid,
                credential = password,
                localMac = mac,
                timeoutMillis = connection.timeoutMillis,
                handshakeTimeoutMillis = connection.failureFlags.handshakeTimeout?.handshakeStepTimeoutMillis,
                maxHandshakeAttempts = connection.failureFlags.handshakeAttemptsExceeded?.maxHandshakeAttempts,
                passwordError = connection.failureFlags.passwordError,
                handshakeOnly = true,
                retainConnection = false,
                retainConfiguration = true,
            )))
            val operationCreatedAt = SystemClock.elapsedRealtime()
            if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                Log.d(
                    "WorldAuditPerfTest",
                    "audit.operation input=$inputId createMs=${operationCreatedAt - operationCreateStartedAt}",
                )
            }
            var eventCount = 0
            var logCount = 0
            var progressCount = 0
            var firstEventAt = 0L
            var lastEventAt = 0L
            val result = runBlocking {
                operation.awaitEvents { event ->
                    val now = SystemClock.elapsedRealtime()
                    if (firstEventAt == 0L) firstEventAt = now
                    lastEventAt = now
                    eventCount++
                    when (event) {
                        is ManagedEvent.Log -> logCount++
                        is ManagedEvent.ConnectionProgress -> progressCount++
                        is ManagedEvent.WpsProgress -> Unit
                    }
                    eventSink(sink, event)
                }
            }
            val completedAt = SystemClock.elapsedRealtime()
            if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                Log.d(
                    "WorldAuditPerfTest",
                    "audit.await input=$inputId outcome=${result.outcome} waitMs=${completedAt - operationCreatedAt} " +
                        "firstEventMs=${if (firstEventAt == 0L) -1 else firstEventAt - operationCreatedAt} " +
                        "lastEventMs=${if (lastEventAt == 0L) -1 else lastEventAt - operationCreatedAt} " +
                        "events=$eventCount logs=$logCount progress=$progressCount",
                )
            }
            return ManagedPskAttemptResult(
                result = result.outcome.toAttemptResult(),
                durationMillis = completedAt - started,
                configurationPrepared = result.configurationPrepared,
                rejectionDescription = result.rejectionDescription,
            )
        } catch (error: Throwable) {
            if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                Log.d(
                    "WorldAuditPerfTest",
                    "audit.failure input=$inputId totalMs=${SystemClock.elapsedRealtime() - callStartedAt} " +
                        "type=${error.javaClass.simpleName} message=${error.message.orEmpty().replace('\n', ' ')}",
                )
            }
            throw error
        } finally {
            if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                Log.d(
                    "WorldAuditPerfTest",
                    "audit.release input=$inputId totalMs=${SystemClock.elapsedRealtime() - callStartedAt}",
                )
            }
            session.lock.unlock()
        }
    }

    override fun runPin(
        inputId: String,
        request: JSONObject,
        timeoutMillis: Long,
        sink: ManagedConnectionSink,
        onOperation: ((() -> Unit)?) -> Unit,
        onProgress: (WpsHandshakeProgress) -> Unit,
    ): ManagedPinAttemptResult {
        val (flow, session) = resolve(inputId)
        check(flow.state.value.supportsWps) { "所选MANAGED输入不支持WPS" }
        session.lock.lockInterruptibly()
        try {
            sink.ensureRunning()
            val started = android.os.SystemClock.elapsedRealtime()
            val operation = flow.execute(ManagedCommand.Wps(ManagedWpsRequest(
                mode = ManagedWpsMode.PIN,
                targetMac = request.optionalString("mac"),
                pin = request.optionalString("pin"),
                localMac = request.optionalString("localMac"),
                completeProtocol = request.optBoolean("completeProtocol", true),
                excludeMacs = request.optJSONArray("excludeMacs")?.let { values ->
                    (0 until values.length()).map(values::getString)
                }.orEmpty(),
                timeoutMillis = timeoutMillis,
            )))
            var completed = false
            onOperation(operation::cancel)
            try {
                val result = runBlocking { operation.awaitEvents { eventSink(sink, it, onProgress) } }
                completed = true
                return ManagedPinAttemptResult(result, android.os.SystemClock.elapsedRealtime() - started)
            } finally {
                onOperation(null)
                if (!completed) operation.cancel()
            }
        } finally {
            session.lock.unlock()
        }
    }

    override fun closeUnused(keepInputIds: Set<String>, sink: ManagedConnectionSink) {
        sessions.entries.filter { it.key !in keepInputIds }.forEach { (key, value) ->
            sessions.remove(key, value)
        }
    }

    override fun restoreOrForget(inputId: String, ssid: String, password: String?, sink: ManagedConnectionSink) {
        val (_, session) = resolve(inputId)
        session.lock.withLock {
            sink.ensureRunning()
            if (password != null) {
                if (password.isEmpty()) androidApi().saveOpenWifiNetwork(ssid)
                else androidApi().saveWifiNetwork(ssid, password)
            } else androidApi().forgetManagedNetwork(ssid)
        }
    }

    override fun close() {
        sessions.clear()
    }

    private fun eventSink(
        sink: ManagedConnectionSink,
        event: ManagedEvent,
        onProgress: (WpsHandshakeProgress) -> Unit = {},
    ) {
        sink.ensureRunning()
        when (event) {
            is ManagedEvent.Log -> sink.log(event.text)
            is ManagedEvent.ConnectionProgress -> {
                event.value.stage?.let(sink::updateConnectionStage)
            }
            is ManagedEvent.WpsProgress -> onProgress(event.value)
        }
    }
}

private fun JSONObject.optionalString(name: String): String? =
    if (!has(name) || isNull(name)) null else getString(name).takeIf(String::isNotBlank)

private fun ManagedConnectionOutcome.toAttemptResult() = when (this) {
    ManagedConnectionOutcome.SUCCESS -> ConnectionAttemptResult.SUCCESS
    ManagedConnectionOutcome.FAILED -> ConnectionAttemptResult.FAILED
    ManagedConnectionOutcome.TIMEOUT -> ConnectionAttemptResult.TIMEOUT
    ManagedConnectionOutcome.REJECTED -> ConnectionAttemptResult.REJECTED
    ManagedConnectionOutcome.ERROR -> ConnectionAttemptResult.ERROR
}
