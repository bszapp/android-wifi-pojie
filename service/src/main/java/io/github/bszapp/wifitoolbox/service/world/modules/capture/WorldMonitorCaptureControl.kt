package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.service.*

import android.net.wifi.ScanResult
import android.os.SystemClock
import io.github.bszapp.wifitoolbox.contract.wifilist.createScanResultCompat
import io.github.bszapp.wifitoolbox.contract.world.flow.MonitorChannel
import io.github.bszapp.wifitoolbox.contract.world.flow.monitorHoppingDwellMillis
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlinx.coroutines.runBlocking

/** 监听模块一侧的扫描与跳频调度。底层包源只会看到订阅、调频和停止订阅。 */
internal class WorldMonitorCaptureControl(
    private val input: MonitorInput,
    private val setReceiving: (Boolean) -> Unit,
) : AutoCloseable {
    internal data class State(
        val channels: List<MonitorChannel>,
        val frequency: Int?,
        val hopping: Boolean,
        val scanning: Boolean,
        val networks: List<WorldNetwork>,
        val error: String?,
    )

    private val networks = linkedMapOf<Pair<String, Int>, WorldNetwork>()
    private var channels: List<MonitorChannel> = emptyList()
    @Volatile private var frequency: Int? = null
    private var hopping = false
    private var fixedFrequency: Int? = null
    @Volatile private var scanning = false
    private var scanDeadline = 0L
    private var nextChannelAt = 0L
    private var channelIndex = 0
    private var nextHopAt = 0L
    private var hopIndex = 0
    private var error: String? = null

    @Synchronized
    fun initialize() {
        val source = input.state.value
        channels = source.channels
        frequency = source.channel?.primaryMhz
        error = null
    }

    @Synchronized
    fun startScan() {
        initialize()
        if (scanning) return
        check(channels.isNotEmpty()) { "没有可扫描的监听信道" }
        synchronized(networks) { networks.clear() }
        scanning = true
        error = null
        channelIndex = 0
        val now = SystemClock.elapsedRealtime()
        scanDeadline = now + max(SCAN_DURATION_MILLIS, channels.size * MIN_SCAN_DWELL_MILLIS)
        nextChannelAt = now
        try {
            setReceiving(true)
            tick(now)
        } catch (failure: Throwable) {
            scanning = false
            runCatching { setReceiving(false) }
            error = failure.message ?: "监听扫描启动失败"
            throw failure
        }
    }

    @Synchronized
    fun setHopping(enabled: Boolean) {
        initialize()
        hopping = enabled
        if (enabled) {
            fixedFrequency = null
            hopIndex = 0
            nextHopAt = 0L
        }
        error = null
    }

    @Synchronized
    fun setFixedFrequency(value: Int) {
        initialize()
        require(channels.any { it.frequencyMhz == value }) { "所选信道不可用" }
        hopping = false
        fixedFrequency = value
        applyFrequency(value)
        error = null
    }

    @Synchronized
    fun recordingStarted() {
        if (scanning) return
        fixedFrequency?.let {
            applyFrequency(it)
            return
        }
        if (hopping) {
            nextHopAt = 0L
            tick()
        }
    }

    @Synchronized
    fun nextDeadline(): Long? = when {
        scanning -> minOf(scanDeadline, nextChannelAt)
        hopping && channels.isNotEmpty() -> nextHopAt
        else -> null
    }

    @Synchronized
    fun tick(now: Long = SystemClock.elapsedRealtime()) {
        try {
            if (scanning) {
                if (now >= scanDeadline) {
                    finishScan(now)
                    return
                }
                if (now >= nextChannelAt) {
                    val channel = channels[channelIndex % channels.size]
                    applySetting(ChannelLayout(channel.frequencyMhz))
                    frequency = channel.frequencyMhz
                    channelIndex++
                    nextChannelAt = now + max(MIN_SCAN_DWELL_MILLIS, SCAN_DURATION_MILLIS / channels.size)
                }
                return
            }
            if (!hopping || channels.isEmpty() || now < nextHopAt) return
            val channel = channels[hopIndex % channels.size]
            applyFrequency(channel.frequencyMhz)
            val dwell = monitorHoppingDwellMillis(scanResults(), channels)
            nextHopAt = now + dwell.getOrElse(hopIndex % channels.size) { 100L }
            hopIndex++
        } catch (failure: Throwable) {
            error = failure.message ?: "监听信道调度失败"
            if (scanning) finishScan(now, restore = false)
            else hopping = false
            throw failure
        }
    }

    // 收尾时调度线程等待扫描流排空，交付记录只需访问结果表。
    fun accept(record: PcapRecord): Boolean {
        if (!scanning) return false
        val result = WorldMonitorFrameParser.decode(record.bytes, 0, record.bytes.size, frequency ?: 0) ?: return false
        val key = result.bssid.lowercase() to result.frequency
        synchronized(networks) {
            val previous = networks[key]
            if (previous == result || previous != null && result.level < previous.level) return false
            networks[key] = result
            return true
        }
    }

    @Synchronized
    fun state(): State {
        val source = input.state.value
        if (source.channels.isNotEmpty()) channels = source.channels
        source.channel?.primaryMhz?.let { frequency = it }
        return State(channels, frequency, hopping, scanning, synchronized(networks) { networks.values.toList() }, error)
    }

    private fun finishScan(now: Long, restore: Boolean = true) {
        try {
            setReceiving(false)
        } finally {
            scanning = false
        }
        if (!restore) return
        fixedFrequency?.let {
            applyFrequency(it)
            return
        }
        if (hopping) nextHopAt = now
    }

    private fun applyFrequency(value: Int) {
        val layout = synchronized(networks) { networks.values.toList() }.asSequence()
            .filter { it.frequency == value }
            .maxWithOrNull(compareBy<WorldNetwork> { it.channelWidth ?: 0 }.thenBy { it.level })
            ?.let { ChannelLayout(value, it.channelWidth ?: 0, it.center0 ?: value, it.center1 ?: 0) }
            ?: ChannelLayout(value)
        applySetting(layout)
        frequency = value
    }

    private fun applySetting(layout: ChannelLayout) {
        val result = runBlocking {
            input.setChannel(MonitorChannelSetting(
                primaryMhz = layout.frequency,
                width = layout.width,
                center0Mhz = layout.center0,
                center1Mhz = layout.center1,
            ))
        }
        check(result.success) { result.message ?: "监听信道设置失败" }
    }

    private fun scanResults(): List<ScanResult> = networks.values.map { network ->
        createScanResultCompat().apply {
            SSID = network.ssid
            BSSID = network.bssid
            frequency = network.frequency
            level = network.level
            capabilities = network.security
            channelWidth = network.channelWidth ?: ScanResult.CHANNEL_WIDTH_20MHZ
            centerFreq0 = network.center0 ?: network.frequency
            centerFreq1 = network.center1 ?: 0
        }
    }

    override fun close() {
        synchronized(this) {
            scanning = false
            hopping = false
            runCatching { setReceiving(false) }
        }
    }

    companion object {
        private const val SCAN_DURATION_MILLIS = 3_000L
        private const val MIN_SCAN_DWELL_MILLIS = 250L
    }
}

