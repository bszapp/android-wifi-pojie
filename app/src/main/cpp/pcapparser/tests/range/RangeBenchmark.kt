package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import java.io.File
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.system.measureNanoTime
import org.json.JSONObject

private const val MB = 1048576L
private const val COUNT = 20000
private const val DATA = 1200
private val all = CaptureFrameTypes.all
private val management = CaptureFrameTypes.management

/** Classic PCAP. Every 20 packets contain two management, two control and sixteen data frames. */
private fun generate(file: File, count: Int = COUNT) = file.outputStream().buffered().use { stream ->
    val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
    header.putInt(0xa1b2c3d4.toInt()).putShort(2).putShort(4).putLong(0).putInt(65535).putInt(105)
    stream.write(header.array())
    repeat(count) { i ->
        val kind = i % 20
        val frame = when (kind) {
            0 -> ByteArray(44).also {
                it[0] = 0x80.toByte()
                it[32] = 100
                it[37] = 6
                "lab000".toByteArray().copyInto(it, 38)
            }
            1 -> ByteArray(30).also { it[0] = 0x10 }
            2, 3 -> ByteArray(10).also { it[0] = 0xd4.toByte() }
            else -> ByteArray(DATA).also {
                it[0] = if (kind < 16) 0x88.toByte() else 0x08
                it[1] = 1
            }
        }
        val ap = byteArrayOf(2, 0, 0, 0, 1, (i / 20 % 12 + 1).toByte())
        val client = byteArrayOf(2, 0, 0, 0, 2, 1)
        (if (kind < 2) client else ap).copyInto(frame, 4)
        if (frame.size >= 24) {
            (if (kind < 2) ap else client).copyInto(frame, 10)
            ap.copyInto(frame, 16)
            frame[22] = (i shl 4).toByte()
            frame[23] = (i shr 4).toByte()
        }
        header.clear().putInt(1700000000 + i / 1000).putInt(i % 1000 * 1000).putInt(frame.size).putInt(frame.size)
        stream.write(header.array(), 0, 16)
        stream.write(frame)
    }
}

private fun verifyTotals(parser: NativePcapParser, count: Int = COUNT) {
    fun read(request: String) = JSONObject(parser.queryJson(request))
    val state = read("""{"op":"health"}""")
    check(state.getLong("totalPackets") == count.toLong())
    val totals = state.getJSONObject("frameBytes")
    val packets = state.getJSONObject("framePackets")
    check(totals.getLong("control.13") == count.toLong())
    check(packets.getLong("control.13") == count / 10L)
    check(totals.getLong("data.8") == count * 12L / 20 * DATA)
    val points = read("""{"op":"accessPoints"}""").getJSONArray("values")
    check(points.length() == 12)
    var seen = 0L
    for (i in 0 until points.length()) {
        val ap = points.getJSONObject(i)
        val bssid = ap.getString("bssid")
        val devices = read("""{"op":"devices","bssid":"$bssid"}""").getJSONArray("values")
        check(devices.length() == 1 && ap.getInt("deviceCount") == 1)
        val device = devices.getJSONObject(0)
        check(device.getString("mac") == "02:00:00:00:02:01")
        val groups = device.getJSONArray("frameGroups")
        val cycles = (count / 20 + 11 - i) / 12L
        val expected = mapOf("management.8" to (cycles to cycles * 44), "management.1" to (cycles to cycles * 30),
            "data.8" to (cycles*12 to cycles*12*DATA), "data.0" to (cycles*4 to cycles*4*DATA))
        val actual = mutableMapOf<String,Pair<Long,Long>>()
        for (g in 0 until groups.length()) {
            val group = groups.getJSONObject(g)
            val sub = group.getJSONArray("subtypes")
            var size = 0L
            var number = 0L
            for (j in 0 until sub.length()) {
                val value = sub.getJSONObject(j)
                val pair = value.getLong("packetCount") to value.getLong("byteCount")
                actual[value.getString("id")] = pair
                number += pair.first
                size += pair.second
            }
            check(group.getLong("packetCount") == number && group.getLong("byteCount") == size)
            seen += number
        }
        check(actual == expected) { "$bssid $actual != $expected" }
    }
    check(seen == count * 18L / 20)
}

