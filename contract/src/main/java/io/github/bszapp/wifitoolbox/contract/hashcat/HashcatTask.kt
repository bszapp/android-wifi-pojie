package io.github.bszapp.wifitoolbox.contract.hashcat

import java.io.File
import java.io.OutputStream
import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * WPA 字典安全评估独立于单任务的 Wi-Fi 控制任务管理器，可以并发运行。
 * 服务是运行状态的来源，App 保管输入及暂停后的恢复数据和长期历史。
 * PAUSED 表示进程已到恢复点退出且备份已由 App 确认落盘；不保存 GPU 内存状态。
 * App 退出不停止服务任务。正常退出服务前必须完成所有任务的暂停和备份。
 */
enum class HashcatTaskState { RUNNING, PAUSING, PAUSED, SUCCEEDED, EXHAUSTED, FAILED }

/** 计算后端模式；GPU 走 OpenCL 内核编译，CPU 直接运行。 */
enum class HashcatMode { GPU, CPU }

/** 速度测试合成的握手协议，对应 WPA1/TKIP、WPA2/CCMP 与 WPA2/802.11w 三次握手校验。 */
enum class HashcatSpeedTestProtocol { WPA1, WPA2, WPA2_80211W }

/** 速度测试合成的握手包类型，对应 HC22000 的 WPA*01 PMKID 与 WPA*02 EAPOL。 */
enum class HashcatSpeedTestCredential { PMKID, EAPOL }

data class HashcatFinding(val password: String, val dictionaryPosition: Long)

data class HashcatNetwork(val ssid: String, val mac: String) {
    companion object {
        /** 与hashcat模块22000的hc22000分词规则一致，避免残缺握手进入原生解析。 */
        fun isValidHandshake(line: String): Boolean {
            val fields = line.trim().split('*')
            if (fields.size != 9 || fields[0] != "WPA" || fields[1] !in setOf("01", "02")) return false
            if (fields[2].length != 32 || fields[3].length != 12 || fields[4].length != 12) return false
            for (index in 5..8) {
                val length = fields[index].length
                val max = when (index) {
                    5, 6 -> 64
                    7 -> 512
                    else -> 2
                }
                if (length > max || length % 2 != 0) return false
            }
            return fields.drop(1).all { field -> field.all { it.digitToIntOrNull(16) != null } }
        }

        fun fromHandshake(text: String): List<HashcatNetwork> = text.lineSequence().mapNotNull { line ->
            if (!isValidHandshake(line)) return@mapNotNull null
            val fields = line.trim().split('*')
            val mac = fields[3]
            val ssid = fields[5]
            if (mac.length != 12 || mac.any { it.digitToIntOrNull(16) == null } ||
                ssid.length % 2 != 0 || ssid.any { it.digitToIntOrNull(16) == null }) return@mapNotNull null
            val bytes = ByteArray(ssid.length / 2) { ssid.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            val name = runCatching {
                Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            }.getOrElse { "\$HEX[$ssid]" }
            HashcatNetwork(name, mac.chunked(2).joinToString(":") { it.lowercase(java.util.Locale.ROOT) })
        }.distinct().toList()
    }
}

/** 启动元数据尺寸固定；字典、握手及恢复文件均由 FD 提供。 */
@Parcelize
data class HashcatLaunch(
    val id: String,
    val createdAt: Long,
    val revision: Long,
    val mode: HashcatMode = HashcatMode.GPU,
) : Parcelable

data class HashcatTaskSnapshot(
    val id: String,
    val createdAt: Long,
    val revision: Long = 0,
    val state: HashcatTaskState = HashcatTaskState.RUNNING,
    val step: String = "准备运行",
    val completed: Long = 0,
    val total: Long = 0,
    val progressUnit: String = "",
    val stepCompleted: Long = 0,
    val stepTotal: Long = 0,
    val stepUnit: String = "",
    val remainingSeconds: Long? = null,
    val speed: Long = 0,
    val devices: String = "",
    val candidates: String = "",
    val dictionaryNames: List<String> = emptyList(),
    val findings: List<HashcatFinding> = emptyList(),
    val error: String? = null,
    /** 本次启动时系统剩余内存换算出的设备最大内存；null 表示尚未采样或旧记录未保存。 */
    val memoryLimitMiB: Int? = null,
    val computeDurationMillis: Long = 0,
    val averageSpeed: Long = 0,
    val networks: List<HashcatNetwork> = emptyList(),
    val mode: HashcatMode = HashcatMode.GPU,
) {
    val active get() = state == HashcatTaskState.RUNNING || state == HashcatTaskState.PAUSING

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("createdAt", createdAt); put("revision", revision)
        put("state", state.name); put("step", step); put("completed", completed); put("total", total)
        put("progressUnit", progressUnit); put("remainingSeconds", remainingSeconds)
        put("stepCompleted", stepCompleted); put("stepTotal", stepTotal); put("stepUnit", stepUnit)
        put("speed", speed); put("devices", devices); put("candidates", candidates)
        put("dictionaryNames", JSONArray(dictionaryNames))
        put("findings", JSONArray().apply {
            findings.forEach { put(JSONObject().put("password", it.password).put("position", it.dictionaryPosition)) }
        })
        put("error", error)
        put("memoryLimitMiB", memoryLimitMiB)
        put("computeDurationMillis", computeDurationMillis); put("averageSpeed", averageSpeed)
        put("networks", JSONArray().apply {
            networks.forEach { put(JSONObject().put("ssid", it.ssid).put("mac", it.mac)) }
        })
        put("mode", mode.name)
    }