internal data class ChannelLayout(
    val frequency: Int,
    val width: Int = ScanResult.CHANNEL_WIDTH_20MHZ,
    val center0: Int = frequency,
    val center1: Int = 0,
)

/** 从Radiotap与802.11 Beacon或Probe Response中恢复扫描页原有字段。 */
private object WorldMonitorFrameParser {
    fun decode(bytes: ByteArray, offset: Int, length: Int, fallbackFrequency: Int): WorldNetwork? {
        if (length < 8 || offset < 0 || offset + length > bytes.size) return null
        val radioLength = u16(bytes, offset + 2)
        if (radioLength < 8 || radioLength + 36 > length) return null
        val frame = offset + radioLength
        if (bytes[frame].toInt() and 0xfc !in intArrayOf(0x80, 0x50)) return null
        val bssidBytes = bytes.copyOfRange(frame + 16, frame + 22)
        if (bssidBytes.all { it == 0.toByte() } || bssidBytes[0].toInt() and 1 != 0) return null
        val radio = parseRadiotap(bytes, offset, radioLength)
        val elements = parseElements(bytes, frame + 36, offset + length)
        var frequency = radio.frequency.takeIf { it > 0 } ?: fallbackFrequency
        val primary = elements.firstOrNull { it.id == 3 && it.value.isNotEmpty() }?.value?.get(0)?.toInt()?.and(255)
            ?: elements.firstOrNull { it.id == 61 && it.value.isNotEmpty() }?.value?.get(0)?.toInt()?.and(255)
        if (primary != null) frequency = channelFrequency(primary, frequency)
        if (frequency <= 0) return null
        val ssid = elements.firstOrNull { it.id == 0 }?.value?.toString(Charsets.UTF_8).orEmpty()
        val capability = u16(bytes, frame + 34)
        val hasRsn = elements.any { it.id == 48 }
        val vendor = elements.filter { it.id == 221 && it.value.size >= 4 }
        val hasWpa = vendor.any { it.value.startsWith(0x00, 0x50, 0xf2, 0x01) }
        val wps = vendor.filter { it.value.startsWith(0x00, 0x50, 0xf2, 0x04) }
        val security = buildString {
            if (hasRsn) append("[WPA2]")
            if (hasWpa) append("[WPA]")
            if (!hasRsn && !hasWpa && capability and 0x10 != 0) append("[WEP]")
            if (capability and 0x01 != 0) append("[ESS]")
            if (capability and 0x02 != 0) append("[IBSS]")
            if (wps.isNotEmpty()) append("[WPS]")
            if (wps.any(::wpsPinSupported)) append("[WPS-PIN]")
        }
        val layout = channelLayout(elements, frequency)
        return WorldNetwork(
            ssid = ssid,
            bssid = bssidBytes.joinToString(":") { "%02X".format(it.toInt() and 255) },
            frequency = frequency,
            level = radio.signal ?: 0,
            security = security,
            channelWidth = layout.width,
            center0 = layout.center0,
            center1 = layout.center1,
        )
    }

