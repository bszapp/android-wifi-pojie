package io.github.bszapp.wifitoolbox.service.world.modules.cardManager

import io.github.bszapp.wifitoolbox.service.TerminalManager

import android.net.wifi.ScanResult
import io.github.bszapp.wifitoolbox.contract.wifilist.MonitorChannel
import io.github.bszapp.wifitoolbox.contract.wifilist.monitorHoppingDwellMillis
import java.util.concurrent.CompletableFuture
import org.json.JSONArray
import org.json.JSONObject

/** 单个monitor进程统一执行调频、收包、扫描解析和PCAP帧输出。 */
internal class MonitorWifiScanner(
    private val terminals: TerminalManager,
    private val onHoppingFailed: (Throwable) -> Unit,
    private val onChannelChanged: () -> Unit,
    private val interfaceName: String = "wlan0",
) {
    private var terminalId: Long? = null
    private var ready: CompletableFuture<Unit>? = null
    private var pending: Scan? = null
    private var resumeRequest: ResumeRequest? = null
    private var nextRequestId = 0L
    private var hopping = false
    private var channels: List<MonitorChannel> = emptyList()
    private var currentFrequencyMhz = 0
    private var stream: WorldMonitorStream? = null

    @Synchronized
    fun availableChannels(): List<MonitorChannel> = channels

    @Synchronized
    fun currentChannel(): MonitorChannel? = channels.firstOrNull { it.frequencyMhz == currentFrequencyMhz }

    @Synchronized
    fun initialize(): CompletableFuture<Unit> {
        if (terminalId != null) return requireNotNull(ready)
        require(interfaceName.matches(Regex("[a-zA-Z0-9_.-]{1,15}"))) { "无效的网卡名称" }
        val boot = CompletableFuture<Unit>()
        ready = boot
        val capture = WorldMonitorStream.open(terminals)
        stream = capture
        val id = terminals.createChrootTerminal(
            onOutputLines = output@{ sourceId, lines ->
                if (synchronized(this) { terminalId != sourceId }) return@output
                lines.forEach { line ->
                    val event = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
                    if (event.optString("action") == "ready") {
                        val list = event.getJSONArray("channels")
                        synchronized(this) {
                            channels = List(list.length()) { index ->
                                val item = list.getJSONObject(index)
                                MonitorChannel(item.getInt("channel"), item.getInt("frequencyMhz"))
                            }
                            currentFrequencyMhz = event.optInt("frequencyMhz")
                        }
                        boot.complete(Unit)
                        return@forEach
                    }
                    if (event.optString("action") == "channel_changed") {
                        synchronized(this) { currentFrequencyMhz = event.getInt("frequencyMhz") }
                        onChannelChanged()
                        return@forEach
                    }
                    if (event.optString("action") == "resume_completed") {
                        val request = synchronized(this) {
                            resumeRequest?.takeIf { it.id == event.optLong("requestId", -1L) }?.also {
                                resumeRequest = null
                                if (event.optBoolean("ok")) hopping = it.plan == MonitorCapturePlan.Hopping
                            }
                        } ?: return@forEach
                        if (event.optBoolean("ok")) request.completion.complete(Unit)
                        else request.completion.completeExceptionally(IllegalStateException(event.optString("message")))
                        return@forEach
                    }
                    if (event.optString("action") == "hopping_failed") {
                        synchronized(this) { hopping = false }
                        onHoppingFailed(IllegalStateException(event.optString("message")))
                        return@forEach
                    }
                    val current = synchronized(this) { pending } ?: return@forEach
                    when (event.optString("action")) {
                        "start_scan_callback" -> {
                            if (event.optLong("requestId", -1L) != current.id) return@forEach
                            if (event.optBoolean("ok")) current.confirmation.complete(Unit)
                            else current.confirmation.completeExceptionally(IllegalStateException(event.optString("message")))
                        }
                        "scan_completed" -> {
                            if (event.optLong("requestId", -1L) != current.id) return@forEach
                            val restore = synchronized(this) {
                                if (pending !== current || current.scanCode != null) false
                                else { current.scanCode = event.getInt("code"); true }
                            }
                            if (restore) {
                                try {
                                    current.restore().whenComplete { _, error ->
                                        finish(current, requireNotNull(current.scanCode), error)
                                    }
                                } catch (error: Throwable) {
                                    finish(current, requireNotNull(current.scanCode), error)
                                }
                            }
                        }
                        else -> current.onMessage(event)
                    }
                }
            },
            onExit = { exited, code ->
                val current = synchronized(this) {
                    if (terminalId == exited) { terminalId = null; ready = null; true } else false
                }
                if (current) {
                    synchronized(this) {
                        stream?.close()
                        stream = null
                    }
                    boot.completeExceptionally(IllegalStateException("monitor 扫描进程已退出，退出码 $code"))
                    val request = synchronized(this) {
                        channels = emptyList()
                        currentFrequencyMhz = 0
                        resumeRequest.also { resumeRequest = null }
                    }
                    val error = IllegalStateException("monitor 扫描进程已退出，退出码 $code")
                    request?.completion?.completeExceptionally(error)
                    val wasHopping = synchronized(this) { hopping.also { hopping = false } }
                    val scan = synchronized(this) { pending }
                    // 执行中的扫描或恢复请求各自负责错误收尾，避免重复触发停止流程。
                    if (wasHopping && scan == null && request == null) onHoppingFailed(error)
                    scan?.let { finish(it, it.scanCode ?: code, error) }
                }
            },
        )
        terminalId = id
        try {
            terminals.writeInput(
                id,
                "exec python3 /wlantool/monitor_scan.py -i '$interfaceName' --duration 3 --listen --capture-pipe '${capture.containerPath}'",
            )
        } catch (error: Throwable) {
            terminalId = null
            ready = null
            stream = null
            capture.close()
            boot.completeExceptionally(error)
            terminals.stopTerminal(id, reason = "monitor 扫描进程初始化失败")
            throw error
        }
        return boot
    }

    @Synchronized
    fun start(
        onMessage: (JSONObject) -> Unit,
        restore: () -> CompletableFuture<Unit>,
        onFinished: (Int, Throwable?) -> Unit,
    ): CompletableFuture<Unit> {
        check(pending == null && resumeRequest == null) { "monitor 操作正在运行" }
        val scan = Scan(++nextRequestId, CompletableFuture(), onMessage, restore, onFinished)
        pending = scan
        try {
            initialize()
            terminals.writeInput(requireNotNull(terminalId), JSONObject()
                .put("action", "scan").put("requestId", scan.id).toString())
        } catch (error: Throwable) {
            pending = null
            scan.confirmation.completeExceptionally(error)
            throw error
        }
        return scan.confirmation
    }

    @Synchronized
    fun resume(
        plan: MonitorCapturePlan,
        scanResults: List<ScanResult>,
        receiving: Boolean = false,
    ): CompletableFuture<Unit> {
        check((pending == null || pending?.scanCode != null) && resumeRequest == null) { "monitor 操作正在执行" }
        if (plan is MonitorCapturePlan.Fixed) {
            require(channels.any { it.frequencyMhz == plan.frequencyMhz }) { "所选信道不可用" }
        }
        val request = ResumeRequest(++nextRequestId, plan, CompletableFuture())
        resumeRequest = request
        try {
            val capturePlan = plan.toJson()
            if (plan == MonitorCapturePlan.Hopping) {
                val dwellMillis = monitorHoppingDwellMillis(scanResults, channels)
                capturePlan.put("channelDwells", JSONArray().apply {
                    channels.forEachIndexed { index, channel ->
                        put(JSONObject().put("frequencyMhz", channel.frequencyMhz)
                            .put("dwellMillis", dwellMillis[index]))
                    }
                })
            }
            terminals.writeInput(requireNotNull(terminalId), JSONObject()
                .put("action", "resume").put("requestId", request.id)
                .put("receiving", receiving)
                .put("capturePlan", capturePlan).toString())
        } catch (error: Throwable) {
            resumeRequest = null
            request.completion.completeExceptionally(error)
        }
        return request.completion
    }

    private fun finish(scan: Scan, code: Int, error: Throwable?) {
        synchronized(this) {
            if (pending !== scan) return
            pending = null
        }
        if (!scan.confirmation.isDone) {
            scan.confirmation.completeExceptionally(IllegalStateException("monitor 扫描未能启动，退出码 $code"))
        }
        scan.onFinished(code, error)
    }

    fun stop() {
        val (id, capture, futures, scan) = synchronized(this) {
            StopState(
                id = terminalId,
                stream = stream,
                futures = listOfNotNull(ready, resumeRequest?.completion),
                scan = pending,
            ).also {
                terminalId = null
                stream = null
                ready = null
                resumeRequest = null
                pending = null
                hopping = false
                channels = emptyList()
                currentFrequencyMhz = 0
            }
        }
        val error = IllegalStateException("monitor 扫描进程已停止")
        futures.forEach { it.completeExceptionally(error) }
        scan?.let {
            it.confirmation.completeExceptionally(error)
            it.onFinished(it.scanCode ?: 1, error)
        }
        try {
            if (id != null) terminals.stopTerminalAndAwait(id, reason = "退出 monitor 模式，停止监听进程")
        } finally {
            capture?.close()
        }
    }

    fun drain(accept: (ByteArray, ByteArray, Int, Int) -> Unit) {
        synchronized(this) { stream }?.drain(accept)
    }

    private data class Scan(
        val id: Long,
        val confirmation: CompletableFuture<Unit>,
        val onMessage: (JSONObject) -> Unit,
        val restore: () -> CompletableFuture<Unit>,
        val onFinished: (Int, Throwable?) -> Unit,
        var scanCode: Int? = null,
    )

    private data class ResumeRequest(
        val id: Long,
        val plan: MonitorCapturePlan,
        val completion: CompletableFuture<Unit>,
    )

    private data class StopState(
        val id: Long?,
        val stream: WorldMonitorStream?,
        val futures: List<CompletableFuture<Unit>>,
        val scan: Scan?,
    )
}
