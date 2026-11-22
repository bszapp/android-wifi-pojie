package io.github.bszapp.wifitoolbox.service

import android.net.wifi.ScanResult
import io.github.bszapp.wifitoolbox.contract.wifilist.createScanResultCompat
import io.github.bszapp.wifitoolbox.contract.world.WorldNetwork
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** 绑定单个转换器。下游可发起信道设置与被动扫描，结果由同一转换器回传。 */
internal class WorldMonitorRadio(terminals: TerminalManager, source: MonitorSource) : AutoCloseable {
    @Volatile var error: String? = null
        private set
    @Volatile var scanning = false
        private set
    @Volatile private var results: List<ScanResult> = emptyList()
    @Volatile private var plan: MonitorCapturePlan = MonitorCapturePlan.Stopped
    @Volatile private var receiving = false
    private val scanner = MonitorWifiScanner(terminals, onHoppingFailed = {
        error = it.message
        plan = MonitorCapturePlan.Stopped
    }, onChannelChanged = {}, interfaceName = source.interfaceName)

    val hopping get() = plan == MonitorCapturePlan.Hopping
    val channels get() = scanner.availableChannels()
    val frequency get() = scanner.currentChannel()?.frequencyMhz
    fun networks() = results.map { WorldNetwork(it.SSID.orEmpty(), it.BSSID.orEmpty(), it.frequency, it.level, it.capabilities.orEmpty(),
        channelWidth = it.channelWidth, center0 = it.centerFreq0, center1 = it.centerFreq1) }

    fun initialize() { scanner.initialize().get(10, TimeUnit.SECONDS) }

    private fun applyPlan(): CompletableFuture<Unit> =
        scanner.resume(if (plan == MonitorCapturePlan.Hopping && !receiving) MonitorCapturePlan.Stopped else plan, results)

    fun configure(next: MonitorCapturePlan) {
        initialize()
        val previous = plan
        plan = next
        try { if (!scanning) applyPlan().get(8, TimeUnit.SECONDS) }
        catch (failure: Exception) { plan = previous; throw failure }
        error = null
    }

    fun setReceiving(active: Boolean) {
        if (receiving == active) return
        receiving = active
        if (hopping && !scanning) applyPlan().whenComplete { _, failure -> if (failure != null) error = failure.message }
    }

    fun scan() {
        if (scanning) return
        initialize()
        scanning = true
        error = null
        try {
            scanner.start(onMessage = { event ->
                val state = event.optJSONObject("state")
                if (state?.optString("type") == "error") error = state.optString("message")
                state?.optJSONArray("wifilist")?.let { rows ->
                    results = List(rows.length()) { i ->
                        val row = rows.getJSONObject(i)
                        createScanResultCompat().apply {
                            SSID = row.optString("SSID")
                            BSSID = row.getString("BSSID")
                            frequency = row.getInt("frequency")
                            level = row.getInt("level")
                            capabilities = row.optString("capabilities")
                            channelWidth = row.optInt("channelWidth")
                            centerFreq0 = row.optInt("centerFreq0", frequency)
                            centerFreq1 = row.optInt("centerFreq1")
                        }
                    }
                }
            }, restore = ::applyPlan, onFinished = { code, failure ->
                if (failure != null || code != 0) error = failure?.message ?: "扫描进程返回$code"
                scanning = false
            }).get(10, TimeUnit.SECONDS)
        } catch (failure: Exception) {
            scanning = false
            throw failure
        }
    }

    override fun close() = scanner.stop()
}