private fun emptyRange(file: File, live: Boolean, before: Boolean, count: Int): Double {
    val dir = Files.createTempDirectory("empty-range").toFile()
    NativePcapParser(dir.absolutePath, 0, 0).use { parser ->
        if (live) parser.queryJson("""{"op":"beginLive"}""")
        DeferredPcapInput(parser, dir).use { input ->
            val queries = NativePcapQueries(parser)
            input.configure(CaptureParserOptions(frameTypes = emptySet()), queries)
            val elapsed = measureNanoTime {
                file.inputStream().use { fd ->
                    if (!live) {
                        val reader = PcapInput(fd)
                        while (reader.submitNext(input, 1)) { }
                    } else {
                        val stream = DataInputStream(fd.buffered(65536))
                        stream.skipNBytes(24)
                        var offset = 24L
                        val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                        repeat(count) { i ->
                            stream.readFully(header.array())
                            val bytes = ByteArray(header.getInt(8))
                            stream.readFully(bytes)
                            check(!input.accept(1, 1700000000000000000L + i*1000000L, 105,
                                bytes.size, bytes, fd.fd, offset + 16))
                            offset += 16L + bytes.size
                        }
                    }
                }
                parser.flushInput()
                val state = queries.health()
                check(state.getLong("retainedPackets") == 0L && input.activeBytes == 0L)
                check(input.pendingBytes == file.length() - 24)
                if (!before) check(state.getLong("skippedBytes") == file.length() - 24 - 16L * count)
            }
            if (!before) verifyTotals(parser, count)
            return elapsed / 1e6
        }
    }
}

private fun trial(file: File, label: String, range: Set<String>, resume: Boolean = false, before: Boolean = false): Long {
    val dir = Files.createTempDirectory(file.parentFile.toPath(), label).toFile()
    NativePcapParser(dir.absolutePath, 0L, 0L).use { parser ->
        DeferredPcapInput(parser, dir).use { input ->
            val queries = NativePcapQueries(parser)
            fun select(types: Set<String>) = input.configure(CaptureParserOptions(frameTypes = types), queries)
            fun count() = queries.health().getLong("retainedPackets")
            fun awaitDrain(expected: Long) {
                val deadline = System.nanoTime() + 120_000_000_000L
                while (input.replaying && System.nanoTime() < deadline) Thread.sleep(1)
                check(input.error == null && input.activeBytes == 0L) { "backlog=${input.activeBytes} error=${input.error}" }
                parser.flushInput()
                val health = queries.health()
                check(health.getLong("retainedPackets") == expected && health.getLong("packets") == expected) { health }
                check(health.getLong("droppedPackets") == 0L && health.getLong("evictedPackets") == 0L) { health }
            }
            select(range)
            val start = System.nanoTime()
            file.inputStream().use {
                val reader = PcapInput(it)
                while (reader.submitNext(input, 1)) { /* scan */ }
                check(reader.packets == COUNT.toLong())
            }
            val scan = System.nanoTime() - start
            val initial = if (range == all) COUNT.toLong() else COUNT / 10L
            val partial = count()
            awaitDrain(initial)
            val duration = System.nanoTime() - start
            val health = queries.health()
            check(health.getInt("accessPointCount") == 12) { health }
            check(health.getLong("retainedCaptureBytes") + input.pendingBytes == file.length() - 24)
            println("$label readMs=${scan/1e6} totalMs=${duration/1e6} partial=$partial rows=$initial retainedBytes=${health.getLong("retainedCaptureBytes")} skippedBytes=${input.pendingBytes}")
            if (!before) verifyTotals(parser)
            if (resume) {
                val qos = range + "data.8"
                select(qos)
                val first = input.activeBytes
                check(first > MB)
                val deadline = System.nanoTime() + 10_000_000_000L
                while (input.activeBytes > first - 128 * (DATA + 16) && System.nanoTime() < deadline) Thread.sleep(1)
                val stop = measureNanoTime { select(range) }
                val checkpoint = count()
                verifyTotals(parser)
                val left = input.pendingBytes
                check(checkpoint in (initial+1) until (initial+COUNT*12/20) && input.activeBytes == 0L)
                Thread.sleep(200)
                check(count() == checkpoint && input.pendingBytes == left)
                select(qos)
                awaitDrain(initial + COUNT*12/20)
                check(input.pendingBytes == COUNT/20L * (2*26 + 4*(DATA+16)))
                select(all)
                awaitDrain(COUNT.toLong())
                select(range)
                select(all)
                check(input.activeBytes == 0L && input.pendingBytes == 0L && count() == COUNT.toLong())
                check(queries.health().getLong("retainedCaptureBytes") == file.length()-24)
                verifyTotals(parser)
                println("resume enabledBytes=$first stopMs=${stop/1e6} pausedRows=$checkpoint finalRows=${count()} duplicate=0")
            }
            return duration
        }
    }
}

