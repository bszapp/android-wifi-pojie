package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.net.wifi.WifiConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import io.github.bszapp.wifitoolbox.service.world.modules.capture.NativeCaptureSession
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

private val networks = listOf("fixture-wpa", "fixture-rsn")
private val passwords = listOf("sample-one", "sample-two")
private const val groups = 4800
private const val packets = 2L * (groups + 7)

private fun NativePcapParser.query(op: String, args: JSONObject = JSONObject()) =
    JSONObject(queryJson(args.put("op", op).toString()))

private fun NativePcapParser.visible(index: Int): Int {
    val page = query("communicationWindow", JSONObject()
        .put("accessPoint", networks[index]).put("keyword", "").put("start", 0).put("limit", 1)
        .put("protocols", JSONArray().put("UDP")))
    val count = page.getInt("count")
    check(page.getJSONArray("records").length() == minOf(count, 1))
    return count
}

private fun injectLive(file: File, input: DeferredPcapInput) {
    file.inputStream().use { fd ->
        val stream = DataInputStream(fd.buffered())
        stream.skipNBytes(24)
        var offset = 24L
        val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        repeat(packets.toInt()) {
            stream.readFully(header.array())
            val data = ByteArray(header.getInt(8))
            stream.readFully(data)
            val timestamp = header.getInt(0) * 1000000000L + header.getInt(4) * 1000L
            check(input.accept(1, timestamp, 127, data.size, data, fd.fd, offset + 16))
            offset += data.size + 16L
        }
        check(stream.read() == -1)
    }
}

private suspend fun runMode(file: File, live: Boolean) {
    val mode = if (live) "live" else "file"
    val directory = Files.createTempDirectory(mode).toFile()
    val parser = NativePcapParser(directory.absolutePath, 0L, 0L)
    val input = DeferredPcapInput(parser, directory)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val stored = AtomicReference<List<WifiConfiguration>>(emptyList())
    val problem = AtomicReference<Throwable?>(null)
    val notices = AtomicLong()
    val options = CaptureParserOptions()
    val service = if (live) NativeCaptureSession(parser, stored::get, { notices.incrementAndGet() },
        { _, error -> problem.set(error) }, { "current" }) else null
    val tool = if (!live) {
        check(parser.query("useSessionCredentials").getBoolean("sessionOnly"))
        FileFlow(FileSource(parser, input), scope)
    } else null
    fun checkErrors() {
        problem.get()?.let { throw it }
        check(tool?.errors?.value.isNullOrEmpty()) { tool?.errors?.value.toString() }
        check(service?.analysisError == null) { service?.analysisError.orEmpty() }
    }
    fun backlog() = tool?.replayBytes?.value ?: options.backlogBytes(input.activeBytes, service?.snapshot?.historyBytes ?: 0L, 0)
    fun revision() = tool?.overview?.value?.revision ?: notices.get()
    try {
        if (live) {
            service!!.start()
            injectLive(file, input)
            parser.flushInput()
        } else tool!!.importFiles(listOf(file))
        withTimeout(60000) {
            while (true) {
                checkErrors()
                val h = parser.query("health")
                if (h.getLong("retainedPackets") == packets && !h.getBoolean("historyPending") &&
                    !input.replaying && tool?.busy?.value != true && (tool == null || tool.overview.value.packets == packets) &&
                    (service == null || service.snapshot?.accessPoints == 2)) break
                delay(35)
            }
        }
        delay(300)
        check(backlog() == 0L && parser.visible(0) == 0 && parser.visible(1) == 0)
        val order = if (live) listOf(1, 0) else listOf(0, 1)
        for ((step, index) in order.withIndex()) {
            var lastRevision = revision()
            val ids = order.take(step + 1)
            if (service != null) {
                stored.set(ids.map { id -> WifiConfiguration().apply {
                    SSID = "\"" + networks[id] + "\""
                    preSharedKey = "\"" + passwords[id] + "\""
                } })
                service.savedNetworksChanged()
            } else {
                val document = ids.joinToString("\n") { networks[it] + "\n" + passwords[it] }
                check(PcapToolSession.savePasswords(PcapToolSession.passwords.value, document) == null)
            }
            val start = System.nanoTime()
            val intermediate = mutableMapOf<Int, Long>()
            var lastCount = 0
            var peak = 0L
            var shownWhileGrowing = false
            var completed = false
            while ((System.nanoTime() - start) < 60_000_000_000L) {
                delay(20)
                checkErrors()
                check(tool?.busy?.value != true)
                val current = revision()
                val remaining = backlog()
                peak = maxOf(peak, remaining)
                check(remaining <= groups * 1300L) { "unrelated backlog $remaining" }
                if (current == lastRevision && lastCount != groups) continue
                lastRevision = current
                val count = parser.visible(index)
                val other = parser.visible(1-index)
                check(other == step * groups) { "$mode unrelated network changed: $other" }
                check(count in lastCount..groups)
                lastCount = count
                if (count in 1 until groups) {
                    intermediate[count] = remaining
                    if (remaining >= CaptureParserOptions.WARNING_BYTES) shownWhileGrowing = true
                }
                if (count == groups && remaining == 0L && !parser.query("health").getBoolean("historyPending")) {
                    completed = true
                    break
                }
            }
            val status = parser.query("health")
            val showing = intermediate.filterValues { it >= CaptureParserOptions.WARNING_BYTES }
            val hidden = intermediate.filterValues { it < CaptureParserOptions.WARNING_BYTES }
            println("$mode ${networks[index]} peak=$peak samples=${intermediate.size} " +
                "rows=bytes ${showing.entries.firstOrNull()} -> ${showing.entries.lastOrNull()} " +
                "belowThreshold=${hidden.entries.firstOrNull()} final=$lastCount other=${parser.visible(1-index)} backlog=${backlog()}")
            check(completed && showing.size >= 2 && shownWhileGrowing &&
                showing.values.last() < showing.values.first() && hidden.isNotEmpty()) { "$mode $status" }
            check(status.getLong("retainedPackets") == packets && status.getLong("droppedPackets") == 0L)
        }
        check(parser.visible(0) == groups && parser.visible(1) == groups)
        println("$mode verified $directory")
    } finally {
        scope.coroutineContext.job.cancelAndJoin()
        input.close()
        if (service != null) service.close() else parser.close()
    }
}

fun main(args: Array<String>) = runBlocking {
    NativePcapParser.load(args[0])
    for (live in listOf(false, true)) runMode(File("encrypted-lab.pcap"), live)
}
