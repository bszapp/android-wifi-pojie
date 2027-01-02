package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.net.wifi.WifiConfiguration
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import io.github.bszapp.wifitoolbox.service.world.modules.capture.NativeCaptureSession
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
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

private fun injectLive(file: File, input: DeferredPcapInput, selected: Boolean = true) {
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
            check(input.accept(1, timestamp, 127, data.size, data, fd.fd, offset + 16) == selected)
            offset += data.size + 16L
        }
        check(stream.read() == -1)
    }
}

private suspend fun checkEventLifecycle() {
    val parser = NativePcapParser(Files.createTempDirectory("events").toString(), 0, 0)
    val events = Channel<String>(Channel.UNLIMITED)
    try {
        parser.subscribe({ events.trySend(it) }, { events.close(it) })
        check(JSONObject(withTimeout(5000) { events.receive() }).getLong("retainedPackets") == 0L)
        check(withTimeoutOrNull(300) { events.receive() } == null) { "unexpected idle event" }
        parser.acceptPacket(1L, 1700000000000000000L, 105, 10, ByteArray(10).also { it[0] = 0xd4.toByte() })
        check(JSONObject(withTimeout(5000) { events.receive() }).getLong("retainedPackets") == 1L)
        check(withTimeoutOrNull(300) { events.receive() } == null) { "repeated packet event" }
    } finally {
        CompletableFuture.runAsync { parser.close() }.get(5, TimeUnit.SECONDS)
    }
    println("event lifecycle verified")
}

private suspend fun checkListAfterReplay(file: File, live: Boolean, selection: String) {
    val dir = Files.createTempDirectory("list-check").toFile()
    NativePcapParser(dir.absolutePath, 0, 0).use { parser ->
        val events = Channel<Unit>(Channel.CONFLATED)
        parser.subscribe({ events.trySend(Unit) }, { events.close(it) })
        if (live) parser.query("beginLive")
        DeferredPcapInput(parser, dir).use { input ->
            val queries = NativePcapQueries(parser)
            val selected = when (selection) {
                "management" -> CaptureFrameTypes.management
                "data" -> CaptureFrameTypes.all - CaptureFrameTypes.management
                else -> CaptureFrameTypes.all - selection
            }
            input.configure(CaptureParserOptions(frameTypes = selected), queries)
            fun page(limit: Int, after: String? = null) = parser.query("handshakes", JSONObject()
                .put("bssid","02:00:00:00:01:01").put("mac","02:00:00:00:02:01")
                .put("limit", limit).put("after", after).put("publishedOnly", false))
            fun rows() = page(50).getJSONArray("values")
            fun sendAttempt(start: Long, source: Long = 1L) {
                file.inputStream().use { fd ->
                    val stream = DataInputStream(fd.buffered())
                    stream.skipNBytes(24)
                    var offset = 24L
                    val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                    repeat(14) { index ->
                        stream.readFully(header.array())
                        val data = ByteArray(header.getInt(8))
                        stream.readFully(data)
                        if (index % 2 == 0) input.accept(source, start + index * 500000L,
                            127, data.size, data, fd.fd, offset + 16L, enqueue = !live)
                        offset += data.size + 16L
                    }
                }
            }
            suspend fun drainAndAdvance() {
                withTimeout(10000) { while (input.replaying) events.receive() }
                check(input.error == null)
                // A later unrelated frame advances the capture clock past the display timeout.
                parser.acceptPacket(2, 1700000030000000000L, 105, 10, ByteArray(10).also { it[0] = 0xd4.toByte() })
                parser.flushInput()
            }
            val time = 1700000000000000000L
            sendAttempt(time)
            drainAndAdvance()
            val first = rows()
            check(first.length() == 1)
            input.configure(CaptureParserOptions(), queries)
            drainAndAdvance()
            val after = rows()
            val states = List(after.length()) { i ->
                val item = after.getJSONObject(i)
                item.optString("status") + "/" + item.optString("captureQuality") + "/" + item.optJSONArray("capturedSteps")
            }
            println("list live=$live selection=$selection before=${first.getJSONObject(0).optString("status")} after=$states")
            check(after.length() == 1 && after.getJSONObject(0).getString("status") == "success" &&
                after.getJSONObject(0).getString("captureQuality") == "complete")
            sendAttempt(time + 2000000000L)
            drainAndAdvance()
            check(rows().length() == 2) { "independent connection hidden" }
            sendAttempt(time, 3L)
            drainAndAdvance()
            check(rows().length() == 3) { "independent file hidden" }
            var cursor: String? = null
            val ids = mutableSetOf<String>()
            do {
                val result = page(1, cursor)
                val values = result.getJSONArray("values")
                check(values.length() == 1 && ids.add(values.getJSONObject(0).getString("id")))
                cursor = if (result.isNull("nextAfter")) null else result.getString("nextAfter")
            } while (cursor != null)
            check(ids.size == 3)
            input.configure(CaptureParserOptions(frameTypes = CaptureFrameTypes.management), queries)
            sendAttempt(time, 4L)
            drainAndAdvance()
            check(rows().length() == 4) { "unrelated incomplete attempt hidden" }
        }
    }
}