private fun liveTrial(file: File) {
    val dir = Files.createTempDirectory(file.parentFile.toPath(), "live").toFile()
    NativePcapParser(dir.absolutePath, 0L, 0L).use { parser ->
        parser.queryJson("""{"op":"beginLive"}""")
        DeferredPcapInput(parser, dir).use { input ->
            val queries = NativePcapQueries(parser)
            val response = CaptureParserOptions(frameTypes = setOf("management.1"))
            input.configure(response, queries)
            val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            file.inputStream().use { source ->
                val stream = DataInputStream(source.buffered())
                stream.skipNBytes(24)
                var position = 24L
                repeat(COUNT) { i ->
                    stream.readFully(header.array())
                    val data = ByteArray(header.getInt(8))
                    stream.readFully(data)
                    val sent = input.accept(1, 1700000000000000000L + i*1000000L, 105,
                        data.size, data, source.fd, position + 16L)
                    check(sent == (i%20 == 1))
                    position += data.size + 16
                    if (i == COUNT/2-1) {
                        parser.flushInput()
                        check(queries.health().getLong("retainedPackets") == COUNT/40L)
                    }
                }
            }
            parser.flushInput()
            check(queries.health().getLong("retainedPackets") == COUNT/20L)
            verifyTotals(parser)
            check(input.activeBytes == 0L && input.pendingBytes > MB)
            input.configure(CaptureParserOptions(frameTypes = emptySet()), queries)
            check(input.activeBytes == 0L)
            input.configure(CaptureParserOptions(), queries)
            val bytes = input.activeBytes
            check(bytes > MB)
            var samples = 0
            val deadline = System.nanoTime() + 120_000_000_000L
            while (input.replaying && System.nanoTime() < deadline) {
                if (queries.health().getLong("retainedPackets") in COUNT/20L+1 until COUNT.toLong()) samples++
                Thread.sleep(50)
            }
            check(input.error == null && input.pendingBytes == 0L && samples > 0)
            check(queries.health().getLong("retainedPackets") == COUNT.toLong())
            verifyTotals(parser)
            println("live intermediateSamples=$samples selectedRows=${COUNT/20} backlog=$bytes finalRows=$COUNT")
            // All synthetic frames are plaintext. Changing this lab network's configuration
            // must leave the current results visible and must never bill these rows as backlog.
            repeat(2) { version ->
                parser.updateCredential("lab000".toByteArray(), "example-$version", false)
                val limit = System.nanoTime() + 5_000_000_000L
                do {
                    val state = queries.health()
                    check(state.getLong("historyBytes") == 0L && state.getString("historyError").isEmpty()) { state }
                    check(state.getLong("retainedPackets") == COUNT.toLong() && state.getInt("accessPointCount") == 12)
                    check(System.nanoTime() < limit) { state }
                    if (state.getBoolean("historyPending")) Thread.sleep(5)
                } while (state.getBoolean("historyPending"))
            }
            println("plaintext credential changes=2 historyBytes=0 rows=$COUNT")
        }
    }
}

private fun checkBacklog() {
    val threshold = CaptureParserOptions.WARNING_BYTES
    val full = CaptureParserOptions()
    val partial = CaptureParserOptions(frameTypes = setOf("management.1", "data.8"))
    val restricted = CaptureParserOptions(frameTypes = management)
    check(full.backlogBytes(100, 2*MB, 200) == 2*MB + 300)
    check(partial.backlogBytes(100, 2*MB, 200) == 2*MB + 100)
    check(partial.backlogBytes(0, MB-1, 200) < threshold)
    check(partial.backlogBytes(0, MB, 200) >= threshold)
    check(restricted.backlogBytes(0, 2*MB, 200) == 0L)
    check(restricted.backlogBytes(2*MB, 2*MB, 200) == 2*MB)
    check(!restricted.includesNonManagement && partial.includesNonManagement)
    println("simulatedHistory threshold=$threshold ok")
}

fun main(args: Array<String>) {
    NativePcapParser.load(args[0])
    val file = Files.createTempDirectory("range-test").resolve("sample.pcap").toFile()
    generate(file)
    if (args.size > 1) {
        val before = args[1] == "before"
        val big = File(file.parentFile, "large.pcap")
        generate(big, COUNT * 3)
        println("benchmark ${args[1]} bytes=${big.length()}")
        for (live in listOf(false,true)) {
            emptyRange(big, live, before, COUNT * 3)
            val samples = List(7) { emptyRange(big, live, before, COUNT * 3) }
            println("empty live=$live times=$samples median=${samples.sorted()[3]}")
        }
        for (range in listOf(management, all)) {
            val times = List(3) { trial(file, "trial", range, before = before)/1e6 }
            println("types=${range.size} median=${times.sorted()[1]}")
        }
        return
    }
    checkBacklog()
    println("file=$file bytes=${file.length()}")
    trial(file, "warmup", management, resume = true)
    liveTrial(file)
    val full = mutableListOf<Long>()
    val limited = mutableListOf<Long>()
    repeat(3) { i ->
        if (i % 2 == 0) full += trial(file, "full$i", all)
        limited += trial(file, "mgmt$i", management)
        if (i % 2 != 0) full += trial(file, "full$i", all)
    }
    println("medianSpeedup=${full.sorted()[1].toDouble()/limited.sorted()[1]}")
}
