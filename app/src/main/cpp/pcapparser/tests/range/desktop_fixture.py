"""Compile the app's file import, credential and refresh paths on a desktop JVM.
Android document, WiFi configuration, lifecycle and view-only model types are stand-ins.
"""
from pathlib import Path

dest = Path("ui/build/ui-qa/pcap-range")
ui = Path("ui/src/main/java/io/github/bszapp/wifitoolbox/ui/world/modules/capture")
vm = (ui / "PcapToolViewModel.kt").read_text(encoding="utf8")
session = (ui / "PcapToolSession.kt").read_text(encoding="utf8")


def section(source, start, end):
    pos = source.index(start)
    return source[pos:source.index(end, pos)]


def emit(name, source):
    (dest / (name + ".kt")).write_text(source, encoding="utf8")


emit("WifiConfiguration", """package android.net.wifi
class WifiConfiguration {
    var SSID: String? = null
    var preSharedKey: String? = null
    object KeyMgmt { const val WPA_PSK = 1; const val WPA2_PSK = 2 }
    val allowedKeyManagement = java.util.BitSet().apply { set(KeyMgmt.WPA_PSK) }
}""")
emit("SystemClock", """package android.os
object SystemClock { fun elapsedRealtime() = System.nanoTime() / 1000000 }""")
emit("Base64", """package android.util
object Base64 {
    const val NO_WRAP = 2
    fun decode(value: String, flags: Int) = java.util.Base64.getDecoder().decode(value)
}""")
emit("FileFlow", """package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*

typealias Uri = File
private object Documents {
    fun describe(file: File) = PcapDocument(file.name, file.length())
    fun openInputStream(file: File) = file.inputStream()
}
private data class PcapDocument(val name: String, val size: Long?)
internal data class MonitorAccessPointSummary(val bssid: String)
internal data class ApPage(val reset: Boolean, val values: List<MonitorAccessPointSummary>, val nextAfter: String?)
internal class FileSource(val parser: NativePcapParser, val packets: DeferredPcapInput) {
    val queries = object : NativePcapQueries(parser) {}
}
private fun NativePcapQueries.accessPoints(session: Long, after: String?): ApPage {
    val page = query("accessPoints", JSONObject().put("sessionGeneration", session).put("after", after))
    val rows = page.getJSONArray("values")
    return ApPage(page.optBoolean("reset"), List(rows.length()) {
        MonitorAccessPointSummary(rows.getJSONObject(it).getString("bssid"))
    }, if (page.isNull("nextAfter")) null else page.getString("nextAfter"))
}

internal object PcapToolSession {
    suspend fun awaitStartup() {}
""" + section(session, "    private val networks", "    internal val passwords") +
"""    val passwords = networks.asStateFlow()
""" + section(session, "    internal fun savePasswords", "\n}") + """
}
""" + section(vm, "internal data class PcapOverview", "internal data class PcapFrame") + """
internal class FileFlow(val source: FileSource, val viewModelScope: CoroutineScope) {
    private val resolver = Documents
    private val appliedOptions = CaptureParserOptions()
    val parserOptions = appliedOptions
    private val mutableReplayBytes = MutableStateFlow(0L)
    val replayBytes = mutableReplayBytes.asStateFlow()
""" + section(vm, "    private val lifetime", "    private var displayedFrame") +
section(vm, "    @Volatile private var appliedPasswords", "    val reader:") +
section(vm, "    init {\n        viewModelScope.launch", "    fun displayed") +
section(vm, "    private fun editInput", "    suspend fun exportFrames") +
section(vm, "    fun importFiles", "    suspend fun devices") +
section(vm, "    private suspend fun <T> pages", "    override fun onCleared") + "\n}\n")