    private data class Element(val id: Int, val value: ByteArray)
    private data class Radio(val frequency: Int = 0, val signal: Int? = null)

    private fun parseElements(bytes: ByteArray, start: Int, end: Int): List<Element> = buildList {
        var cursor = start
        while (cursor + 2 <= end) {
            val id = bytes[cursor].toInt() and 255
            val size = bytes[cursor + 1].toInt() and 255
            cursor += 2
            if (cursor + size > end) break
            add(Element(id, bytes.copyOfRange(cursor, cursor + size)))
            cursor += size
        }
    }

    private fun parseRadiotap(bytes: ByteArray, offset: Int, length: Int): Radio {
        var presentOffset = offset + 4
        var firstPresent = 0
        var words = 0
        do {
            if (presentOffset + 4 > offset + length) return Radio()
            val present = i32(bytes, presentOffset)
            if (words == 0) firstPresent = present
            words++
            presentOffset += 4
        } while (present and Int.MIN_VALUE != 0)
        var cursor = offset + 4 + words * 4
        var frequency = 0
        var signal: Int? = null
        val definitions = arrayOf(8 to 8, 1 to 1, 1 to 1, 2 to 4, 2 to 2, 1 to 1)
        for (bit in definitions.indices) {
            if (firstPresent and (1 shl bit) == 0) continue
            val (alignment, size) = definitions[bit]
            cursor += (alignment - ((cursor - offset) % alignment)) % alignment
            if (cursor + size > offset + length) return Radio(frequency, signal)
            if (bit == 3) frequency = u16(bytes, cursor)
            if (bit == 5) signal = bytes[cursor].toInt()
            cursor += size
        }
        return Radio(frequency, signal)
    }