    companion object {
        fun fromJson(json: JSONObject) = HashcatTaskSnapshot(
            id = json.getString("id"), createdAt = json.getLong("createdAt"),
            revision = json.getLong("revision"), state = HashcatTaskState.valueOf(json.getString("state")),
            step = json.getString("step"), completed = json.getLong("completed"), total = json.getLong("total"),
            progressUnit = json.optString("progressUnit"),
            stepCompleted = json.optLong("stepCompleted"), stepTotal = json.optLong("stepTotal"), stepUnit = json.optString("stepUnit"),
            remainingSeconds = if (json.isNull("remainingSeconds")) null else json.getLong("remainingSeconds"),
            speed = json.optLong("speed"), devices = json.optString("devices"), candidates = json.optString("candidates"),
            dictionaryNames = json.getJSONArray("dictionaryNames").let { array -> List(array.length()) { array.getString(it) } },
            findings = json.getJSONArray("findings").let { array -> List(array.length()) {
                array.getJSONObject(it).let { item -> HashcatFinding(item.getString("password"), item.getLong("position")) }
            } },
            error = if (json.isNull("error")) null else json.getString("error"),
            memoryLimitMiB = if (json.isNull("memoryLimitMiB")) null else json.getInt("memoryLimitMiB"),
            computeDurationMillis = json.optLong("computeDurationMillis"), averageSpeed = json.optLong("averageSpeed"),
            networks = json.optJSONArray("networks")?.let { array -> List(array.length()) { index ->
                array.getJSONObject(index).let { HashcatNetwork(it.getString("ssid"), it.getString("mac")) }
            } }.orEmpty(),
            mode = runCatching { HashcatMode.valueOf(json.optString("mode", HashcatMode.GPU.name)) }.getOrDefault(HashcatMode.GPU),
        )
    }
}

interface IHashcatController {
    val history: StateFlow<List<HashcatTaskSnapshot>>
    val connected: StateFlow<Boolean>
    val memory: StateFlow<HashcatMemorySnapshot?>
    val kernels: StateFlow<HashcatKernelSnapshot?>
    val kernelMissingEvents: SharedFlow<HashcatKernelMissingEvent>
    suspend fun refreshKernels()
    suspend fun compileKernels()
    suspend fun clearKernels()
    suspend fun start(handshake: String, dictionary: File, dictionaryNames: List<String>, mode: HashcatMode): String
    /** 服务端原地合成随机 SpeedTest 任务（握手与字典均由服务生成），返回任务 ID。 */
    suspend fun startSpeedTest(mode: HashcatMode, protocol: HashcatSpeedTestProtocol, credential: HashcatSpeedTestCredential): String
    /** 按任务原有握手、字典和计算模式直接重试，不要求重选字典。 */
    suspend fun retry(taskId: String): String
    suspend fun rerun(taskId: String, dictionary: File, dictionaryNames: List<String>, mode: HashcatMode): String
    suspend fun delete(taskId: String)
    suspend fun pause(taskId: String)
    suspend fun resume(taskId: String)
    /** 读取任务保存在 App 本地的原始 hc22000 文本。 */
    suspend fun readHandshake(taskId: String): String
    /** 导出任务保存在 App 本地的原始组合字典文件。 */
    suspend fun exportDictionary(taskId: String, output: OutputStream)
}
