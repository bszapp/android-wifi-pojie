package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.task.PskSecurityAuditConfig
import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.service.task.old.ConnectionAttemptResult
import io.github.bszapp.wifitoolbox.service.task.old.ManagedConnectionSink
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONObject

internal data class ManagedAuditInput(
    val id: Long,
    val index: Int,
    val source: String,
    val displayName: String,
    val logSource: String,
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
    fun contains(inputId: Long): Boolean
    fun validatePasswordEnvironment()
    fun validateWpsEnvironment()
    fun runPsk(inputId: Long, ssid: String, password: String, mac: String?, config: PskSecurityAuditConfig,
        sink: ManagedConnectionSink): ManagedPskAttemptResult
    fun runPin(inputId: Long, request: JSONObject, timeoutMillis: Long, sink: ManagedConnectionSink,
        onProgress: (WpsHandshakeProgress) -> Unit): ManagedPinAttemptResult
    fun closeUnused(keepInputIds: Set<Long>, sink: ManagedConnectionSink)
    fun restoreOrForget(inputId: Long, ssid: String, password: String?, sink: ManagedConnectionSink)
}

/** 漏洞检测模块按每条MANAGED输入线独立持有调度会话。 */
internal class WorldAuditManagedController(
    private val module: Long,
    private val router: WorldRouter,
    private val managed: WorldManagedConnections,
) : ManagedAuditController {
    private inner class InputSession(val route: ManagedRoute) {
        val lock = ReentrantLock(true)
    }

    private val sessions = ConcurrentHashMap<Long, InputSession>()

    override fun inputs(): List<ManagedAuditInput> = router.auditInputs(router.id, module).map { input ->
        ManagedAuditInput(
            id = input.wire,
            index = input.index,
            source = input.route.name,
            displayName = "输入${input.index + 1}（${input.route.name}）",
            logSource = input.route.name,
            supportsWps = input.route.supportsWps,
        )
    }

    override fun contains(inputId: Long): Boolean = router.auditInput(router.id, module, inputId) != null

    override fun validatePasswordEnvironment() {
        inputs().forEach { input ->
            val route = requireNotNull(router.auditInput(router.id, module, input.id)).route
            check(managed.state(route) != null) { "MANAGED输入尚未就绪" }
        }
    }

    override fun validateWpsEnvironment() {
        if (inputs().none(ManagedAuditInput::supportsWps)) return
        inputs().filter(ManagedAuditInput::supportsWps).forEach { input ->
            val route = requireNotNull(router.auditInput(router.id, module, input.id)).route
            check(managed.capabilities(route).supportsWps) { "所选MANAGED输入不支持WPS" }
        }
    }

    private fun resolve(inputId: Long): Pair<ManagedInput, InputSession> {
        val input = router.auditInput(router.id, module, inputId)
            ?: error("漏洞检测模块的MANAGED输入已移除")
        val session = sessions.compute(inputId) { _, existing ->
            when {
                existing == null -> InputSession(input.route)
                existing.route == input.route -> existing
                else -> error("MANAGED输入的控制后端已变更")
            }
        } ?: error("无法创建MANAGED控制会话")
        return input to session
    }

    override fun runPsk(
        inputId: Long,
        ssid: String,
        password: String,
        mac: String?,
        config: PskSecurityAuditConfig,
        sink: ManagedConnectionSink,
    ): ManagedPskAttemptResult {
        val (input, session) = resolve(inputId)
        session.lock.lockInterruptibly()
        try {
            sink.ensureRunning()
            check(router.auditInput(router.id, module, inputId)?.route == input.route) { "MANAGED输入已变更" }
            val started = android.os.SystemClock.elapsedRealtime()
            val connection = config.connection
            val result = managed.execute(input.route, ManagedRequest.Connect(ManagedConnectRequest(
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
            )), eventSink(sink)) as ManagedResult.Connection
            return ManagedPskAttemptResult(
                result = result.outcome.toAttemptResult(),
                durationMillis = android.os.SystemClock.elapsedRealtime() - started,
                configurationPrepared = result.configurationPrepared,
                rejectionDescription = result.rejectionDescription,
            )
        } finally {
            session.lock.unlock()
        }
    }

    override fun runPin(
        inputId: Long,
        request: JSONObject,
        timeoutMillis: Long,
        sink: ManagedConnectionSink,
        onProgress: (WpsHandshakeProgress) -> Unit,
    ): ManagedPinAttemptResult {
        val (input, session) = resolve(inputId)
        check(input.route.supportsWps) { "所选MANAGED输入不支持WPS" }
        session.lock.lockInterruptibly()
        try {
            sink.ensureRunning()
            val started = android.os.SystemClock.elapsedRealtime()
            val result = managed.execute(input.route, ManagedRequest.Wps(ManagedWpsRequest(
                mode = ManagedWpsMode.PIN,
                targetMac = request.optionalString("mac"),
                pin = request.optionalString("pin"),
                localMac = request.optionalString("localMac"),
                completeProtocol = request.optBoolean("completeProtocol", true),
                excludeMacs = request.optJSONArray("excludeMacs")?.let { values ->
                    (0 until values.length()).map(values::getString)
                }.orEmpty(),
                timeoutMillis = timeoutMillis,
            )), eventSink(sink, onProgress)) as ManagedResult.Wps
            return ManagedPinAttemptResult(result, android.os.SystemClock.elapsedRealtime() - started)
        } finally {
            session.lock.unlock()
        }
    }

    override fun closeUnused(keepInputIds: Set<Long>, sink: ManagedConnectionSink) {
        sessions.entries.filter { it.key !in keepInputIds }.forEach { (key, value) ->
            sessions.remove(key, value)
        }
    }

    override fun restoreOrForget(inputId: Long, ssid: String, password: String?, sink: ManagedConnectionSink) {
        val (input, session) = resolve(inputId)
        session.lock.withLock {
            managed.execute(
                input.route,
                if (password != null) ManagedRequest.StoreCredential(ssid, password) else ManagedRequest.Forget(ssid),
                eventSink(sink),
            )
        }
    }

    override fun close() {
        sessions.clear()
    }

    private fun eventSink(
        sink: ManagedConnectionSink,
        onProgress: (WpsHandshakeProgress) -> Unit = {},
    ) = object : ManagedEventSink {
        override fun ensureRunning() = sink.ensureRunning()
        override fun userLog(text: String, time: Long) = sink.log(text)
        override fun connectionState(value: ManagedConnectionState) {
            value.stage?.let { sink.updateProgress(TaskProgress.ConnectWifi(it)) }
        }
        override fun wpsProgress(value: WpsHandshakeProgress) = onProgress(value)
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
