package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.service.*
import io.github.bszapp.wifitoolbox.service.world.flow.managed.*

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsCapturedNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshake
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeStage
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsPacketDirection
import io.github.bszapp.wifitoolbox.contract.wifilist.WpsDeviceInfo
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldLinkInfo
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONArray
import org.json.JSONObject

/** 每张managed网卡唯一持有一个managed_connect.py进程和一对FIFO。 */
internal class ManagedCardSession(
    private val terminals: TerminalManager,
    val interfaceName: String,
    private val deviceName: () -> String,
) : AutoCloseable {
    private sealed interface Event {
        data class Pipe(val value: JSONObject) : Event
        data class Exit(val code: Int) : Event
        data class Failure(val error: Throwable) : Event
    }

    private val execution = ReentrantLock(true)
    private val commandLock = Any()
    private val activeLock = Any()
    private val events = LinkedBlockingQueue<Event>()
    private val sessionId = UUID.randomUUID().toString()
    private val commandFifoId = UUID.randomUUID().toString()
    private val eventFifoId = UUID.randomUUID().toString()
    private var directory: File? = null
    private var input: FileInputStream? = null
    private var writer: java.io.BufferedWriter? = null
    private var reader: Thread? = null
    private var terminalId: Long? = null
    @Volatile private var exitCode = 0
    @Volatile private var exited = false
    @Volatile private var closing = false
    private var activeRequestId: String? = null
    private var activeRequest: ManagedRequest? = null

    init {
        require(interfaceName.matches(Regex("[A-Za-z0-9_.-]{1,15}"))) { "非法网卡名：$interfaceName" }
    }

    fun start() {
        if (writer != null && !exited) return
        require(android.os.Process.myUid() == 0) { "网卡管理器要求Root工作模式" }
        val dir = File(terminals.rootfsPathForFifo(), "tmp/wlantool-ipc/$sessionId")
        check(dir.mkdirs()) { "无法创建网卡管理FIFO目录：${dir.absolutePath}" }
        directory = dir
        Os.chmod(dir.absolutePath, 448)
        val commands = File(dir, commandFifoId)
        val replies = File(dir, eventFifoId)
        Os.mkfifo(commands.absolutePath, 384)
        Os.mkfifo(replies.absolutePath, 384)
        input = FileInputStream(Os.open(replies.absolutePath, OsConstants.O_RDWR, 0))
        writer = FileOutputStream(Os.open(commands.absolutePath, OsConstants.O_RDWR, 0))
            .writer(Charsets.UTF_8).buffered()
        reader = Thread(::readEvents, "managed-card-$interfaceName-fifo").apply { isDaemon = true; start() }
        terminalId = terminals.createChrootTerminal(onExit = { _, code ->
            exitCode = code
            exited = true
        })
        val commandPath = "/tmp/wlantool-ipc/$sessionId/$commandFifoId"
        val eventPath = "/tmp/wlantool-ipc/$sessionId/$eventFifoId"
        terminals.writeInput(
            requireNotNull(terminalId),
            "exec python managed_connect.py --interface $interfaceName --command-pipe $commandPath --event-pipe $eventPath",
        )
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            check(System.nanoTime() < deadline) { "等待网卡管理FIFO初始化超时" }
            when (val event = events.poll(100, TimeUnit.MILLISECONDS)) {
                null -> Unit
                is Event.Pipe -> when (event.value.optString("type")) {
                    "ready" -> return
                    "error" -> error(event.value.optString("message"))
                }
                is Event.Exit -> error("网卡管理脚本初始化时退出：${event.code}")
                is Event.Failure -> throw event.error
            }
        }
    }

    fun isRunning(): Boolean = writer != null && !exited && !closing

    fun execute(request: ManagedRequest, sink: ManagedEventSink): ManagedResult {
        val queuedAt = SystemClock.elapsedRealtime()
        return execution.withLock {
            val startedAt = SystemClock.elapsedRealtime()
            val requestName = request.javaClass.simpleName
            var eventCount = 0
            var completed = false
            if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                Log.d("WorldAuditPerfTest", "card.begin interface=$interfaceName request=$requestName lockWaitMs=${startedAt - queuedAt}")
            }
            try {
                start()
                sink.ensureRunning()
                val requestId = UUID.randomUUID().toString()
                var outcome = ManagedConnectionOutcome.ERROR
                var backendFailure: String? = null
                var timedOut = false
                var cancellation: Throwable? = null
                try {
                    synchronized(activeLock) {
                        activeRequestId = requestId
                        activeRequest = request
                        send(encode(request, requestId))
                    }
                    while (true) {
                        if (cancellation == null) try {
                            sink.ensureRunning()
                        } catch (error: Throwable) {
                            send(JSONObject().put("type", "cancel").put("requestId", requestId))
                            timedOut = error is InterruptedException
                            cancellation = error
                        }
                        when (val event = events.poll(100, TimeUnit.MILLISECONDS)) {
                            null -> if (exited) error("网卡管理脚本已退出：$exitCode")
                            is Event.Pipe -> {
                                val value = event.value
                                if (value.optString("requestId") != requestId && value.has("requestId")) continue
                                eventCount++
                                when (value.optString("type")) {
                                    "output" -> {
                                        if (value.optString("protocolEvent") == "failed") {
                                            backendFailure = value.optJSONObject("protocolFields")
                                                ?.optionalNonBlankString("error")
                                        }
                                        outcome = acceptOutput(value, sink, outcome)
                                    }
                                    "wpsLog" -> sink.userLog(value.optString("text"))
                                    "wpsProgress" -> sink.wpsProgress(readWpsProgress(value))
                                    "result" -> {
                                        clearActive(requestId)
                                        check(value.optBoolean("cleanupCompleted", true)) { "MANAGED请求未完成资源清理" }
                                        cancellation?.let { throw it }
                                        check(value.optInt("exitCode", 0) == 0) {
                                            backendFailure ?: "MANAGED请求失败，退出码${value.optInt("exitCode", -1)}"
                                        }
                                        completed = true
                                        return@withLock decodeResult(request, value, outcome, timedOut)
                                    }
                                    "error" -> error(value.optString("message"))
                                    "stopped" -> error("网卡管理会话已结束")
                                }
                            }
                            is Event.Exit -> error("网卡管理脚本退出：${event.code}")
                            is Event.Failure -> throw event.error
                        }
                    }
                } finally {
                    clearActive(requestId)
                }
                error("MANAGED请求循环意外结束")
            } finally {
                if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                    Log.d(
                        "WorldAuditPerfTest",
                        "card.end interface=$interfaceName request=$requestName completed=$completed " +
                            "events=$eventCount runMs=${SystemClock.elapsedRealtime() - startedAt} " +
                            "totalMs=${SystemClock.elapsedRealtime() - queuedAt}",
                    )
                }
            }
        }
    }

    fun tryReadState(sink: ManagedEventSink): ManagedResult.State? {
        if (!execution.tryLock()) return null
        return try {
            execute(ManagedRequest.ReadState, sink) as ManagedResult.State
        } finally {
            execution.unlock()
        }
    }

    private fun encode(request: ManagedRequest, requestId: String): JSONObject = JSONObject()
        .put("type", "run")
        .put("requestId", requestId)
        .apply {
            when (request) {
                ManagedRequest.Scan -> put("operation", "scan")
                ManagedRequest.ReadState -> put("operation", "state")
                is ManagedRequest.Disconnect -> {
                    put("operation", "disconnect")
                }
                is ManagedRequest.Connect -> request.value.let { value ->
                    put("operation", "connect")
                    put("ssid", value.ssid)
                    put("passwords", JSONArray(listOf(value.credential)))
                    put("mac", value.localMac ?: JSONObject.NULL)
                    put("hostname", value.deviceName ?: deviceName())
                    put("hostnameEncoding", "gbk")
                    put("timeoutMillis", value.timeoutMillis)
                    put("handshakeTimeoutMillis", value.handshakeTimeoutMillis ?: JSONObject.NULL)
                    put("maxHandshakeAttempts", value.maxHandshakeAttempts ?: JSONObject.NULL)
                    put("passwordError", value.passwordError)
                    put("handshakeOnly", value.handshakeOnly)
                    put("retainConnection", value.retainConnection)
                }
                is ManagedRequest.Wps -> request.value.let { value ->
                    put("operation", "wps")
                    putWps(value)
                }
            }
        }

    private fun acceptOutput(
        value: JSONObject,
        sink: ManagedEventSink,
        previous: ManagedConnectionOutcome,
    ): ManagedConnectionOutcome {
        val text = value.optString("text")
        sink.userLog(text)
        val fields = value.optJSONObject("protocolFields") ?: JSONObject()
        return when (value.optString("protocolEvent")) {
            "stage" -> {
                when (fields.optString("stage")) {
                    "ROUTER_COMMUNICATION" -> sink.connectionState(state(
                        ManagedConnectionStateType.ASSOCIATION_STARTED, ManagedConnectionStage.ROUTER_COMMUNICATION))
                    "WPA_HANDSHAKE_1_OF_4" -> sink.connectionState(
                        handshake(1, ManagedConnectionStage.WPA_HANDSHAKE_1_OF_4))
                    "WPA_HANDSHAKE_2_OF_4" -> sink.connectionState(
                        handshake(2, ManagedConnectionStage.WPA_HANDSHAKE_2_OF_4))
                    "WPA_HANDSHAKE_3_OF_4" -> sink.connectionState(
                        handshake(3, ManagedConnectionStage.WPA_HANDSHAKE_3_OF_4))
                    "WPA_HANDSHAKE_4_OF_4" -> sink.connectionState(
                        handshake(4, ManagedConnectionStage.WPA_HANDSHAKE_4_OF_4))
                    "IP_NEGOTIATION" -> sink.connectionState(state(
                        ManagedConnectionStateType.HANDSHAKE, ManagedConnectionStage.IP_NEGOTIATION))
                }
                previous
            }
            "target" -> {
                sink.connectionState(state(ManagedConnectionStateType.ROUTER_ASSOCIATED,
                    ManagedConnectionStage.ROUTER_COMMUNICATION, bssid = fields.optString("bssid")))
                previous
            }
            "completed" -> {
                sink.connectionState(state(ManagedConnectionStateType.SUCCEEDED,
                    ManagedConnectionStage.IP_NEGOTIATION))
                ManagedConnectionOutcome.SUCCESS
            }
            "handshakeOnlyCompleted" -> {
                sink.connectionState(state(ManagedConnectionStateType.SUCCEEDED,
                    ManagedConnectionStage.WPA_HANDSHAKE_4_OF_4, 4))
                ManagedConnectionOutcome.SUCCESS
            }
            "passwordError" -> {
                sink.connectionState(state(ManagedConnectionStateType.PASSWORD_ERROR,
                    ManagedConnectionStage.ROUTER_COMMUNICATION))
                previous
            }
            "associationRejected" -> {
                sink.connectionState(state(ManagedConnectionStateType.ASSOCIATION_REJECTED,
                    ManagedConnectionStage.ROUTER_COMMUNICATION,
                    reason = fields.optionalNonBlankString("description")))
                ManagedConnectionOutcome.REJECTED
            }
            "connectionResult" -> {
                val failureType = fields.optionalNonBlankString("failureType")
                    ?.let(ManagedConnectionFailureType::valueOf)
                val reason = fields.optionalNonBlankString("reason")
                when (failureType) {
                    ManagedConnectionFailureType.PASSWORD_ERROR -> sink.connectionState(state(
                        ManagedConnectionStateType.PASSWORD_ERROR,
                        ManagedConnectionStage.ROUTER_COMMUNICATION,
                        reason = reason,
                    ))
                    ManagedConnectionFailureType.HANDSHAKE_TIMEOUT,
                    ManagedConnectionFailureType.HANDSHAKE_ATTEMPTS_EXCEEDED -> sink.connectionState(state(
                        ManagedConnectionStateType.HANDSHAKE_FAILED,
                        ManagedConnectionStage.WPA_HANDSHAKE_2_OF_4,
                        reason = reason,
                    ))
                    else -> Unit
                }
                ManagedConnectionOutcome.valueOf(fields.getString("outcome"))
            }
            "failed", "cleanupError" -> ManagedConnectionOutcome.ERROR
            else -> previous
        }
    }

    private fun decodeResult(
        request: ManagedRequest,
        value: JSONObject,
        observed: ManagedConnectionOutcome,
        timedOut: Boolean,
    ): ManagedResult = when (request) {
        ManagedRequest.Scan, ManagedRequest.ReadState -> ManagedResult.State(readState(value))
        is ManagedRequest.Disconnect -> ManagedResult.Accepted
        is ManagedRequest.Connect -> {
            val failureType = value.optionalNonBlankString("failureType")
                ?.let(ManagedConnectionFailureType::valueOf)
            ManagedResult.Connection(
                outcome = value.optionalNonBlankString("outcome")
                    ?.let(ManagedConnectionOutcome::valueOf)
                    ?: if (value.optBoolean("success")) ManagedConnectionOutcome.SUCCESS else observed,
                ssid = request.value.ssid,
                connectionId = value.optInt("connectionId", -1),
                configurationPrepared = value.optBoolean("configurationPrepared"),
                rejectionDescription = value.optionalNonBlankString("rejectionDescription"),
                failureType = failureType,
                failureReason = value.optionalNonBlankString("failureReason"),
            )
        }
        is ManagedRequest.Wps -> {
            val network = value.optJSONObject("network")?.let {
                WpsCapturedNetwork(it.getString("ssid"), it.getString("mac"), it.getString("password"))
            }
            val failure = value.optJSONObject("failure")?.let {
                ManagedWpsFailure(it.optString("code"), it.optString("detail"), it.optInt("maxMMessage"))
            }
            val captured = value.optJSONObject("handshake")?.let {
                WpsHandshake(
                    it.optString("pke"), it.optString("pkr"), it.optString("eNonce"),
                    it.optString("authKey"), it.optString("eHash1"), it.optString("eHash2"), it.optString("essid"),
                ).takeIf(WpsHandshake::complete)
            }
            ManagedResult.Wps(
                network, value.optBoolean("success"), value.optBoolean("firstHalfValid"),
                value.optInt("maxMMessage"), failure, captured, value.optString("message"),
                timedOut || value.optBoolean("timedOut"),
            )
        }
    }

    private fun readState(value: JSONObject): ManagedState {
        val rows = value.optJSONArray("networks") ?: JSONArray()
        val networks = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            val wps = row.optJSONObject("wps")
            WorldNetwork(
                row.optString("SSID"), row.optString("BSSID"), row.optInt("frequency"), row.optInt("level"),
                row.optString("capabilities"),
                wps?.takeIf { it.optBoolean("supported") }?.let {
                    WpsDeviceInfo(
                        it.optString("model"), it.optString("modelNumber"), it.optString("deviceName"), "",
                        it.optInt("configMethods").takeIf { _ -> !it.isNull("configMethods") },
                    )
                },
                row.optInt("channelWidth"), row.optInt("centerFreq0"), row.optInt("centerFreq1"),
            )
        }
        val connection = value.optJSONObject("connection")
        val link = connection?.let {
            WorldLinkInfo(
                it.optString("ssid"), it.optString("bssid").takeIf(String::isNotBlank),
                it.optString("mac").takeIf(String::isNotBlank), "COMPLETED", null,
                it.optionalNonBlankString("ip"),
            )
        }
        return ManagedState(
            available = true,
            scanning = value.optBoolean("scanning"),
            scanResults = networks,
            link = link,
            network = connection?.optionalNonBlankString("ip")?.let { ip ->
                io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedNetwork(ip,
                    connection.getInt("prefix"), connection.optString("gateway"), connection.optBoolean("owned"),
                    connection.optString("dns").split(" ").filter { it.isNotBlank() })
            },
            supportsWps = true,
            supportsLocalMac = true,
        )
    }

    private fun readWpsProgress(value: JSONObject) = WpsHandshakeProgress(
        WpsHandshakeStage.valueOf(value.getString("stage")),
        value.optString("packet").takeIf(String::isNotBlank),
        value.optString("direction").takeIf(String::isNotBlank)?.let(WpsPacketDirection::valueOf),
    )

    fun cancelActiveWps(): Boolean {
        val requestId = synchronized(activeLock) {
            activeRequestId?.takeIf { activeRequest is ManagedRequest.Wps }
        } ?: return false
        send(JSONObject().put("type", "cancel").put("requestId", requestId))
        return true
    }

    private fun clearActive(requestId: String) = synchronized(activeLock) {
        if (activeRequestId == requestId) {
            activeRequestId = null
            activeRequest = null
        }
    }

    private fun state(
        type: ManagedConnectionStateType,
        stage: ManagedConnectionStage,
        step: Int? = null,
        bssid: String? = null,
        reason: String? = null,
    ) = ManagedConnectionState(type, stage, step, bssid, reason, SystemClock.elapsedRealtime())

    private fun handshake(step: Int, stage: ManagedConnectionStage) =
        state(ManagedConnectionStateType.HANDSHAKE, stage, step)

    private fun send(value: JSONObject) = synchronized(commandLock) {
        check(!exited) { "网卡管理脚本已退出" }
        requireNotNull(writer).apply {
            write(value.toString())
            newLine()
            flush()
        }
    }

    private fun JSONObject.putWps(value: ManagedWpsRequest): JSONObject =
        put("mode", value.mode.name.lowercase())
            .put("mac", value.targetMac ?: JSONObject.NULL)
            .put("pin", value.pin ?: JSONObject.NULL)
            .put("localMac", value.localMac ?: JSONObject.NULL)
            .put("completeProtocol", value.completeProtocol)
            .put("excludeMacs", JSONArray(value.excludeMacs))
            .put("timeoutMillis", value.timeoutMillis)

    private fun readEvents() {
        val source = requireNotNull(input)
        val pending = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        val poll = StructPollfd().apply { fd = source.fd; events = OsConstants.POLLIN.toShort() }
        try {
            while (!closing) {
                if (Os.poll(arrayOf(poll), 200) <= 0) {
                    if (exited) {
                        events.offer(Event.Exit(exitCode))
                        return
                    }
                    continue
                }
                val count = Os.read(source.fd, buffer, 0, buffer.size)
                if (count <= 0) throw IOException("MANAGED事件FIFO已结束")
                for (index in 0 until count) {
                    if (buffer[index] == 10.toByte()) {
                        val line = pending.toString("UTF-8").trim()
                        pending.reset()
                        if (line.isNotEmpty()) events.offer(Event.Pipe(JSONObject(line)))
                    } else pending.write(buffer[index].toInt())
                }
            }
        } catch (error: Throwable) {
            if (!closing) events.offer(Event.Failure(IOException("读取MANAGED事件FIFO失败", error)))
        }
    }

    override fun close() {
        closing = true
        runCatching { send(JSONObject().put("type", "shutdown")) }
        terminalId?.let { terminals.stopTerminalAndAwait(it, "网卡管理器结束") }
        reader?.join(1_000)
        writer?.close()
        input?.close()
        directory?.deleteRecursively()
        writer = null
        input = null
    }
}

private fun JSONObject.optionalNonBlankString(name: String): String? =
    if (!has(name) || isNull(name)) null else optString(name).takeIf(String::isNotBlank)