    private fun channelLayout(elements: List<Element>, frequency: Int): ChannelLayout {
        var layout = ChannelLayout(frequency)
        elements.filter { it.id == 61 && it.value.size >= 22 }.forEach { element ->
            val secondary = element.value[1].toInt() and 3
            if (element.value[1].toInt() and 4 != 0 && secondary in intArrayOf(1, 3)) {
                layout = ChannelLayout(frequency, 1, frequency + if (secondary == 1) 10 else -10)
            }
        }
        elements.filter { it.id == 192 && it.value.size >= 5 }.forEach { element ->
            wideLayout(frequency, element.value[0].toInt() and 255, element.value[1].toInt() and 255,
                element.value[2].toInt() and 255)?.let { layout = it }
        }
        elements.filter { it.id == 255 && it.value.size >= 7 && it.value[0].toInt() and 255 == 36 }.forEach { element ->
            val params = ByteBuffer.wrap(element.value, 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
            var cursor = 7
            if (params and 0x4000 != 0 && element.value.size >= cursor + 3) {
                if (frequency < 5925) wideLayout(frequency, element.value[cursor].toInt() and 255,
                    element.value[cursor + 1].toInt() and 255, element.value[cursor + 2].toInt() and 255)
                    ?.let { layout = it }
                cursor += 3
            }
            if (params and 0x8000 != 0) cursor++
            if (params and 0x20000 != 0 && frequency in 5925..7125 && element.value.size >= cursor + 5) {
                val width = element.value[cursor + 1].toInt() and 3
                val segment0 = element.value[cursor + 2].toInt() and 255
                val segment1 = element.value[cursor + 3].toInt() and 255
                layout = when {
                    width == 0 -> ChannelLayout(frequency)
                    width in 1..2 && segment0 > 0 -> ChannelLayout(frequency, width, center(frequency, segment0))
                    width == 3 -> wideLayout(frequency, 1, segment0, segment1) ?: layout
                    else -> layout
                }
            }
        }
        elements.filter { it.id == 255 && it.value.size >= 9 && it.value[0].toInt() and 255 == 106 && it.value[1].toInt() and 1 != 0 }
            .forEach { element ->
                val width = element.value[6].toInt() and 7
                val segment = element.value[if (width in 3..4) 8 else 7].toInt() and 255
                if (width == 0) layout = ChannelLayout(frequency)
                else if (width in 1..4 && segment > 0) {
                    layout = ChannelLayout(frequency, intArrayOf(0, 1, 2, 3, 5)[width], center(frequency, segment))
                }
            }
        return layout
    }

    private fun wideLayout(frequency: Int, width: Int, segment0: Int, segment1: Int): ChannelLayout? {
        if (segment0 == 0) return null
        return when (width) {
            1 -> when {
                segment1 > 0 && kotlin.math.abs(segment1 - segment0) == 8 -> ChannelLayout(frequency, 3, center(frequency, segment1))
                segment1 > 0 && kotlin.math.abs(segment1 - segment0) > 8 -> ChannelLayout(frequency, 4, center(frequency, segment0), center(frequency, segment1))
                else -> ChannelLayout(frequency, 2, center(frequency, segment0))
            }
            2 -> ChannelLayout(frequency, 3, center(frequency, segment0))
            3 -> if (segment1 > 0) ChannelLayout(frequency, 4, center(frequency, segment0), center(frequency, segment1)) else null
            else -> null
        }
    }

    private fun center(frequency: Int, channel: Int): Int = when {
        channel == 0 -> 0
        frequency in 5925..7125 -> 5950 + channel * 5
        frequency < 2500 -> if (channel == 14) 2484 else 2407 + channel * 5
        frequency < 5000 -> 4000 + channel * 5
        else -> 5000 + channel * 5
    }

    private fun channelFrequency(channel: Int, received: Int): Int = when {
        received >= 5955 -> 5950 + channel * 5
        channel in 1..13 -> 2407 + channel * 5
        channel == 14 -> 2484
        channel in 36..177 -> 5000 + channel * 5
        else -> received
    }

    private fun wpsPinSupported(element: Element): Boolean {
        var cursor = 4
        while (cursor + 4 <= element.value.size) {
            val type = (element.value[cursor].toInt() and 255 shl 8) or (element.value[cursor + 1].toInt() and 255)
            val size = (element.value[cursor + 2].toInt() and 255 shl 8) or (element.value[cursor + 3].toInt() and 255)
            cursor += 4
            if (cursor + size > element.value.size) break
            if (type == 0x1008 && size == 2) {
                val methods = (element.value[cursor].toInt() and 255 shl 8) or (element.value[cursor + 1].toInt() and 255)
                return methods and (0x0004 or 0x0008 or 0x0100) != 0
            }
            cursor += size
        }
        return false
    }

    private fun ByteArray.startsWith(vararg expected: Int): Boolean =
        size >= expected.size && expected.indices.all { this[it].toInt() and 255 == expected[it] }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)

    private fun i32(bytes: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
}