private suspend fun checkSkippedEvents(file: File, live: Boolean) {
    val dir = Files.createTempDirectory("range-events").toFile()
    val parser = NativePcapParser(dir.absolutePath, 0, 0)
    val input = DeferredPcapInput(parser, dir)
    val queries = NativePcapQueries(parser)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val events = Channel<Unit>(Channel.CONFLATED)
    val service = if (live) NativeCaptureSession(parser, { emptyList() }, { events.trySend(Unit) },
        { _, error -> events.close(error) }, { "current" }) else null
    val tool = if (!live) FileFlow(FileSource(parser, input), scope) else null
    fun sizes() = service?.snapshot?.frameBytes ?: tool?.overview?.value?.frameBytes.orEmpty()
    fun skipped() = service?.snapshot?.skippedBytes ?: tool?.overview?.value?.skippedBytes
    fun backlog() = service?.snapshot?.backlogBytes ?: tool?.replayBytes?.value
    fun groups() = parser.query("device", JSONObject().put("bssid","02:00:00:00:01:01")
        .put("mac","02:00:00:00:02:01")).getJSONArray("frameGroups").toString()
    try {
        input.configure(CaptureParserOptions(frameTypes = emptySet()), queries)
        if (tool != null) {
            scope.launch { tool.overview.collect { events.trySend(Unit) } }
            scope.launch { tool.replayBytes.collect { events.trySend(Unit) } }
            tool.importFiles(listOf(file))
        } else {
            service!!.start()
            injectLive(file, input, selected = false)
        }
        withTimeout(30000) {
            do { events.receive() }
            while ((service?.snapshot?.bytes ?: tool?.overview?.value?.bytes) != file.length() - 24L ||
                (service?.snapshot?.accessPoints ?: tool?.overview?.value?.points?.size) != 2)
        }
        val totals = sizes()
        check(totals.values.sum() > 0 && skipped() == totals.values.sum() && backlog() == 0L)
        val before = groups()
        check(parser.query("health").getLong("retainedPackets") == 0L)
        input.configure(CaptureParserOptions(), queries)
        withTimeout(60000) {
            do { events.receive() } while (skipped() != 0L || backlog() != 0L)
        }
        check(parser.query("health").getLong("retainedPackets") == packets)
        check(groups() == before && sizes() == totals)
        println("range events live=$live bytes=${totals.values.sum()} packets=$packets counts unchanged")
    } finally {
        scope.coroutineContext.job.cancelAndJoin()
        input.close()
        if (service != null) service.close() else parser.close()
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
    val events = Channel<Unit>(Channel.CONFLATED)
    val service = if (live) NativeCaptureSession(parser, stored::get, { events.trySend(Unit) },
        { _, error -> problem.set(error); events.trySend(Unit) }, { "current" }) else null
    val tool = if (!live) {
        check(parser.query("useSessionCredentials").getBoolean("sessionOnly"))
        FileFlow(FileSource(parser, input), scope)
    } else null
    if (tool != null) {
        scope.launch { tool.overview.collect { events.trySend(Unit) } }
        scope.launch { tool.replayBytes.collect { events.trySend(Unit) } }
        scope.launch { tool.busy.collect { events.trySend(Unit) } }
        scope.launch { tool.errors.collect { events.trySend(Unit) } }
    }
    fun checkErrors() {
        problem.get()?.let { throw it }
        check(tool?.errors?.value.isNullOrEmpty()) { tool?.errors?.value.toString() }
        check(service?.analysisError == null) { service?.analysisError.orEmpty() }
    }
    fun backlog() = tool?.replayBytes?.value ?: service?.snapshot?.backlogBytes ?: 0L
    try {
        if (live) {
            service!!.start()
            injectLive(file, input)
            parser.flushInput()
        } else tool!!.importFiles(listOf(file))
        withTimeout(60000) {
            do {
                events.receive()
                checkErrors()
            } while (backlog() != 0L || if (live) service?.snapshot?.bytes != file.length() - 24L
                else tool!!.busy.value || tool.overview.value.packets != packets)
        }
        check(backlog() == 0L && parser.visible(0) == 0 && parser.visible(1) == 0)
        val order = if (live) listOf(1, 0) else listOf(0, 1)
        for ((step, index) in order.withIndex()) {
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
                withTimeout(30000) { events.receive() }
                checkErrors()
                check(tool?.busy?.value != true)
                val remaining = backlog()
                peak = maxOf(peak, remaining)
                check(remaining <= groups * 1300L) { "unrelated backlog $remaining" }
                val count = parser.visible(index)
                val other = parser.visible(1-index)
                check(other == step * groups) { "$mode unrelated network changed: $other" }
                check(count in lastCount..groups)
                lastCount = count
                if (count in 1 until groups) {
                    intermediate[count] = remaining
                    if (remaining >= CaptureParserOptions.WARNING_BYTES) shownWhileGrowing = true
                }
                if (count == groups && remaining == 0L) {
                    completed = true
                    break
                }
            }
            val status = parser.query("health")
            val showing = intermediate.filterValues { it >= CaptureParserOptions.WARNING_BYTES }
            val hidden = intermediate.filter { it.key > (showing.keys.firstOrNull() ?: 0) &&
                it.value < CaptureParserOptions.WARNING_BYTES }
            println("$mode ${networks[index]} peak=$peak samples=${intermediate.size} " +
                "rows=bytes ${showing.entries.firstOrNull()} -> ${showing.entries.lastOrNull()} " +
                "belowThreshold=${hidden.entries.firstOrNull()} final=$lastCount other=${parser.visible(1-index)} backlog=${backlog()}")
            check(completed && showing.size >= 2 && shownWhileGrowing &&
                showing.values.last() < showing.values.first() && hidden.isNotEmpty()) { "$mode $status" }
            check(hidden.keys.first() > showing.keys.last()) { "backlog banner disappeared and returned" }
            if (live) check(status.getLong("credentialEpoch") == step + 1L) { "duplicate refresh: $status" }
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
    checkEventLifecycle()
    for (live in listOf(false, true)) for (selection in listOf("management","data","management.0","management.1"))
        checkListAfterReplay(File("encrypted-lab.pcap"), live, selection)
    if (args.getOrNull(1) == "list") return@runBlocking
    for (live in listOf(false, true)) checkSkippedEvents(File("encrypted-lab.pcap"), live)
    for (live in listOf(false, true)) runMode(File("encrypted-lab.pcap"), live)
}
