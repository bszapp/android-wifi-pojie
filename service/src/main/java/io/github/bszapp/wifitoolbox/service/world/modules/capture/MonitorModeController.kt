package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.service.TerminalManager

import android.net.wifi.WifiConfiguration
import android.os.SystemClock
import android.os.Parcelable
import android.system.Os
import android.system.OsConstants
import android.system.ErrnoException
import android.util.Base64
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.flow.MonitorChannel
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/** Service 侧拥有监听模式的录制终端、统计终端、FIFO 和 pcap 文件状态。 */
internal class MonitorModeController(
    private val terminalManager: TerminalManager,
    private val captureChannel: () -> MonitorChannel?,
    private val savedNetworks: () -> List<WifiConfiguration>,
    private val onStatisticsChanged: (MonitorModeStatistics) -> Unit,
    private val onRecordedBytesChanged: (Long, Long) -> Unit,
    private val onCommunicationChanged: (MonitorCommunicationRange, LongArray) -> Unit,
    private val onExportCompleted: (requestId: String, path: String, fileName: String) -> Unit,
    private val onError: (operation: String, error: Throwable) -> Unit,
    private val externalCaptureFile: String? = null,
    private val communicationDirectory: String = PIPE_DIRECTORY_NAME,
    private val onExportFailed: (String?, Throwable) -> Unit = { _, _ -> },
) {
    private val lock = Any()
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "monitor-mode").apply { isDaemon = true }
    }

    private var captureTerminalId: Long? = null
    private var statisticsTerminalId: Long? = null
    private var eventInput: FileInputStream? = null
    private var commandWriter: FileOutputStream? = null
    private var processReady: CompletableFuture<Unit>? = null
    private val captureRequests = linkedMapOf<Long, CompletableFuture<Unit>>()
    private val requestedCaptureStates = linkedMapOf<Long, Boolean>()
    private var captureStateSequence = -1L
    private var nextCaptureRequestId = 0L
    private var pipeFiles: PipeFiles? = null
    private var captureFile: File? = null
    private var exportDirectory: File? = null
    private var recordedBytes = 0L
    private var nonHandshakeBytes = 0L
    private var captureParts: List<File> = emptyList()
    private var clearProgress: MonitorCaptureClearProgress? = null
    private var statisticsPublishScheduled = false
    private var stopping = false
    private var capturing = false
    private var clearing = false
    private var generation = 0L
    private var mirrorGeneration = 0L
    private var activeMirror = CaptureMirror()
    private var preparedMirror = CaptureMirror()
    private var communicationEpoch: Long? = null
    private var latestCommunicationId = 0L
    private val communicationRequests = mutableMapOf<String, CompletableFuture<JSONObject>>()
    private val communicationSummaries = mutableMapOf<Pair<String, String>, CommunicationSummary>()
    private val changes get() = activeMirror.changes
    private val activeHandshakes get() = activeMirror.activeHandshakes
    private val handshakeArtifacts get() = activeMirror.handshakeArtifacts
    private val disconnectionArtifacts get() = activeMirror.disconnectionArtifacts
    @Volatile private var diagnosticSession: DiagnosticSession? = null

    /** 心跳只读取诊断快照，不等待业务锁或 FIFO。 */
    private class DiagnosticSession(val generation: Long) {
        @Volatile var lastHealthAt = SystemClock.elapsedRealtime()
        @Volatile var active = true
        @Volatile var phase = "waitingEvent"
        @Volatile var phaseSince = SystemClock.elapsedRealtime()
        @Volatile var lastReceivedAt = 0L
        @Volatile var lastHandledAt = 0L
        @Volatile var eventType = "none"
        @Volatile var source = "none"
        @Volatile var eventCount = 0L
        @Volatile var characterCount = 0L
        @Volatile var eventCounts = "{}"
        @Volatile var state = "notPublished"
        @Volatile var stateAt = 0L
        val publishedHeaders = AtomicLong()
        @Volatile var lastPublishedAt = 0L
        @Volatile var lastSignalUnixMillis = 0L
        @Volatile var lastPageAt = 0L
        @Volatile var pageCount = 0L
        @Volatile var lastPage = "none"
    }

    fun start(
        resumeCapture: Boolean = false,
    ): CompletableFuture<Unit> {
        val previousParts = synchronized(lock) { captureParts.toList() }
        if (!resumeCapture) stop()

        val rootfs = File(terminalManager.rootfsPathForFifo())
        val capture = File(rootfs, externalCaptureFile ?: CAPTURE_FILE_RELATIVE_PATH)
        val parent = requireNotNull(capture.parentFile)
        require(parent.isDirectory || parent.mkdirs()) {
            "无法创建监听模式临时目录: ${parent.absolutePath}"
        }
        if (externalCaptureFile == null && !resumeCapture && capture.exists() && !capture.delete()) {
            throw IOException("无法删除旧的 /tmp/wlanlogs.pcap")
        }

        val pipes = preparePipes(rootfs, resumeCapture)
        val input = FileInputStream(
            Os.open(pipes.eventPipe.absolutePath, OsConstants.O_RDWR, 0),
        )
        val writer = FileOutputStream(
            Os.open(pipes.commandPipe.absolutePath, OsConstants.O_RDWR or OsConstants.O_NONBLOCK, 0),
        )
        val ready = CompletableFuture<Unit>()
        val sessionGeneration = synchronized(lock) {
            generation += 1
            mirrorGeneration++
            activeMirror = CaptureMirror()
            preparedMirror = CaptureMirror()
            communicationEpoch = null
            latestCommunicationId = 0L
            communicationSummaries.clear()
            captureFile = capture
            captureParts = if (resumeCapture) previousParts else listOf(capture)
            nonHandshakeBytes = 0L
            clearProgress = null
            eventInput = input
            commandWriter = writer
            processReady = ready
            exportDirectory = pipes.exportDirectory
            recordedBytes = recordedSizeLocked()
            statisticsPublishScheduled = false
            stopping = false
            capturing = false
            clearing = false
            captureStateSequence = -1L
            generation
        }
        val diagnostic = DiagnosticSession(sessionGeneration)
        diagnosticSession = diagnostic
        Log.d(TAG, "[MonitorDiagnostic] start session=$sessionGeneration epoch=$mirrorGeneration " +
            "eventFifo=${pipes.eventFifoId} commandFifo=${pipes.commandFifoId}")
        executor.execute { diagnosticHeartbeat(diagnostic) }
        executor.execute { readStatistics(input, sessionGeneration) }

        var startupTerminalId: Long? = null
        try {
            val statisticsId = terminalManager.createChrootTerminal(
                onExit = { terminalId, exitCode ->
                    handleTerminalExit(terminalId, exitCode, "监听模式统计终端")
                },
            )
            startupTerminalId = statisticsId
            synchronized(lock) {
                check(generation == sessionGeneration && !stopping) { "监听统计会话已结束" }
                statisticsTerminalId = statisticsId
            }
            check(statisticsId in terminalManager.aliveSnapshot().terminalIds) { "监听统计终端启动后已退出" }
            Log.d(TAG, "[MonitorDiagnostic] statisticsTerminal session=$sessionGeneration terminalId=$statisticsId")
            terminalManager.writeInput(
                statisticsId,
                "exec /usr/bin/python3 -u /wlantool/monitor_stats.py --pcap /${externalCaptureFile ?: CAPTURE_FILE_RELATIVE_PATH} " +
                    "--command-pipe /tmp/$communicationDirectory/${pipes.commandFifoId} " +
                    "--event-pipe /tmp/$communicationDirectory/${pipes.eventFifoId}" +
                    if (resumeCapture) (previousParts.filter { it != capture } + capture).joinToString("") {
                        val path = "/" + it.relativeTo(rootfs).invariantSeparatorsPath
                        " --resume-part '${path.replace("'", "'\\''")}'"
                    } else "",
            )

            publishEmptyStatistics()
            executor.execute { pollRecordedBytes(sessionGeneration) }
        } catch (error: Throwable) {
            failProcess(sessionGeneration, "启动监听统计进程", error)
            startupTerminalId?.let { terminalManager.stopTerminal(it, reason = "监听统计进程启动失败") }
            throw error
        }
        return ready
    }

    fun ensureRunning(): CompletableFuture<Unit> {
        synchronized(lock) {
            if (statisticsTerminalId != null) return requireNotNull(processReady)
        }
        return start(resumeCapture = synchronized(lock) { captureFile != null })
    }

    fun stop(preserveFiles: Boolean = false) {
        val diagnostic = diagnosticSession
        val started = SystemClock.elapsedRealtime()
        Log.d(TAG, "[MonitorDiagnostic] stopBegin session=${diagnostic?.generation}")
        val resources = synchronized(lock) {
            stopping = true
            generation += 1
            mirrorGeneration++
            Resources(
                captureTerminalId = captureTerminalId,
                statisticsTerminalId = statisticsTerminalId,
                eventInput = eventInput,
                commandWriter = commandWriter,
                pipeFiles = pipeFiles,
                pending = takePendingCommandsLocked(),
            ).also {
                captureTerminalId = null
                statisticsTerminalId = null
                eventInput = null
                commandWriter = null
                pipeFiles = null
                captureFile = null
                exportDirectory = null
                recordedBytes = 0L
                statisticsPublishScheduled = false
                capturing = false
                clearing = false
                activeMirror = CaptureMirror()
                preparedMirror = CaptureMirror()
                communicationEpoch = null
                latestCommunicationId = 0L
                communicationSummaries.clear()
                captureParts = emptyList()
                nonHandshakeBytes = 0L
                clearProgress = null
            }
        }

        onCommunicationChanged(communicationRange(), longArrayOf())
        resources.pending.forEach { it.completeExceptionally(IOException("监听模式已停止")) }
        runCatching { resources.eventInput?.close() }
        runCatching { resources.commandWriter?.close() }
        resources.statisticsTerminalId?.let { terminalId ->
            terminalManager.stopTerminal(terminalId, reason = "退出监听模式，停止统计")
        }
        resources.captureTerminalId?.let { terminalId ->
            terminalManager.stopTerminal(terminalId, reason = "退出监听模式，停止录制")
        }
        resources.pipeFiles?.directory?.takeUnless { preserveFiles }?.let { directory ->
            runCatching { directory.deleteRecursively() }
        }
        synchronized(lock) { stopping = false }
        diagnostic?.active = false
        Log.d(TAG, "[MonitorDiagnostic] stopEnd session=${diagnostic?.generation} elapsedMs=${SystemClock.elapsedRealtime() - started}")
    }

    fun close(preserveFiles: Boolean = false) {
        stop(preserveFiles)
        executor.shutdownNow()
    }

    fun isCapturing(): Boolean = synchronized(lock) { capturing }
    fun isClearing(): Boolean = synchronized(lock) { clearing }
    fun captureClearProgress(): MonitorCaptureClearProgress? = synchronized(lock) { clearProgress }

    fun setCapture(enabled: Boolean): CompletableFuture<Unit> {
        val request = CompletableFuture<Unit>()
        val requestId = synchronized(lock) {
            check(captureFile != null && !clearing)
            if (!enabled && (statisticsTerminalId == null || (processReady?.isDone != true && !capturing))) {
                return CompletableFuture.completedFuture(Unit)
            }
            check(statisticsTerminalId != null && processReady?.isDone == true) { "监听统计进程尚未就绪" }
            (++nextCaptureRequestId).also { captureRequests[it] = request; requestedCaptureStates[it] = enabled }
        }
        try {
            sendCommand(JSONObject().put("type", "capture").put("enabled", enabled).put("requestId", requestId))
        } catch (error: Throwable) {
            synchronized(lock) { captureRequests.remove(requestId); requestedCaptureStates.remove(requestId) }
            request.completeExceptionally(error)
        }
        return request
    }

    fun clearCapture(handshakesOnly: Boolean) {
        val request = CompletableFuture<Unit>()
        val (session, requestId) = synchronized(lock) {
            check(captureFile != null && !clearing) { "抓取数据正在清理" }
            check(statisticsTerminalId != null && processReady?.isDone == true) { "监听统计进程尚未就绪" }
            clearing = true
            val id = ++nextCaptureRequestId
            clearProgress = MonitorCaptureClearProgress(handshakesOnly, isRunning = true, operationId = id)
            captureRequests[id] = request
            generation to id
        }
        publishEmptyStatistics()
        try {
            sendCommand(JSONObject().put("type", "clear").put("handshakesOnly", handshakesOnly).put("requestId", requestId))
            executor.execute {
                try { request.get(CLEAR_CONFIRM_TIMEOUT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS) }
                catch (error: java.util.concurrent.TimeoutException) {
                    failProcess(session, "清理抓取数据", IOException("等待清理完成超时，现有抓包文件保留", error))
                } catch (_: java.util.concurrent.ExecutionException) {
                    // 请求失败由 FIFO 或终端退出路径回传。
                } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
        } catch (error: Throwable) {
            synchronized(lock) {
                captureRequests.remove(requestId)
                clearing = false
                clearProgress = clearProgress?.copy(isRunning = false)
            }
            publishEmptyStatistics()
            throw error
        }
    }

    private fun sendCommand(command: JSONObject, expectedGeneration: Long? = null) {
        val started = SystemClock.elapsedRealtime()
        val type = command.optString("type")
        val session = diagnosticSession?.generation
        Log.d(TAG, "[MonitorDiagnostic] commandSendBegin session=$session type=$type " +
            "enabled=${command.opt("enabled")} handshakesOnly=${command.opt("handshakesOnly")} " +
            "requestId=${command.opt("requestId")}")
        val writer = synchronized(lock) {
            check(statisticsTerminalId != null && !stopping) { "监听统计进程已退出" }
            check(expectedGeneration == null || generation == expectedGeneration) { "监听统计会话已结束" }
            commandWriter ?: error("监听命令通道尚未连接")
        }
        try {
            val bytes = commandBytes(command)
            require(bytes.size <= COMMAND_FIFO_MAX_BYTES) { "监听命令超过 FIFO 原子写入上限" }
            synchronized(writer) { writer.write(bytes) }
            Log.d(TAG, "[MonitorDiagnostic] commandSendEnd session=$session type=$type elapsedMs=${SystemClock.elapsedRealtime() - started}")
        } catch (error: Throwable) {
            Log.w(TAG, "[MonitorDiagnostic] commandSendFailed session=$session type=$type " +
                "elapsedMs=${SystemClock.elapsedRealtime() - started} errorType=${error.javaClass.name}")
            throw error
        }
    }

    private fun commandBytes(command: JSONObject) = (command.toString() + "\n").toByteArray(Charsets.UTF_8)

    /** 凭据只走 FIFO。短暂满管道允许重试，旧会话不得向新会话写入。 */
    private fun sendCredential(command: JSONObject, session: Long) {
        val bytes = (command.toString() + "\n").toByteArray(Charsets.UTF_8)
        require(bytes.size <= 4096)
        while (isCurrentSession(session)) {
            val writer = synchronized(lock) {
                if (generation != session || stopping) return
                commandWriter
            } ?: return
            try {
                synchronized(writer) { check(Os.write(writer.fd, bytes, 0, bytes.size) == bytes.size) }
                return
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.EAGAIN && error.errno != OsConstants.EINTR) throw error
            }
            Thread.sleep(10)
        }
    }

    fun savedNetworksChanged() {
        val session = synchronized(lock) { generation.takeIf { statisticsTerminalId != null && !stopping } } ?: return
        executor.execute {
            runCatching { sendCredential(JSONObject().put("type", "credential").put("invalidate", true), session) }
                .onFailure { if (isCurrentSession(session)) reportError("更新抓包解密凭据", it) }
        }
    }

    @Suppress("DEPRECATION")
    private fun provideCredential(event: JSONObject, session: Long) {
        executor.execute {
            if (!isCurrentSession(session)) return@execute
            val encoded = event.getString("ssidBase64")
            val response = JSONObject().put("type", "credential").put("ssidBase64", encoded)
                .put("credentialEpoch", event.optLong("credentialEpoch", 0))
            try {
                val ssid = Base64.decode(encoded, Base64.NO_WRAP)
                require(ssid.size in 1..32)
                val configuration = savedNetworks().firstOrNull { saved ->
                    val value = saved.SSID.orEmpty()
                    val savedBytes = if (value.startsWith('"') && value.endsWith('"')) {
                        value.removeSurrounding("\"").toByteArray(Charsets.UTF_8)
                    } else {
                        runCatching {
                            require(value.length % 2 == 0)
                            value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                        }.getOrElse { value.toByteArray(Charsets.UTF_8) }
                    }
                    savedBytes.contentEquals(ssid) &&
                        (saved.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) ||
                            saved.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA2_PSK)) &&
                        !saved.preSharedKey.isNullOrBlank() && saved.preSharedKey != "*" && saved.preSharedKey != "\"*\""
                }
                val stored = configuration?.preSharedKey
                val password = stored?.removeSurrounding("\"")
                response.put("password", password ?: JSONObject.NULL)
                    .put("rawPsk", stored != null && !stored.startsWith('"') && stored.length == 64)
            } catch (error: Throwable) {
                response.put("error", true)
                if (isCurrentSession(session)) reportError("读取抓包解密所需的已保存网络", error)
            }
            runCatching { sendCredential(response, session) }
                .onFailure { if (isCurrentSession(session)) reportError("发送抓包解密凭据", it) }
        }
    }

    fun communicationRange(): MonitorCommunicationRange = synchronized(lock) { communicationRangeLocked() }

    private fun communicationRangeLocked() = MonitorCommunicationRange(mirrorGeneration, 1L, latestCommunicationId)

    fun communicationRecords(session: Long, ranges: LongArray, keyword: String): MonitorCommunicationPage {
        require(ranges.size in 2..200 && ranges.size % 2 == 0 && keyword.length <= 512)
        val requested = linkedSetOf<Long>()
        for (index in ranges.indices step 2) {
            val from = ranges[index]
            val to = ranges[index + 1]
            require(from > 0L && to >= from && to - from < 100)
            for (id in from..to) {
                requested.add(id)
                require(requested.size <= 100)
            }
        }
        val result = queryCommunications(session, "records", JSONObject()
            .put("ids", JSONArray(requested)).put("keyword", keyword))
            ?: return MonitorCommunicationPage(communicationRange(), longArrayOf(), emptyList(), keyword)
        val range = MonitorCommunicationRange(session, 1L, result.getLong("latestId"))
        val entries = result.getJSONArray("entries")
        val records = ArrayList<MonitorCommunicationRecord>()
        val processed = ArrayList<Long>()
        var bytes = PagedDataTransport.bytes(MonitorCommunicationPage(range, longArrayOf(), emptyList(), keyword)).size
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            val record = entry.optJSONObject("record")?.let(::monitorCommunicationRecord)
            val size = 16 + (record?.let(PagedDataTransport::bytes)?.size ?: 0)
            if (bytes + size > PagedDataTransport.MAX_PAGE_BYTES && processed.isNotEmpty()) break
            require(bytes + size <= PagedDataTransport.MAX_PAGE_BYTES) { "单条通信元数据超出传输预算" }
            bytes += size
            processed.add(entry.getLong("id"))
            if (record != null) records.add(record)
        }
        return MonitorCommunicationPage(range, processed.toLongArray(), records, keyword)
    }

    fun searchCommunications(session: Long, keyword: String, after: Long, through: Long): MonitorCommunicationSearchPage {
        require(keyword.length in 1..512 && after >= 0L && through >= after)
        val result = queryCommunications(session, "search", JSONObject()
            .put("keyword", keyword).put("after", after).put("through", through))
            ?: return MonitorCommunicationSearchPage(communicationRange().sessionGeneration, keyword, through, through, emptyList())
        val hits = result.getJSONArray("hits")
        return MonitorCommunicationSearchPage(session, keyword, result.getLong("nextId"), through, List(hits.length()) { index ->
            val hit = hits.getJSONArray(index)
            MonitorCommunicationSearchHit(hit.getLong(0), hit.getLong(1))
        })
    }

    fun communicationDetail(session: Long, bssid: String, mac: String, id: String, cursor: Long, channel: String): MonitorCommunicationDetailPage {
        val recordId = id.toLong()
        require(recordId > 0L && cursor >= 0L)
        val detailChannel = MonitorCommunicationChannel.valueOf(channel)
        val result = queryCommunications(session, "detail", JSONObject().put("bssid", bssid)
            .put("mac", mac).put("id", recordId).put("cursor", cursor).put("channel", detailChannel.name))
            ?: error("抓包数据已重置")
        val record = monitorCommunicationRecord(result.getJSONObject("record"))
        return MonitorCommunicationDetailPage(session, id, cursor, result.getLong("previousCursor"),
            result.getLong("nextCursor"), Base64.decode(result.getString("data"), Base64.NO_WRAP),
            result.getLong("totalBytes"), record.complete, detailChannel, record, result.getLong("startLine"))
    }

    private fun queryCommunications(session: Long, operation: String, command: JSONObject): JSONObject? {
        val requestId = UUID.randomUUID().toString()
        val future = CompletableFuture<JSONObject>()
        val (processGeneration, epoch) = synchronized(lock) {
            if (session != mirrorGeneration || stopping) return null
            val epoch = communicationEpoch ?: return null
            check(statisticsTerminalId != null) { "监听统计进程已退出" }
            communicationRequests[requestId] = future
            generation to epoch
        }
        try {
            command.put("type", "communicationQuery").put("operation", operation)
                .put("requestId", requestId).put("epoch", epoch)
            // 保留请求的前缀；剩余 ID 由 App 根据 processedIds 续拉。
            command.optJSONArray("ids")?.let { ids ->
                while (ids.length() > 1 && commandBytes(command).size > COMMAND_FIFO_MAX_BYTES) {
                    ids.remove(ids.length() - 1)
                }
            }
            sendCommand(command, processGeneration)
            val response = future.get(10L, TimeUnit.SECONDS)
            val current = synchronized(lock) {
                generation == processGeneration && mirrorGeneration == session && !stopping && communicationEpoch == epoch
            }
            if (!current || response.getLong("epoch") != epoch) return null
            if (response.has("error")) throw IOException(response.getString("error"))
            return response.getJSONObject("result")
        } catch (error: ExecutionException) {
            throw IOException("通信查询中断", error.cause ?: error)
        } catch (error: TimeoutException) {
            throw IOException("等待监听脚本响应通信查询超时", error)
        } finally {
            synchronized(lock) { communicationRequests.remove(requestId) }
        }
    }

    private fun handleCommunicationChanged(event: JSONObject, session: Long) {
        val updates = event.getJSONArray("updatedIds")
        val updatedIds = LongArray(updates.length()) { updates.getLong(it) }
        val devices = event.getJSONArray("summaries")
        val range = synchronized(lock) {
            if (generation != session || stopping) return
            val epoch = event.getLong("epoch")
            if (communicationEpoch == null) communicationEpoch = epoch
            if (communicationEpoch != epoch) return
            latestCommunicationId = event.getLong("latestId")
            for (index in 0 until devices.length()) {
                val row = devices.getJSONArray(index)
                val bssid = row.getString(0)
                val mac = row.getString(1)
                val summary = CommunicationSummary(row.getLong(2), row.getLong(3), row.getLong(4))
                communicationSummaries[bssid to mac] = summary
                val point = activeMirror.accessPoints[bssid] ?: continue
                val device = point.devices[mac] ?: continue
                val updated = device.copy(communicationCount = summary.count, communicationRevision = summary.revision,
                    parsedCommunicationCount = summary.parsed)
                point.devices[mac] = updated
                changes.put("device:$bssid:$mac", MonitorChange.Device(bssid, updated))
            }
            communicationRangeLocked()
        }
        onCommunicationChanged(range, updatedIds)
        if (devices.length() > 0) scheduleStatisticsPublish(session)
    }

    fun exportPcap(
        requestId: String,
        mode: String,
        bssid: String,
        deviceMac: String,
        subtypeIds: Array<String>,
    ) {
        val command = synchronized(lock) {
            check(!stopping && captureFile != null) { "监听模式尚未运行" }
            val directory = exportDirectory ?: error("监听模式导出目录尚未建立")
            JSONObject()
                .put("type", "export")
                .put("requestId", requestId)
                .put("mode", mode)
                .put("outputDirectory", "/tmp/$communicationDirectory/$EXPORT_DIRECTORY_NAME")
                .put("bssid", bssid)
                .put("deviceMac", deviceMac)
                .put("subtypeIds", org.json.JSONArray(subtypeIds))
                .also { require(directory.isDirectory || directory.mkdirs()) }
        }
        sendCommand(command)
    }

    fun exportHandshakePcap(
        requestId: String,
        bssid: String,
        deviceMac: String,
        handshakeId: String,
    ) {
        val export = synchronized(lock) {
            check(!stopping && captureFile != null) { "监听模式尚未运行" }
            val stored = handshakeArtifacts[HandshakeKey(bssid, deviceMac, handshakeId)]
                ?: error("找不到指定的握手记录")
            val directory = exportDirectory ?: error("监听模式导出目录尚未建立")
            val pcapBytes = stored.pcap.toByteArray()
            require(pcapBytes.size >= PCAP_GLOBAL_HEADER_BYTES) { "握手记录尚无可导出的 PCAP 数据" }
            StoredPcapExport(generation, directory, pcapBytes)
        }
        exportStoredPcap(requestId, export, "导出握手包 PCAP")
    }

    fun exportDisconnectionPcap(
        requestId: String,
        bssid: String,
        deviceMac: String,
        disconnectionId: String,
    ) {
        val export = synchronized(lock) {
            check(!stopping && captureFile != null) { "监听模式尚未运行" }
            val stored = disconnectionArtifacts[
                DisconnectionKey(bssid, deviceMac, disconnectionId)
            ] ?: error("找不到指定的断开记录")
            val directory = exportDirectory ?: error("监听模式导出目录尚未建立")
            val pcapBytes = stored.pcap.toByteArray()
            require(pcapBytes.size >= PCAP_GLOBAL_HEADER_BYTES) {
                "断开记录尚无可导出的 PCAP 数据"
            }
            StoredPcapExport(generation, directory, pcapBytes)
        }
        exportStoredPcap(requestId, export, "导出断开事件 PCAP")
    }

    private fun exportStoredPcap(
        requestId: String,
        export: StoredPcapExport,
        operation: String,
    ) {
        executor.execute {
            var partial: File? = null
            try {
                check(isCurrentSession(export.sessionGeneration)) { "监听模式会话已结束" }
                require(export.directory.isDirectory || export.directory.mkdirs()) {
                    "无法创建监听模式导出目录"
                }
                val target = uniquePcapFile(export.directory)
                val partialFile = File(target.parentFile, target.name + ".part")
                partial = partialFile
                FileOutputStream(partialFile).use { output ->
                    output.write(export.pcapBytes)
                    output.fd.sync()
                }
                check(isCurrentSession(export.sessionGeneration)) { "监听模式会话已结束" }
                if (!partialFile.renameTo(target)) {
                    throw IOException("无法完成 PCAP 导出")
                }
                onExportCompleted(requestId, target.absolutePath, target.name)
            } catch (error: Throwable) {
                runCatching { partial?.delete() }
                if (isCurrentSession(export.sessionGeneration)) {
                    onExportFailed(requestId, error)
                    reportError(operation, error)
                }
            }
        }
    }

    fun releaseExport(path: String) {
        val target = File(path).canonicalFile
        val directory = synchronized(lock) { exportDirectory?.canonicalFile } ?: return
        if (target.parentFile != directory || target.extension != "pcap") {
            throw SecurityException("拒绝删除监听模式导出目录以外的文件")
        }
        if (target.exists() && !target.delete()) {
            throw IOException("无法删除监听模式临时导出文件: ${target.absolutePath}")
        }
    }

    private fun preparePipes(rootfs: File, preserveCapture: Boolean): PipeFiles {
        val tmp = File(rootfs, "tmp")
        require(tmp.isDirectory || tmp.mkdirs()) {
            "无法创建 rootfs/tmp: ${tmp.absolutePath}"
        }
        val directory = File(tmp, communicationDirectory)
        if (!preserveCapture && directory.exists() && !directory.deleteRecursively()) {
            throw IOException("无法清理监听模式通信目录: ${directory.absolutePath}")
        }
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("无法创建监听模式通信目录: ${directory.absolutePath}")
        }
        Os.chmod(directory.absolutePath, 457)
        val exports = File(directory, EXPORT_DIRECTORY_NAME)
        if (!exports.isDirectory && !exports.mkdirs()) {
            throw IOException("无法创建监听模式导出目录: ${exports.absolutePath}")
        }
        Os.chmod(exports.absolutePath, 493)
        val pipes = PipeFiles(
            directory = directory,
            commandFifoId = UUID.randomUUID().toString(),
            eventFifoId = UUID.randomUUID().toString(),
            exportDirectory = exports,
        )
        synchronized(lock) { pipeFiles = pipes }
        Os.mkfifo(pipes.commandPipe.absolutePath, 384)
        Os.mkfifo(pipes.eventPipe.absolutePath, 384)
        return pipes
    }

    private fun readStatistics(input: FileInputStream, sessionGeneration: Long) {
        val diagnostic = diagnosticSession?.takeIf { it.generation == sessionGeneration }
        val counts = linkedMapOf<String, Long>()
        var countsAt = 0L
        Log.d(TAG, "[MonitorDiagnostic] fifoReaderBegin session=$sessionGeneration")
        try {
            input.use {
                val lines = eventLines(input, sessionGeneration)
                lines.filter(String::isNotBlank).forEach { line ->
                    val started = SystemClock.elapsedRealtime()
                    diagnostic?.apply {
                        phase = "decodeEvent"
                        phaseSince = started
                        lastReceivedAt = started
                        eventCount++
                        characterCount += line.length
                    }
                    val event = JSONObject(line)
                    val type = event.optString("type")
                    val source = event.optString("source", "control")
                    counts["$source:$type"] = (counts["$source:$type"] ?: 0L) + 1L
                    diagnostic?.apply { eventType = type; this.source = source; phase = "handleEvent" }
                    val immediate = when (type) {
                        "captureState", "captureFiles", "captureReset", "commandFailed", "exportFailed" -> true
                        "clearProgress" -> event.optString("stage") != "preparing"
                        else -> false
                    }
                    if (immediate) Log.d(TAG, "[MonitorDiagnostic] eventBegin session=$sessionGeneration type=$type " +
                        "source=$source characters=${line.length} capturing=${event.opt("capturing")} " +
                        "retainPrepared=${event.opt("retainPrepared")} stage=${event.opt("stage")}")
                    handleEvent(event, sessionGeneration)
                    val finished = SystemClock.elapsedRealtime()
                    diagnostic?.apply { lastHandledAt = finished; phase = "waitingEvent"; phaseSince = finished }
                    if (finished - countsAt >= 1000L) {
                        diagnostic?.eventCounts = counts.toString()
                        countsAt = finished
                    }
                    if (immediate || finished - started >= 1000L) Log.d(TAG,
                        "[MonitorDiagnostic] eventEnd session=$sessionGeneration type=$type source=$source elapsedMs=${finished - started}")
                }
            }
            if (synchronized(lock) { generation == sessionGeneration && !stopping }) {
                throw IOException("监听模式统计脚本已关闭 FIFO")
            }
        } catch (error: Throwable) {
            diagnostic?.apply { phase = "readerFailed"; phaseSince = SystemClock.elapsedRealtime() }
            Log.w(TAG, "[MonitorDiagnostic] fifoReaderFailed session=$sessionGeneration " +
                "lastType=${diagnostic?.eventType} lastSource=${diagnostic?.source} errorType=${error.javaClass.name}")
            if (synchronized(lock) { generation == sessionGeneration && !stopping }) {
                failProcess(sessionGeneration, "读取监听模式统计数据", error)
            }
        }
        Log.d(TAG, "[MonitorDiagnostic] fifoReaderEnd session=$sessionGeneration events=${diagnostic?.eventCount}")
    }

    private fun eventLines(input: FileInputStream, session: Long): Sequence<String> = sequence {
        val pending = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (isCurrentSession(session)) {
            val available = input.available()
            if (available == 0) { Thread.sleep(5L); continue }
            val count = input.read(buffer, 0, minOf(buffer.size, available))
            if (count < 0) return@sequence
            var start = 0
            for (index in 0 until count) {
                if (buffer[index] == '\n'.code.toByte()) {
                    pending.write(buffer, start, index - start)
                    yield(pending.toString("UTF-8"))
                    pending.reset()
                    start = index + 1
                }
            }
            pending.write(buffer, start, count - start)
        }
    }

    private fun diagnosticHeartbeat(diagnostic: DiagnosticSession) {
        while (diagnostic.active) {
            try { Thread.sleep(1000L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            if (!diagnostic.active) return
            val now = SystemClock.elapsedRealtime()
            if (now - diagnostic.lastHealthAt > HEALTH_TIMEOUT_MILLIS) {
                failProcess(diagnostic.generation, "监听统计健康检测", IOException("统计脚本健康事件超时，录制已停止，现有抓包文件保留"))
                return
            }
            Log.d(TAG, "[MonitorDiagnostic] heartbeat session=${diagnostic.generation} phase=${diagnostic.phase} " +
                "phaseAgeMs=${now - diagnostic.phaseSince} lastType=${diagnostic.eventType} source=${diagnostic.source} " +
                "events=${diagnostic.eventCount} characters=${diagnostic.characterCount} counts=${diagnostic.eventCounts} " +
                "receiveAgeMs=${if (diagnostic.lastReceivedAt == 0L) -1L else now - diagnostic.lastReceivedAt} " +
                "handledAgeMs=${if (diagnostic.lastHandledAt == 0L) -1L else now - diagnostic.lastHandledAt} " +
                "lastSignalUnixMillis=${diagnostic.lastSignalUnixMillis} state=${diagnostic.state} " +
                "stateAgeMs=${if (diagnostic.stateAt == 0L) -1L else now - diagnostic.stateAt} " +
                "publishedHeaders=${diagnostic.publishedHeaders.get()} publishAgeMs=${if (diagnostic.lastPublishedAt == 0L) -1L else now - diagnostic.lastPublishedAt} " +
                "pages=${diagnostic.pageCount} lastPage=${diagnostic.lastPage}")
        }
    }

    private fun diagnosticStateLocked() {
        diagnosticSession?.stateAt = SystemClock.elapsedRealtime()
        diagnosticSession?.state = "epoch=$mirrorGeneration revision=${changes.revision} capturing=$capturing " +
            "clearing=$clearing stopping=$stopping clearStage=${clearProgress?.stage} " +
            "clearProcessedBytes=${clearProgress?.processedBytes} clearTotalBytes=${clearProgress?.totalBytes} recordedBytes=$recordedBytes " +
            "nonHandshakeBytes=$nonHandshakeBytes parts=${captureParts.size} aps=${activeMirror.accessPoints.size} " +
            "preparedRevision=${preparedMirror.changes.revision} preparedAps=${preparedMirror.accessPoints.size} " +
            "activeHandshakes=${activeHandshakes.size} publishScheduled=$statisticsPublishScheduled"
    }

    private fun handleEvent(event: JSONObject, sessionGeneration: Long) {
        val mirror = synchronized(lock) {
            if (generation != sessionGeneration || stopping) return
            if (event.optString("source") == "retained") preparedMirror else activeMirror
        }
        when (event.optString("type")) {
            "credentialRequest" -> provideCredential(event, sessionGeneration)
            "communicationChanged" -> handleCommunicationChanged(event, sessionGeneration)
            "communicationResult" -> {
                val future = synchronized(lock) {
                    communicationRequests[event.getString("requestId")].takeIf { generation == sessionGeneration && !stopping }
                }
                future?.complete(event)
            }
            "health" -> {
                diagnosticSession?.takeIf { it.generation == sessionGeneration }?.lastHealthAt = SystemClock.elapsedRealtime()
                val mainStalled = event.getLong("mainAgeMillis") > HEALTH_TIMEOUT_MILLIS
                val copyStalled = event.getBoolean("capturing") &&
                    (!event.getBoolean("processAlive") || !event.getBoolean("copyAlive") ||
                        (!event.getBoolean("copyWaitingForPacket") && event.getLong("copyAgeMillis") > HEALTH_TIMEOUT_MILLIS))
                if (mainStalled || copyStalled) throw IOException("监听工作线程无响应：解析=$mainStalled，复制=$copyStalled；现有抓包文件保留")
            }
            "ready" -> synchronized(lock) {
                if (generation != sessionGeneration || stopping) return
                check(communicationEpoch != null) { "容器监听脚本不支持通信存储，请更新容器" }
                processReady
            }?.complete(Unit)
            "captureState" -> {
                val requestId = event.optLong("requestId", -1L)
                val state = event.getBoolean("capturing")
                var requestedState: Boolean? = null
                val request = synchronized(lock) {
                    if (generation != sessionGeneration || stopping) return
                    val sequence = event.getLong("sequence")
                    if (sequence <= captureStateSequence) return
                    captureStateSequence = sequence
                    capturing = state
                    requestedState = requestedCaptureStates.remove(requestId)
                    if (requestId == clearProgress?.operationId) {
                        clearing = false
                        clearProgress = clearProgress?.copy(isRunning = false)
                    }
                    captureRequests.remove(requestId)
                }
                publishEmptyStatistics()
                if (requestedState != null && requestedState != state) {
                    val error = IOException("tcpdump 未保持请求的录制状态：期望 $requestedState，实际 $state")
                    request?.completeExceptionally(error)
                    failProcess(sessionGeneration, "确认录制状态", error)
                } else if (requestId < 0L && !state) {
                    failProcess(sessionGeneration, "录制进程异常结束", IOException("tcpdump 已停止，现有抓包文件保留"))
                } else request?.complete(Unit)
            }
            "captureFiles" -> {
                synchronized(lock) {
                    if (generation != sessionGeneration || stopping) return
                    val paths = event.getJSONArray("paths")
                    captureParts = List(paths.length()) { capturePartLocked(paths.getString(it)) }
                }
            }
            "captureReset" -> {
                synchronized(lock) {
                    if (generation != sessionGeneration || stopping) return
                    communicationEpoch = event.getLong("communicationEpoch")
                    latestCommunicationId = event.getLong("latestCommunicationId")
                    communicationSummaries.clear()
                    if (event.getBoolean("retainPrepared")) {
                        activeMirror = preparedMirror.fork()
                        if (!event.isNull("addedSegment")) {
                            captureParts = captureParts + capturePartLocked(event.getString("addedSegment"))
                        }
                    } else {
                        activeMirror = CaptureMirror()
                        preparedMirror = CaptureMirror()
                        captureParts = listOf(requireNotNull(captureFile))
                    }
                    // 切换预备镜像；App 按新世代通过原有分页接口同步。
                    mirrorGeneration++
                    nonHandshakeBytes = 0L
                    recordedBytes = recordedSizeLocked()
                }
                publishEmptyStatistics()
            }
            "captureSizes" -> {
                val changed = synchronized(lock) {
                    if (generation != sessionGeneration || stopping) return
                    val bytes = event.getLong("nonHandshakeBytes")
                    require(bytes >= 0L) { "可清理大小不能为负数" }
                    val total = if (clearing) recordedBytes else recordedSizeLocked()
                    (nonHandshakeBytes != bytes || recordedBytes != total).also {
                        nonHandshakeBytes = bytes
                        recordedBytes = total
                    }
                }
                if (changed) scheduleStatisticsPublish(sessionGeneration)
            }
            "clearProgress" -> {
                synchronized(lock) {
                    if (generation != sessionGeneration || stopping) return
                    clearProgress = clearProgress?.copy(
                        stage = when (event.getString("stage")) {
                            "preparing" -> MonitorCaptureClearStage.PREPARING
                            "switching" -> MonitorCaptureClearStage.SWITCHING
                            "finished" -> MonitorCaptureClearStage.FINISHED
                            else -> throw IOException("未知清理阶段: $event")
                        },
                        processedBytes = event.getLong("processedBytes").coerceAtLeast(0L),
                        totalBytes = event.getLong("totalBytes").coerceAtLeast(0L),
                    )
                }
                publishEmptyStatistics()
            }
            "statistics" -> handleStatistics(event, sessionGeneration, mirror)
            "exportCompleted" -> handleExportCompleted(event, sessionGeneration)
            "handshakeData" -> handleHandshakeData(event, sessionGeneration, mirror)
            "handshakeValidation" -> handleHandshakeValidation(event, sessionGeneration, mirror)
            "handshakeFinished" -> handleHandshakeFinished(event, sessionGeneration, mirror)
            "disconnectionData" -> handleDisconnectionData(event, sessionGeneration, mirror)
            "exportFailed" -> {
                if (isCurrentSession(sessionGeneration)) {
                    val error = IOException(event.optString("message", "Python导出失败"))
                    onExportFailed(event.getString("requestId"), error)
                    reportError("导出监听模式PCAP", error)
                }
            }
            "commandFailed" -> {
                if (isCurrentSession(sessionGeneration)) {
                    val error = IOException(event.optString("message", "Python 命令处理失败"))
                    val request = synchronized(lock) {
                        val id = event.optLong("requestId", -1L)
                        requestedCaptureStates.remove(id)
                        captureRequests.remove(id)
                    }
                    if (request != null) request.completeExceptionally(error)
                    else reportError("处理监听模式命令", error)
                }
            }
            else -> throw IOException("监听模式统计脚本返回未知事件: $event")
        }
    }

    private fun handleStatistics(event: JSONObject, sessionGeneration: Long, mirror: CaptureMirror) {
        val changes = mirror.changes
        val accessPoints = mirror.accessPoints
        val active = synchronized(lock) {
            captureFile.takeIf { generation == sessionGeneration && !stopping }
        } != null
        if (!active) return
        val accessPointUpdates = event.optJSONArray("accessPointUpdates")
        if (accessPointUpdates != null && accessPointUpdates.length() > 0) {
            synchronized(lock) {
                if (generation != sessionGeneration || stopping) return
                for (index in 0 until accessPointUpdates.length()) {
                    val item = accessPointUpdates.getJSONObject(index)
                    val bssid = item.getString("bssid")
                    val accessPoint = accessPoints.getOrPut(bssid) {
                        MutableAccessPoint(bssid = bssid)
                    }
                    if (!item.isNull("ssid")) {
                        accessPoint.ssid = item.getString("ssid")
                    }
                    accessPoint.ssidVisibility = when (item.optString("ssidVisibility")) {
                        "hidden" -> MonitorSsidVisibility.HIDDEN
                        "visible" -> MonitorSsidVisibility.VISIBLE
                        else -> MonitorSsidVisibility.UNKNOWN
                    }
                    accessPoint.securityProtocols = buildList {
                        val protocols = item.getJSONArray("securityProtocols")
                        for (protocolIndex in 0 until protocols.length()) {
                            add(
                                when (protocols.getString(protocolIndex)) {
                                    "wpa" -> MonitorSecurityProtocol.WPA
                                    "wpa2" -> MonitorSecurityProtocol.WPA2
                                    else -> throw IOException(
                                        "未知监听模式安全协议: ${protocols.getString(protocolIndex)}",
                                    )
                                },
                            )
                        }
                    }
                    accessPoint.signal = parseSignal(item.optJSONObject("signal"))
                    changes.put("ap:$bssid", MonitorChange.AccessPoint(accessPoint.toMetadata()))
                    val devices = item.getJSONArray("devices")
                    for (deviceIndex in 0 until devices.length()) {
                        val deviceJson = devices.getJSONObject(deviceIndex)
                        val mac = deviceJson.getString("mac")
                        val communication = if (mirror === activeMirror) communicationSummaries[bssid to mac] else null
                        accessPoint.devices[mac] = MonitorDevice(
                            mac = mac,
                            name = if (deviceJson.isNull("name")) {
                                null
                            } else {
                                deviceJson.getString("name").takeIf(String::isNotBlank)
                            },
                            frameGroups = parseFrameGroups(deviceJson),
                            handshakes = emptyList(),
                            realtime = MonitorDeviceRealtime(
                                uploadBytesPerSecond = deviceJson.optLong(
                                    "uploadBytesPerSecond",
                                    0L,
                                ),
                                downloadBytesPerSecond = deviceJson.optLong(
                                    "downloadBytesPerSecond",
                                    0L,
                                ),
                                signal = parseSignal(deviceJson.optJSONObject("signal")),
                            ),
                            probeOnly = deviceJson.optBoolean("probeOnly", false),
                            protocol = when (deviceJson.optString("protocol")) {
                                "open" -> MonitorDeviceProtocol.OPEN
                                "wpaPsk" -> MonitorDeviceProtocol.WPA_PSK
                                "wpa2Psk" -> MonitorDeviceProtocol.WPA2_PSK
                                "wpa2PskSha256" -> MonitorDeviceProtocol.WPA2_PSK_SHA256
                                "sae" -> MonitorDeviceProtocol.SAE
                                "owe" -> MonitorDeviceProtocol.OWE
                                "other" -> MonitorDeviceProtocol.OTHER
                                else -> MonitorDeviceProtocol.UNKNOWN
                            },
                            decryptionStatus = when (deviceJson.optString("decryptionStatus")) {
                                "plaintext" -> MonitorDecryptionStatus.PLAINTEXT
                                "noPassword" -> MonitorDecryptionStatus.NO_PASSWORD
                                "passwordMismatch" -> MonitorDecryptionStatus.PASSWORD_MISMATCH
                                "incompleteHandshake" -> MonitorDecryptionStatus.INCOMPLETE_HANDSHAKE
                                "ready" -> MonitorDecryptionStatus.READY
                                "secure" -> MonitorDecryptionStatus.SECURE
                                "unsupported" -> MonitorDecryptionStatus.UNSUPPORTED
                                "loading" -> MonitorDecryptionStatus.LOADING
                                else -> MonitorDecryptionStatus.PROTOCOL_UNKNOWN
                            },
                            communicationCount = communication?.count ?: 0L,
                            communicationRevision = communication?.revision ?: 0L,
                            parsedCommunicationCount = communication?.parsed ?: 0L,
                        )
                        changes.put("device:$bssid:$mac", MonitorChange.Device(bssid, accessPoint.devices.getValue(mac)))
                    }
                }
            }
            if (synchronized(lock) { mirror === activeMirror }) scheduleStatisticsPublish(sessionGeneration)
        }
    }

    private fun parseFrameGroups(deviceJson: JSONObject): List<MonitorFrameGroupStatistics> {
        val groups = deviceJson.getJSONArray("frameGroups")
        return buildList(groups.length()) {
            for (groupIndex in 0 until groups.length()) {
                val group = groups.getJSONObject(groupIndex)
                val subtypes = group.getJSONArray("subtypes")
                add(
                    MonitorFrameGroupStatistics(
                        id = group.getString("id"),
                        displayName = group.getString("displayName"),
                        packetCount = group.getLong("packetCount"),
                        byteCount = group.getLong("byteCount"),
                        subtypes = buildList(subtypes.length()) {
                            for (subtypeIndex in 0 until subtypes.length()) {
                                val subtype = subtypes.getJSONObject(subtypeIndex)
                                add(
                                    MonitorFrameSubtypeStatistics(
                                        id = subtype.getString("id"),
                                        displayName = subtype.getString("displayName"),
                                        packetCount = subtype.getLong("packetCount"),
                                        byteCount = subtype.getLong("byteCount"),
                                    ),
                                )
                            }
                        },
                    ),
                )
            }
        }
    }

    private fun parseHandshakeStep(value: String): MonitorHandshakeStep = when (value) {
        "authentication" -> MonitorHandshakeStep.AUTHENTICATION
        "association" -> MonitorHandshakeStep.ASSOCIATION
        "eapol1" -> MonitorHandshakeStep.EAPOL_MESSAGE_1
        "eapol2" -> MonitorHandshakeStep.EAPOL_MESSAGE_2
        "eapol3" -> MonitorHandshakeStep.EAPOL_MESSAGE_3
        "eapol4" -> MonitorHandshakeStep.EAPOL_MESSAGE_4
        "disconnection" -> MonitorHandshakeStep.DISCONNECTION
        else -> throw IOException("未知握手阶段: $value")
    }

    private fun parseHandshakeFailureReason(value: String): MonitorHandshakeFailureReason =
        when (value) {
            "routerRejectedConnection" ->
                MonitorHandshakeFailureReason.ROUTER_REJECTED_CONNECTION
            "m2RetryLimitExceeded" ->
                MonitorHandshakeFailureReason.M2_RETRY_LIMIT_EXCEEDED
            "disconnectedAfterM2" ->
                MonitorHandshakeFailureReason.DISCONNECTED_AFTER_M2
            "disconnectedDuringHandshake" ->
                MonitorHandshakeFailureReason.DISCONNECTED_DURING_HANDSHAKE
            "replacedByNewAttempt" ->
                MonitorHandshakeFailureReason.REPLACED_BY_NEW_ATTEMPT
            else -> throw IOException("未知握手失败原因: $value")
        }

    private fun parseHandshakeCaptureQuality(value: String): MonitorHandshakeCaptureQuality =
        when (value) {
            "complete" -> MonitorHandshakeCaptureQuality.COMPLETE
            "dataIncomplete" -> MonitorHandshakeCaptureQuality.DATA_INCOMPLETE
            "partiallyMissing" -> MonitorHandshakeCaptureQuality.PARTIALLY_MISSING
            else -> throw IOException("未知握手捕获质量: $value")
        }

    private fun handleHandshakeData(event: JSONObject, sessionGeneration: Long, mirror: CaptureMirror) {
        val activeHandshakes = mirror.activeHandshakes
        val handshakeArtifacts = mirror.handshakeArtifacts
        val handshake = event.getJSONObject("handshake")
        val key = parseHandshakeKey(handshake)
        val sequence = event.getInt("sequence")
        val part = decodeBase64(event.getString("pcapPartBase64"), "握手 PCAP 分块")
        require(part.isNotEmpty() && part.size <= MAX_HANDSHAKE_EVENT_PART_BYTES) {
            "Python 返回的握手 PCAP 分块长度无效"
        }
        synchronized(lock) {
            if (generation != sessionGeneration || stopping) return
            val stored = handshakeArtifacts.getOrPut(key) {
                require(sequence == 0) { "握手 PCAP 首个分块序号必须为 0" }
                val header = decodeBase64(
                    event.getString("pcapHeaderBase64"),
                    "握手 PCAP 文件头",
                )
                requireValidPcapHeader(header)
                MutableStoredHandshake(
                    key = key,
                    startedAtMillis = handshake.getLong("startUnixMillis"),
                ).also { it.pcap.write(header); activeHandshakes.add(key) }
            }
            require(sequence == stored.nextSequence) {
                "握手 PCAP 分块序号不连续，预期 ${stored.nextSequence}，实际 $sequence"
            }
            require(
                stored.pcap.size() + stored.pendingPacket.size() + part.size <=
                    MAX_HANDSHAKE_PCAP_BYTES,
            ) {
                "握手 PCAP 超过服务缓存上限"
            }
            stored.pendingPacket.write(part)
            if (event.getBoolean("packetComplete")) {
                stored.pcap.write(stored.pendingPacket.toByteArray())
                stored.pendingPacket.reset()
                stored.completedPacketCount += 1
            }
            stored.nextSequence += 1
            applyHandshakeMetadata(stored, handshake)
            synchronizeHandshakeRecordsLocked(key, mirror)
        }
        if (synchronized(lock) { mirror === activeMirror }) scheduleStatisticsPublish(sessionGeneration)
    }

    private fun handleHandshakeValidation(event: JSONObject, sessionGeneration: Long, mirror: CaptureMirror) {
        val handshakeArtifacts = mirror.handshakeArtifacts
        val handshake = event.getJSONObject("handshake")
        val key = parseHandshakeKey(handshake)
        val hc22000 = event.getString("hc22000")
        require(hc22000.length <= MAX_HC22000_LENGTH && hc22000.startsWith("WPA*02*")) {
            "Python 返回的 HC22000 文本无效"
        }
        synchronized(lock) {
            if (generation != sessionGeneration || stopping) return
            val stored = handshakeArtifacts[key] ?: error("收到 HC22000 时握手数据尚未建立")
            stored.hc22000 = hc22000
            applyHandshakeMetadata(stored, handshake)
            synchronizeHandshakeRecordsLocked(key, mirror)
        }
        if (synchronized(lock) { mirror === activeMirror }) scheduleStatisticsPublish(sessionGeneration)
    }

    private fun handleHandshakeFinished(event: JSONObject, sessionGeneration: Long, mirror: CaptureMirror) {
        val activeHandshakes = mirror.activeHandshakes
        val handshakeArtifacts = mirror.handshakeArtifacts
        val handshake = event.getJSONObject("handshake")
        val key = parseHandshakeKey(handshake)
        synchronized(lock) {
            if (generation != sessionGeneration || stopping) return
            val stored = handshakeArtifacts[key] ?: error("收到结束事件时握手数据尚未建立")
            applyHandshakeMetadata(stored, handshake)
            require(stored.pendingPacket.size() == 0) {
                "握手结束时仍有未完成的 PCAP 数据包分块"
            }
            require(stored.completedPacketCount == stored.exportPacketCount) {
                "握手结束时 PCAP 包数量不一致，服务收到 ${stored.completedPacketCount} 个，" +
                    "Python 声明 ${stored.exportPacketCount} 个"
            }
            stored.status = when (handshake.getString("status")) {
                "success" -> MonitorHandshakeStatus.SUCCESS
                "failed" -> MonitorHandshakeStatus.FAILED
                "unknown" -> MonitorHandshakeStatus.UNKNOWN
                else -> throw IOException("握手结束事件包含无效状态: $handshake")
            }
            stored.finishedAtMillis = handshake.getLong("lastUnixMillis")
            activeHandshakes.remove(key)
            synchronizeHandshakeRecordsLocked(key, mirror)
        }
        if (synchronized(lock) { mirror === activeMirror }) scheduleStatisticsPublish(sessionGeneration)
    }

    private fun handleDisconnectionData(event: JSONObject, sessionGeneration: Long, mirror: CaptureMirror) {
        val changes = mirror.changes
        val disconnectionArtifacts = mirror.disconnectionArtifacts
        val disconnection = event.getJSONObject("disconnection")
        val key = DisconnectionKey(
            bssid = disconnection.getString("bssid"),
            deviceMac = disconnection.getString("deviceMac"),
            disconnectionId = disconnection.getString("id"),
        )
        val sequence = event.getInt("sequence")
        val part = decodeBase64(event.getString("pcapPartBase64"), "断开事件 PCAP 分块")
        require(part.isNotEmpty() && part.size <= MAX_HANDSHAKE_EVENT_PART_BYTES) {
            "Python 返回的断开事件 PCAP 分块长度无效"
        }
        synchronized(lock) {
            if (generation != sessionGeneration || stopping) return
            val stored = disconnectionArtifacts.getOrPut(key) {
                require(sequence == 0) { "断开事件 PCAP 首个分块序号必须为 0" }
                val header = decodeBase64(
                    event.getString("pcapHeaderBase64"),
                    "断开事件 PCAP 文件头",
                )
                requireValidPcapHeader(header)
                MutableStoredDisconnection(
                    key = key,
                    timestampUnixMillis = disconnection.getLong("timestampUnixMillis"),
                    type = when (disconnection.getString("disconnectionType")) {
                        "disassociation" -> MonitorDisconnectionType.DISASSOCIATION
                        "deauthentication" -> MonitorDisconnectionType.DEAUTHENTICATION
                        else -> throw IOException("未知断开事件类型: $disconnection")
                    },
                    reasonCode = if (disconnection.isNull("reasonCode")) {
                        null
                    } else {
                        disconnection.getInt("reasonCode")
                    },
                    exportPacketCount = disconnection.getInt("exportPacketCount"),
                ).also { it.pcap.write(header) }
            }
            require(sequence == stored.nextSequence) {
                "断开事件 PCAP 分块序号不连续，预期 ${stored.nextSequence}，实际 $sequence"
            }
            require(stored.pcap.size() + stored.pendingPacket.size() + part.size <=
                MAX_HANDSHAKE_PCAP_BYTES) {
                "断开事件 PCAP 超过服务缓存上限"
            }
            stored.pendingPacket.write(part)
            if (event.getBoolean("packetComplete")) {
                stored.pcap.write(stored.pendingPacket.toByteArray())
                stored.pendingPacket.reset()
                stored.completed = true
                changes.put("disconnection:${key.bssid}:${key.deviceMac}:${key.disconnectionId}", MonitorChange.Disconnection(stored.toRecord()))
            }
            stored.nextSequence += 1
        }
        if (synchronized(lock) { mirror === activeMirror }) scheduleStatisticsPublish(sessionGeneration)
    }

    private fun parseHandshakeKey(handshake: JSONObject): HandshakeKey = HandshakeKey(
        bssid = handshake.getString("bssid"),
        deviceMac = handshake.getString("deviceMac"),
        handshakeId = handshake.getString("id"),
    )

    private fun applyHandshakeMetadata(
        stored: MutableStoredHandshake,
        handshake: JSONObject,
    ) {
        stored.captureQuality = parseHandshakeCaptureQuality(
            handshake.getString("captureQuality"),
        )
        stored.capturedSteps = buildList {
            val steps = handshake.getJSONArray("capturedSteps")
            for (index in 0 until steps.length()) {
                add(parseHandshakeStep(steps.getString(index)))
            }
        }
        stored.capturedPacketTypes = handshake.optJSONArray("capturedPacketTypes")?.let { types ->
            List(types.length()) { MonitorHandshakePacketType.valueOf(types.getString(it)) }
        }.orEmpty()
        stored.failedAtStep = if (handshake.isNull("failedAtStep")) {
            null
        } else {
            parseHandshakeStep(handshake.getString("failedAtStep"))
        }
        stored.failureReason = if (handshake.isNull("failureReason")) {
            null
        } else {
            parseHandshakeFailureReason(handshake.getString("failureReason"))
        }
        stored.m2AttemptCount = handshake.getInt("m2AttemptCount")
        stored.exportPacketCount = handshake.getInt("exportPacketCount")
    }

    private fun synchronizeHandshakeRecordsLocked(key: HandshakeKey, mirror: CaptureMirror = activeMirror) {
        val stored = mirror.handshakeArtifacts[key] ?: return
        val record = stored.toRecord()
        // PCAP 分块先于校验文本抵达；能够校验之后才允许出现在任何列表中。
        if (!record.canValidate) return
        mirror.changes.put("handshake:${key.bssid}:${key.deviceMac}:${key.handshakeId}",
            MonitorChange.Handshake(key.bssid, key.deviceMac, record))
    }

    private fun MutableAccessPoint.toMetadata() = MonitorAccessPoint(
        bssid = bssid, ssid = ssid, ssidVisibility = ssidVisibility,
        securityProtocols = securityProtocols, signal = signal, devices = emptyList(),
    )

    private fun statisticsSnapshotLocked(): MonitorModeStatistics {
        val channel = captureChannel()
        return MonitorModeStatistics(
            sessionGeneration = mirrorGeneration, revision = changes.revision,
            recordedBytes = recordedBytes, channel = channel?.channel ?: 0,
            frequencyMhz = channel?.frequencyMhz ?: 0, nonHandshakeBytes = nonHandshakeBytes,
        )
    }

    fun worldCaptureFiles(): List<File> = synchronized(lock) { captureParts.toList() }

    fun worldAccessPoints(): List<MonitorAccessPoint> = synchronized(lock) {
        activeMirror.accessPoints.values.map { it.toMetadata().copy(devices = it.devices.values.toList()) }
    }

    fun worldEntityCounts(): Triple<Int, Int, Long> = synchronized(lock) {
        Triple(activeMirror.accessPoints.size, activeMirror.disconnectionArtifacts.values.count { it.completed }, changes.revision)
    }

    fun accessPointPage(sessionGeneration: Long, after: String?): MonitorAccessPointPage = synchronized(lock) {
        val reset = sessionGeneration != 0L && sessionGeneration != mirrorGeneration
        val rows = activeMirror.accessPoints.values.map { point ->
            val matching = activeMirror.handshakeArtifacts.values.filter {
                it.key.bssid.equals(point.bssid, true) && it.toRecord().canValidate
            }
            point.bssid.lowercase() to MonitorAccessPointSummary(
                bssid = point.bssid,
                ssid = point.ssid,
                ssidVisibility = point.ssidVisibility,
                securityProtocols = point.securityProtocols,
                signal = point.signal,
                deviceCount = point.devices.size,
                handshakeDeviceCount = matching.asSequence()
                    .filter { it.toRecord().isSuccessfulHandshake() }
                    .map { it.key.deviceMac.lowercase() }
                    .distinct()
                    .count(),
            )
        }.sortedBy { it.first }.after(if (reset) null else after)
        val page = boundedPage(rows) { next, values ->
            MonitorAccessPointPage(mirrorGeneration, changes.revision, reset, next, values)
        }
        MonitorAccessPointPage(mirrorGeneration, changes.revision, reset, page.nextAfter, page.values)
    }

    fun devicePage(sessionGeneration: Long, bssid: String, after: String?): MonitorDevicePage = synchronized(lock) {
        val reset = sessionGeneration != 0L && sessionGeneration != mirrorGeneration
        val point = activeMirror.accessPoints.values.firstOrNull { it.bssid.equals(bssid, true) }
        val rows = point?.devices?.values.orEmpty().map { device ->
            val handshakes = activeMirror.handshakeArtifacts.values.asSequence()
                .filter { it.key.bssid.equals(bssid, true) && it.key.deviceMac.equals(device.mac, true) }
                .map { it.toRecord() }
                .filter { it.canValidate }
                .toList()
            device.mac.lowercase() to device.copy(
                handshakes = emptyList(),
                handshakeCount = handshakes.size,
                successfulHandshakeCount = handshakes.count { it.isSuccessfulHandshake() },
            )
        }.sortedBy { it.first }.after(if (reset) null else after)
        val page = boundedPage(rows) { next, values ->
            MonitorDevicePage(mirrorGeneration, changes.revision, reset, next, values)
        }
        MonitorDevicePage(mirrorGeneration, changes.revision, reset, page.nextAfter, page.values)
    }

    fun handshakePage(
        sessionGeneration: Long,
        bssid: String,
        mac: String,
        after: String?,
    ): MonitorHandshakePage = synchronized(lock) {
        val reset = sessionGeneration != 0L && sessionGeneration != mirrorGeneration
        val rows = activeMirror.handshakeArtifacts.values.asSequence()
            .filter { it.key.bssid.equals(bssid, true) && it.key.deviceMac.equals(mac, true) }
            .map { it.toRecord() }
            .filter { it.canValidate }
            .map { it.id to it }
            .sortedBy { it.first }
            .toList()
            .after(if (reset) null else after)
        val page = boundedPage(rows) { next, values ->
            MonitorHandshakePage(mirrorGeneration, changes.revision, reset, next, values)
        }
        MonitorHandshakePage(mirrorGeneration, changes.revision, reset, page.nextAfter, page.values)
    }

    fun disconnectionPage(sessionGeneration: Long, after: String?): MonitorDisconnectionPage = synchronized(lock) {
        val reset = sessionGeneration != 0L && sessionGeneration != mirrorGeneration
        val rows = activeMirror.disconnectionArtifacts.values.asSequence()
            .filter { it.completed }
            .map { stored ->
                val value = stored.toRecord()
                "%020d:%s:%s:%s".format(value.timestampUnixMillis, value.bssid, value.deviceMac, value.id) to value
            }
            .sortedBy { it.first }
            .toList()
            .after(if (reset) null else after)
        val page = boundedPage(rows) { next, values ->
            MonitorDisconnectionPage(mirrorGeneration, changes.revision, reset, next, values)
        }
        MonitorDisconnectionPage(mirrorGeneration, changes.revision, reset, page.nextAfter, page.values)
    }

    private data class EntityPage<T>(val nextAfter: String?, val values: List<T>)

    private fun <T> List<Pair<String, T>>.after(cursor: String?): List<Pair<String, T>> =
        if (cursor == null) this else dropWhile { it.first <= cursor }

    private fun <T> boundedPage(
        rows: List<Pair<String, T>>,
        build: (String?, List<T>) -> Parcelable,
    ): EntityPage<T> {
        val selected = ArrayList<T>(minOf(rows.size, 100))
        var consumed = 0
        for ((index, row) in rows.withIndex()) {
            val candidate = selected + row.second
            val next = if (index < rows.lastIndex) row.first else null
            val size = PagedDataTransport.bytes(build(next, candidate)).size
            require(size <= PagedDataTransport.MAX_PAGE_BYTES || selected.isNotEmpty()) {
                "单个监听实体超出分页预算"
            }
            if (size > PagedDataTransport.MAX_PAGE_BYTES || selected.size >= 100) break
            selected += row.second
            consumed++
        }
        val next = if (consumed < rows.size && consumed > 0) rows[consumed - 1].first else null
        return EntityPage(next, selected)
    }

    private fun MonitorHandshakeRecord.isSuccessfulHandshake(): Boolean =
        status == MonitorHandshakeStatus.SUCCESS &&
            captureQuality == MonitorHandshakeCaptureQuality.COMPLETE

    fun changesPage(sessionGeneration: Long, afterRevision: Long): MonitorChangesPage = synchronized(lock) {
        require(afterRevision >= 0L) { "监听同步版本不能为负数" }
        val started = SystemClock.elapsedRealtime()
        val page = changes.page(statisticsSnapshotLocked(), if (sessionGeneration == mirrorGeneration) afterRevision else 0L)
        diagnosticSession?.let { diagnostic ->
            diagnostic.pageCount++
            diagnostic.lastPage = "requestedEpoch=$sessionGeneration after=$afterRevision epoch=${page.header.sessionGeneration} " +
                "revision=${page.header.revision} next=${page.nextRevision} count=${page.changes.size} elapsedMs=${SystemClock.elapsedRealtime() - started}"
            if (started - diagnostic.lastPageAt >= 1000L || sessionGeneration != mirrorGeneration) {
                diagnostic.lastPageAt = started
                Log.d(TAG, "[MonitorDiagnostic] changesPage session=${diagnostic.generation} ${diagnostic.lastPage}")
            }
        }
        page
    }

    private fun decodeBase64(value: String, name: String): ByteArray = try {
        Base64.decode(value, Base64.NO_WRAP)
    } catch (error: IllegalArgumentException) {
        throw IOException("$name Base64 无效", error)
    }

    private fun requireValidPcapHeader(header: ByteArray) {
        require(header.size == PCAP_GLOBAL_HEADER_BYTES) { "握手 PCAP 文件头长度无效" }
        val magic = header.copyOfRange(0, 4)
        require(PCAP_MAGIC_VALUES.any { magic.contentEquals(it) }) {
            "握手 PCAP 文件头格式无效"
        }
    }

    private fun handleExportCompleted(event: JSONObject, sessionGeneration: Long) {
        val directory = synchronized(lock) {
            exportDirectory?.takeIf { generation == sessionGeneration && !stopping }
        } ?: return
        val containerPath = event.getString("path")
        val fileName = event.getString("fileName")
        if (File(containerPath).name != fileName || !fileName.endsWith(".pcap")) {
            throw IOException("Python 返回了无效的 PCAP 文件名: $event")
        }
        val target = File(directory, fileName).canonicalFile
        if (target.parentFile != directory.canonicalFile || !target.isFile) {
            throw IOException("Python 返回的 PCAP 路径不在导出目录内: $event")
        }
        onExportCompleted(event.getString("requestId"), target.absolutePath, fileName)
    }

    private fun uniquePcapFile(directory: File): File {
        var timestamp = System.currentTimeMillis()
        while (true) {
            val target = File(directory, "$timestamp.pcap")
            if (!target.exists() && !File(directory, "$timestamp.pcap.part").exists()) {
                return target
            }
            timestamp += 1L
        }
    }

    private fun parseSignal(value: JSONObject?): MonitorSignalStatistics? {
        value ?: return null
        return MonitorSignalStatistics(
            latestDbm = value.getInt("latestDbm"),
            averageDbm = value.getDouble("averageDbm").toFloat(),
            minimumDbm = value.getInt("minimumDbm"),
            maximumDbm = value.getInt("maximumDbm"),
            sampleCount = value.getInt("sampleCount"),
            lastSeenUnixMillis = value.getLong("lastSeenUnixMillis"),
        ).also { signal ->
            diagnosticSession?.let { it.lastSignalUnixMillis = maxOf(it.lastSignalUnixMillis, signal.lastSeenUnixMillis) }
        }
    }

    /** 只接收主文件和本会话 capture 目录内的 PCAP 段。 */
    private fun capturePartLocked(path: String): File {
        val main = requireNotNull(captureFile).canonicalFile
        val rootfs = requireNotNull(main.parentFile?.parentFile)
        val part = File(rootfs, path.removePrefix("/")).canonicalFile
        val directory = File(File(terminalManager.rootfsPathForFifo(), "tmp"), "$communicationDirectory/capture").canonicalFile
        require(part == main || (part.parentFile == directory && part.extension == "pcap")) {
            "录制分段路径超出本会话范围"
        }
        return part
    }

    private fun recordedSizeLocked(): Long {
        var total = 0L
        var headers = 0
        for (file in captureParts) {
            val size = file.length().coerceAtLeast(0L)
            if (size >= PCAP_GLOBAL_HEADER_BYTES) {
                total += size
                headers++
            }
        }
        return total - (headers - 1).coerceAtLeast(0) * PCAP_GLOBAL_HEADER_BYTES.toLong()
    }

    private fun pollRecordedBytes(sessionGeneration: Long) {
        var diagnosticAt = 0L
        while (isCurrentSession(sessionGeneration)) {
            val update = synchronized(lock) {
                if (generation != sessionGeneration || stopping) return
                // 分段导出的逻辑大小只含一个全局文件头；清理切换时由事件原子更新。
                val nextBytes = recordedSizeLocked()
                if (clearing || recordedBytes == nextBytes) null
                else {
                    recordedBytes = nextBytes
                    mirrorGeneration to nextBytes
                }
            }
            update?.let { (epoch, bytes) -> onRecordedBytesChanged(epoch, bytes) }
            val now = SystemClock.elapsedRealtime()
            if (now - diagnosticAt >= 1000L) {
                synchronized(lock) { diagnosticStateLocked() }
                diagnosticAt = now
            }
            try {
                Thread.sleep(RECORDED_BYTES_POLL_INTERVAL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun scheduleStatisticsPublish(sessionGeneration: Long) {
        val shouldSchedule = synchronized(lock) {
            if (generation != sessionGeneration || stopping || statisticsPublishScheduled) {
                false
            } else {
                statisticsPublishScheduled = true
                true
            }
        }
        if (!shouldSchedule) return
        executor.execute {
            try {
                Thread.sleep(STATISTICS_PUBLISH_INTERVAL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@execute
            }
            val snapshot = synchronized(lock) {
                if (generation != sessionGeneration || stopping) return@synchronized null
                statisticsPublishScheduled = false
                diagnosticStateLocked()
                statisticsSnapshotLocked()
            }
            snapshot?.let {
                diagnosticSession?.apply { publishedHeaders.incrementAndGet(); lastPublishedAt = SystemClock.elapsedRealtime() }
                onStatisticsChanged(it)
            }
        }
    }

    fun statisticsHeader(): MonitorModeStatistics = synchronized(lock) { statisticsSnapshotLocked() }

    fun isCurrentSnapshot(sessionGeneration: Long): Boolean = synchronized(lock) {
        mirrorGeneration == sessionGeneration && !stopping && captureFile != null
    }

    fun isCurrentSession(sessionGeneration: Long): Boolean = synchronized(lock) {
        generation == sessionGeneration && !stopping
    }

    private fun publishEmptyStatistics() {
        val statistics = synchronized(lock) {
            diagnosticStateLocked()
            statisticsSnapshotLocked()
        }
        diagnosticSession?.apply { publishedHeaders.incrementAndGet(); lastPublishedAt = SystemClock.elapsedRealtime() }
        onStatisticsChanged(statistics)
    }

    private fun handleTerminalExit(
        terminalId: Long,
        exitCode: Int,
        terminalName: String,
    ) {
        val session = synchronized(lock) {
            generation.takeIf { !stopping && statisticsTerminalId == terminalId }
        }
        if (session != null) {
            failProcess(session, "${terminalName}意外退出",
                IllegalStateException("终端 $terminalId 已退出，退出码 $exitCode"))
        }
    }

    private fun takePendingCommandsLocked(): List<CompletableFuture<*>> =
        (captureRequests.values.toList() + listOfNotNull(processReady) + communicationRequests.values).also {
            captureRequests.clear()
            requestedCaptureStates.clear()
            communicationRequests.clear()
            processReady = null
        }

    private fun failProcess(session: Long, operation: String, error: Throwable, reportFailure: Boolean = true,
                            clearOperationId: Long? = null): Boolean {
        val resources = synchronized(lock) {
            if (generation != session || stopping) return false
            if (clearOperationId != null && (!clearing || clearProgress?.operationId != clearOperationId)) return false
            generation++
            diagnosticSession?.active = false
            Resources(null, statisticsTerminalId, eventInput, commandWriter, null,
                takePendingCommandsLocked()).also {
                statisticsTerminalId = null
                eventInput = null
                commandWriter = null
                capturing = false
                clearing = false
                statisticsPublishScheduled = false
                clearProgress = clearProgress?.copy(isRunning = false)
            }
        }
        resources.pending.forEach { it.completeExceptionally(error) }
        resources.statisticsTerminalId?.let { terminalManager.stopTerminal(it, reason = operation) }
        runCatching { resources.commandWriter?.close() }
        runCatching { resources.eventInput?.close() }
        publishEmptyStatistics()
        onExportFailed(null, error)
        if (reportFailure) reportError(operation, error)
        return true
    }

    fun interruptClear(operationId: Long): Boolean {
        val session = synchronized(lock) { generation }
        return failProcess(session, "用户强制中断抓包清理", IOException("用户强制中断抓包清理"),
            reportFailure = false, clearOperationId = operationId)
    }

    fun abortProcess(error: Throwable) {
        val session = synchronized(lock) {
            generation.takeIf { statisticsTerminalId != null || eventInput != null }
        } ?: return
        // 调用方负责发布此操作的失败；这里仅释放进程与通信资源。
        failProcess(session, "终止无响应的监听统计进程", error, reportFailure = false)
    }

    private fun reportError(operation: String, error: Throwable) {
        Log.e(TAG, "$operation 失败：${error.message}", error)
        onError(operation, error)
    }

    private data class Resources(
        val captureTerminalId: Long?,
        val statisticsTerminalId: Long?,
        val eventInput: FileInputStream?,
        val commandWriter: FileOutputStream?,
        val pipeFiles: PipeFiles?,
        val pending: List<CompletableFuture<*>> = emptyList(),
    )

    private data class CommunicationSummary(val count: Long, val revision: Long, val parsed: Long)

    private data class PipeFiles(
        val directory: File,
        val commandFifoId: String,
        val eventFifoId: String,
        val exportDirectory: File,
    ) {
        val commandPipe: File get() = File(directory, commandFifoId)
        val eventPipe: File get() = File(directory, eventFifoId)
    }

    private data class HandshakeKey(
        val bssid: String,
        val deviceMac: String,
        val handshakeId: String,
    )

    private data class DisconnectionKey(
        val bssid: String,
        val deviceMac: String,
        val disconnectionId: String,
    )

    /** 清理切换只复制索引和可变元数据，握手 PCAP 的不可变块共享。 */
    private class SharedPcapBuffer private constructor(
        private var tail: Part?,
        private var byteCount: Int,
    ) {
        private class Part(val previous: Part?, val bytes: ByteArray)
        constructor() : this(null, 0)
        fun write(bytes: ByteArray) {
            tail = Part(tail, bytes)
            byteCount += bytes.size
        }
        fun size(): Int = byteCount
        fun fork(): SharedPcapBuffer = SharedPcapBuffer(tail, byteCount)
        fun toByteArray(): ByteArray {
            val result = ByteArray(byteCount)
            var offset = byteCount
            var part = tail
            while (part != null) {
                offset -= part.bytes.size
                part.bytes.copyInto(result, offset)
                part = part.previous
            }
            return result
        }
    }

    private class CaptureMirror(
        val changes: MonitorChangeStore = MonitorChangeStore(),
    ) {
        val activeHandshakes = linkedSetOf<HandshakeKey>()
        val accessPoints = linkedMapOf<String, MutableAccessPoint>()
        val handshakeArtifacts = linkedMapOf<HandshakeKey, MutableStoredHandshake>()
        val disconnectionArtifacts = linkedMapOf<DisconnectionKey, MutableStoredDisconnection>()

        fun fork(): CaptureMirror = CaptureMirror(changes.fork()).also { copy ->
            copy.activeHandshakes.addAll(activeHandshakes)
            accessPoints.forEach { (key, value) ->
                copy.accessPoints[key] = value.copy(devices = LinkedHashMap(value.devices))
            }
            handshakeArtifacts.forEach { (key, value) ->
                copy.handshakeArtifacts[key] = value.copy(
                    pcap = value.pcap.fork(),
                    pendingPacket = ByteArrayOutputStream().also { value.pendingPacket.writeTo(it) },
                )
            }
            disconnectionArtifacts.forEach { (key, value) ->
                copy.disconnectionArtifacts[key] = value.copy(
                    pcap = value.pcap.fork(),
                    pendingPacket = ByteArrayOutputStream().also { value.pendingPacket.writeTo(it) },
                )
            }
        }
    }

    private data class MutableStoredHandshake(
        val key: HandshakeKey,
        val startedAtMillis: Long,
        var finishedAtMillis: Long? = null,
        var status: MonitorHandshakeStatus = MonitorHandshakeStatus.IN_PROGRESS,
        var captureQuality: MonitorHandshakeCaptureQuality =
            MonitorHandshakeCaptureQuality.COMPLETE,
        var capturedSteps: List<MonitorHandshakeStep> = emptyList(),
        var capturedPacketTypes: List<MonitorHandshakePacketType> = emptyList(),
        var failedAtStep: MonitorHandshakeStep? = null,
        var failureReason: MonitorHandshakeFailureReason? = null,
        var m2AttemptCount: Int = 0,
        var exportPacketCount: Int = 0,
        var hc22000: String? = null,
        var nextSequence: Int = 0,
        var completedPacketCount: Int = 0,
        val pcap: SharedPcapBuffer = SharedPcapBuffer(),
        val pendingPacket: ByteArrayOutputStream = ByteArrayOutputStream(),
    ) {
        fun toRecord(): MonitorHandshakeRecord = MonitorHandshakeRecord(
            id = key.handshakeId,
            startUnixMillis = startedAtMillis,
            durationMillis = if (status == MonitorHandshakeStatus.UNKNOWN) null else finishedAtMillis?.minus(startedAtMillis)?.coerceAtLeast(0L),
            status = status,
            canValidate = hc22000 != null,
            captureQuality = captureQuality,
            capturedSteps = capturedSteps,
            failedAtStep = failedAtStep,
            failureReason = failureReason,
            m2AttemptCount = m2AttemptCount,
            exportPacketCount = exportPacketCount,
            hc22000 = hc22000,
            capturedPacketTypes = capturedPacketTypes,
        )
    }

    private data class MutableStoredDisconnection(
        val key: DisconnectionKey,
        val timestampUnixMillis: Long,
        val type: MonitorDisconnectionType,
        val reasonCode: Int?,
        val exportPacketCount: Int,
        var nextSequence: Int = 0,
        var completed: Boolean = false,
        val pcap: SharedPcapBuffer = SharedPcapBuffer(),
        val pendingPacket: ByteArrayOutputStream = ByteArrayOutputStream(),
    ) {
        fun toRecord(): MonitorDisconnectionRecord = MonitorDisconnectionRecord(
            id = key.disconnectionId,
            timestampUnixMillis = timestampUnixMillis,
            bssid = key.bssid,
            deviceMac = key.deviceMac,
            type = type,
            reasonCode = reasonCode,
            exportPacketCount = exportPacketCount,
        )
    }

    private data class StoredPcapExport(
        val sessionGeneration: Long,
        val directory: File,
        val pcapBytes: ByteArray,
    )

    private data class MutableAccessPoint(
        val bssid: String,
        var ssid: String? = null,
        var ssidVisibility: MonitorSsidVisibility = MonitorSsidVisibility.UNKNOWN,
        var securityProtocols: List<MonitorSecurityProtocol> = emptyList(),
        var signal: MonitorSignalStatistics? = null,
        val devices: MutableMap<String, MonitorDevice> = linkedMapOf(),
    )

    private companion object {
        const val TAG = "MonitorModeController"
        const val CAPTURE_FILE_RELATIVE_PATH = "tmp/wlanlogs.pcap"
        const val PIPE_DIRECTORY_NAME = "wlantool-monitor"
        const val COMMAND_FIFO_MAX_BYTES = 4096
        const val EXPORT_DIRECTORY_NAME = "exports"
        const val CONTAINER_EXPORT_DIRECTORY = "/tmp/wlantool-monitor/exports"
        const val PCAP_GLOBAL_HEADER_BYTES = 24
        const val MAX_HANDSHAKE_PCAP_BYTES = 64 * 1024 * 1024
        const val MAX_HANDSHAKE_EVENT_PART_BYTES = 24 * 1024
        const val MAX_HC22000_LENGTH = 256 * 1024
        const val RECORDED_BYTES_POLL_INTERVAL_MILLIS = 50L
        const val STATISTICS_PUBLISH_INTERVAL_MILLIS = 50L
        const val CLEAR_CONFIRM_TIMEOUT_MILLIS = 5_000L
        const val HEALTH_TIMEOUT_MILLIS = 10_000L
        val PCAP_MAGIC_VALUES = arrayOf(
            byteArrayOf(0xd4.toByte(), 0xc3.toByte(), 0xb2.toByte(), 0xa1.toByte()),
            byteArrayOf(0x4d, 0x3c, 0xb2.toByte(), 0xa1.toByte()),
            byteArrayOf(0xa1.toByte(), 0xb2.toByte(), 0xc3.toByte(), 0xd4.toByte()),
            byteArrayOf(0xa1.toByte(), 0xb2.toByte(), 0x3c, 0x4d),
        )
        const val CAPTURE_COMMAND =
            "exec tcpdump -U -i wlan0 -e -w /tmp/wlanlogs.pcap"
        const val STATISTICS_COMMAND =
            "exec /usr/bin/python3 -u /wlantool/monitor_stats.py " +
                "--pcap /tmp/wlanlogs.pcap"
    }
}
