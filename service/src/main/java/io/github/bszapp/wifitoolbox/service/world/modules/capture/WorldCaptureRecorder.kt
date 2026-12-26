package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.service.*

import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.WorldTransport
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import android.system.Os
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

internal class WorldCaptureRecorder(
    id: Long,
    private val terminals: TerminalManager,
    savedNetworks: () -> List<android.net.wifi.WifiConfiguration>,
    reportError: (String, Throwable) -> Unit,
    onChanged: () -> Unit,
) : CaptureRecorder {
    private val stem = "wc-$id-" + UUID.randomUUID()
    private val relative = "tmp/$stem.pcap"
    private val root = android.os.Process.myUid() == 0
    private val output = if (root) File(terminals.rootfsPathForFifo(), relative) else File("/data/local/tmp", "$stem.pcap")
    @Volatile override var analysisError: String? = null
        private set
    private val staged = File(output.parentFile, "$stem.pending")
    private var staging = false
    private var writer: java.io.BufferedOutputStream? = null
    private val pendingExports = ConcurrentHashMap<String, CompletableFuture<String>>()
    private var changeSequence = 0L
    private val changedIds = ArrayDeque<Pair<Long, Long>>()
    private val analyzer = MonitorModeController(
        terminalManager = terminals,
        captureChannel = { null },
        savedNetworks = savedNetworks,
        onStatisticsChanged = { onChanged() },
        onRecordedBytesChanged = { _, _ -> onChanged() },
        onCommunicationChanged = { _, ids ->
            synchronized(changedIds) {
                for (id in ids) changedIds.addLast(++changeSequence to id)
                while (changedIds.size > 4096) changedIds.removeFirst()
            }
            onChanged()
        },
        onExportCompleted = { request, path, _ ->
            pendingExports[request]?.complete(path)
        },
        onExportFailed = { request, error ->
            if (request != null) pendingExports[request]?.completeExceptionally(error)
            else pendingExports.values.forEach { it.completeExceptionally(error) }
        },
        onError = reportError,
        externalCaptureFile = relative,
        communicationDirectory = "$stem-analysis",
    )
    private var analyzerStarted = false
    override var recording = false
        private set

    private fun ensureHeader() {
        if (output.length() >= 24L) return
        check(output.parentFile?.let { it.isDirectory || it.mkdirs() } == true) { "无法创建录制目录" }
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4)
            .putInt(0).putInt(0).putInt(65535).putInt(127).array()
        output.outputStream().use { it.write(header) }
        Os.chmod(output.absolutePath, 384)
    }

    override fun start() {
        if (recording) return
        if (!staging) ensureHeader()
        if (root && terminals.isContainerSystemInstalled()) {
            try {
                analyzer.ensureRunning().whenComplete { _, error -> analysisError = error?.message }
                analyzerStarted = true
            } catch (error: Exception) {
                analysisError = error.message ?: "解析器启动失败"
            }
        }
        writer = java.io.FileOutputStream(if (staging) staged else output, true).buffered()
        recording = true
    }

    override fun clear(keep: Boolean) {
        settleClear()
        if (!analyzerStarted && output.length() == 24L) return
        check(analyzerStarted && !staging) { "解析器尚未就绪" }
        writer?.close()
        writer = null
        try {
            staged.outputStream().close()
            Os.chmod(staged.absolutePath, 384)
            staging = true
            if (recording) writer = staged.outputStream().buffered()
            analyzer.clearCapture(keep)
        } catch (error: Exception) {
            settleClear()
            if (recording && writer == null) writer = java.io.FileOutputStream(output, true).buffered()
            throw error
        }
    }

    override fun clearProgress() = analyzer.captureClearProgress()

    override fun interruptClear(operation: Long) {
        if (analyzer.interruptClear(operation)) {
            settleClear()
            analyzer.ensureRunning()
        }
    }

    // 解析器切换文件时保留新帧。接回真实尾文件后，后续帧仍属同一录制。
    override fun settleClear() {
        if (!staging || analyzer.isClearing()) return
        writer?.close()
        writer = null
        ensureHeader()
        val previousSize = output.length()
        java.io.FileOutputStream(output, true).use { tail ->
            try {
                staged.inputStream().use { it.copyTo(tail) }
            } catch (error: Exception) {
                tail.channel.truncate(previousSize)
                throw error
            }
        }
        staging = false
        staged.delete()
        if (recording) writer = java.io.FileOutputStream(output, true).buffered()
    }

    override fun acceptFrame(source: Long, header: ByteArray, data: ByteArray, offset: Int, length: Int) {
        val target = checkNotNull(writer)
        target.write(header)
        target.write(data, offset, length)
    }

    override fun flush() { writer?.flush() }

    override fun stop() {
        recording = false
        val target = writer
        writer = null
        target?.close()
    }

    override fun changes(session: Long, revision: Long) = analyzer.changesPage(session, revision)
    override fun range() = analyzer.communicationRange()
    override fun records(session: Long, ranges: LongArray, filter: String) = analyzer.communicationRecords(session, ranges, filter)
    override fun search(session: Long, keyword: String, after: Long, through: Long) = analyzer.searchCommunications(session, keyword, after, through)
    override fun updates(after: Long): io.github.bszapp.wifitoolbox.contract.world.modules.capture.WorldRecordUpdates {
        val range = analyzer.communicationRange()
        synchronized(changedIds) {
            val reset = after < (changedIds.firstOrNull()?.first ?: 1L) - 1L
            val page = if (reset) emptyList() else changedIds.asSequence().filter { it.first > after }.take(100).toList()
            return io.github.bszapp.wifitoolbox.contract.world.modules.capture.WorldRecordUpdates(range, page.lastOrNull()?.first ?: changeSequence,
                reset, page.map { it.second }.toLongArray())
        }
    }
    override fun detail(session: Long, bssid: String, mac: String, record: String, cursor: Long, channel: String) =
        analyzer.communicationDetail(session, bssid, mac, record, cursor, channel)

    override fun accessPoints() = analyzer.worldAccessPoints()
    override fun entityCounts() = analyzer.worldEntityCounts()
    override fun accessPoints(session: Long, after: String?) = analyzer.accessPointPage(session, after)
    override fun devices(session: Long, bssid: String, after: String?) = analyzer.devicePage(session, bssid, after)
    override fun handshakes(session: Long, bssid: String, mac: String, after: String?) =
        analyzer.handshakePage(session, bssid, mac, after)
    override fun disconnections(session: Long, after: String?) = analyzer.disconnectionPage(session, after)
    override fun nonHandshakeBytes() = analyzer.statisticsHeader().nonHandshakeBytes
    private fun parts(): List<File> {
        val tail = output.canonicalFile
        return analyzer.worldCaptureFiles().map { it.canonicalFile }.distinct().filter { it != tail } + tail
    }
    override fun bytes(): Long = parts().sumOf { (it.length() - 24L).coerceAtLeast(0L) } +
        if (staging) staged.length() else 0L

    override fun export(): ParcelFileDescriptor {
        settleClear()
        flush()
        val sources = mutableListOf<Pair<java.io.FileInputStream, Long>>()
        try {
            for (file in parts()) {
                val input = file.inputStream()
                val length = input.channel.size()
                if (length < 24) { input.close(); continue }
                val start = if (sources.isEmpty()) 0L else 24L
                input.channel.position(start)
                sources.add(input to length - start)
            }
            check(sources.isNotEmpty()) { "录制文件尚未就绪" }
            if (staging) staged.inputStream().let { sources.add(it to it.channel.size()) }
            return WorldTransport.pcap(sources.sumOf { it.second }, { sources.forEach { it.first.close() } }) { target ->
                val buffer = ByteArray(65536)
                for ((source, size) in sources) {
                    var remaining = size
                    while (remaining > 0) {
                        val count = source.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                        check(count > 0) { "录制文件提前结束" }
                        target.write(buffer, 0, count)
                        remaining -= count
                    }
                }
            }
        } catch (error: Throwable) {
            sources.forEach { it.first.close() }
            throw error
        }
    }

    override fun exportRecord(bssid: String, device: String, handshake: String, disconnection: String, subtypes: Array<String>): ParcelFileDescriptor {
        val request = UUID.randomUUID().toString()
        val result = CompletableFuture<String>()
        pendingExports[request] = result
        try {
            if (handshake.isNotBlank()) analyzer.exportHandshakePcap(request, bssid, device, handshake)
            else if (disconnection.isNotEmpty()) analyzer.exportDisconnectionPcap(request, bssid, device, disconnection)
            else if (subtypes.isNotEmpty()) analyzer.exportPcap(request, "filtered", bssid, device, subtypes)
            else {
                val target = accessPoints().firstOrNull { it.bssid.equals(bssid, true) }?.devices
                    ?.firstOrNull { it.mac.equals(device, true) } ?: error("未找到设备的解析数据")
                val subtypes = target.frameGroups.flatMap { it.subtypes }.map { it.id }.distinct()
                require(subtypes.isNotEmpty()) { "设备尚无可导出的帧" }
                analyzer.exportPcap(request, "filtered", bssid, device, subtypes.toTypedArray())
            }
            val path = result.get()
            val input = try { File(path).inputStream() } finally { analyzer.releaseExport(path) }
            try {
                return WorldTransport.pcap(input.channel.size(), input::close) { target -> input.copyTo(target) }
            } catch (error: Throwable) { input.close(); throw error }
        } finally {
            pendingExports.remove(request)
        }
    }

    private fun archiveParts() {
        val files = parts()
        if (files.size <= 1) return
        val merged = File.createTempFile(stem, ".pcap.part", output.parentFile)
        try {
            Os.chmod(merged.absolutePath, 384)
            merged.outputStream().use { target ->
                var wroteHeader = false
                for (file in files) file.inputStream().use { input ->
                    if (input.channel.size() >= 24L) {
                        input.channel.position(if (wroteHeader) 24L else 0L)
                        input.copyTo(target)
                        wroteHeader = true
                    }
                }
                check(wroteHeader) { "录制分段没有文件头" }
                target.fd.sync()
            }
            Os.rename(merged.absolutePath, output.absolutePath)
        } finally { merged.delete() }
    }

    override fun close() {
        var archived = false
        try {
            stop()
            if (staging) {
                clearProgress()?.takeIf { it.isRunning }?.let { analyzer.interruptClear(it.operationId) }
                settleClear()
            }
            archiveParts()
            archived = true
        } finally {
            pendingExports.values.forEach { it.cancel(false) }
            analyzer.close(preserveFiles = !archived)
        }
    }
}
