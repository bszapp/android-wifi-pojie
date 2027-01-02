package io.github.bszapp.wifitoolbox.service.world.modules.capture

import android.net.wifi.WifiConfiguration
import android.util.Base64
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.NativePcapParser
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** 原生会话的后台通知与已知凭据桥接，不依赖界面查询或继续收包。 */
internal class NativeCaptureSession(
    private val parser: NativePcapParser,
    private val savedNetworks: () -> List<WifiConfiguration>,
    private val onChanged: () -> Unit,
    private val onError: (String, Throwable) -> Unit,
    private val inputState: () -> String,
) : AutoCloseable {
    data class Snapshot(
        val session: Long, val latestId: Long, val bytes: Long,
        val accessPoints: Int, val disconnections: Int, val revision: Long, val historyBytes: Long,
        val frameBytes: Map<String, Long>, val skippedBytes: Long,
        val backlogBytes: Long, val pointsVersion: Long, val devicesVersion: Long,
        val handshakesVersion: Long, val recordsVersion: Long, val disconnectionsVersion: Long,
    )
    @Volatile var snapshot: Snapshot? = null
        private set
    val queries = NativeCaptureQueries(parser)
    private val closed = AtomicBoolean()
    private val started = AtomicBoolean()
    // Both flags are confined to notifications, including worker completion.
    private var resolving = false
    private var requestedAgain = false
    private var savedNetworkFingerprint: String? = null
    private var credentialAfter: String? = null
    private val errors = mutableMapOf<String, String>()
    private val notifications = Executors.newSingleThreadExecutor { task ->
        Thread(task, "native-capture-notify").apply { isDaemon = true }
    }
    private val credentials = Executors.newSingleThreadExecutor { task ->
        Thread(task, "native-capture-credential").apply { isDaemon = true }
    }
    @Volatile var analysisError: String? = null
        private set

    fun start() {
        check(!closed.get()) { "原生解析会话已关闭" }
        if (started.compareAndSet(false, true)) {
            query("beginLive")
            updateInput(inputState(), 0L)
            savedNetworkFingerprint = runCatching { fingerprint(savedNetworks()) }.getOrNull()
            parser.subscribe({ data ->
                postNotification { receive(data) }
            }, { error ->
                if (!closed.get()) onError("接收解析事件", error)
            })
        }
    }

    private fun postNotification(action: () -> Unit) {
        if (closed.get()) return
        try {
            notifications.execute { if (!closed.get()) action() }
        } catch (error: RejectedExecutionException) {
            if (!closed.get()) throw error
        }
    }

    fun savedNetworksChanged() = postNotification { refreshCredentialFingerprint() }

    private fun query(operation: String, request: JSONObject = JSONObject()): JSONObject =
        JSONObject(parser.queryJson(request.put("op", operation).toString()))

    fun updateInput(state: String, unread: Long) {
        if (!closed.get()) query("inputState", JSONObject().put("state", state).put("unread", unread))
    }

    private fun receive(data: String) {
        if (closed.get()) return
        try {
            val state = JSONObject(data)
            val previous = snapshot
            val previousError = analysisError
            snapshot = Snapshot(state.getLong("sessionGeneration"), state.getLong("latestCommunicationId"),
                state.optLong("totalCaptureBytes"), state.optInt("accessPointCount"),
                state.optInt("disconnectionCount"), state.optLong("revision"), state.optLong("historyBytes"),
                state.getJSONObject("frameBytes").let { sizes -> sizes.keys().asSequence().associateWith { sizes.getLong(it) } },
                state.getLong("skippedBytes"), state.optLong("backlogBytes"), state.optLong("pointsVersion"), state.optLong("devicesVersion"),
                state.optLong("handshakesVersion"), state.optLong("recordsVersion"), state.optLong("disconnectionsVersion"))
            val failures = listOf("historyError", "contentError", "metadataError", "inputError")
                .map { state.getString(it) }.filter(String::isNotEmpty)
            analysisError = failures.takeIf { it.isNotEmpty() }?.joinToString("；")
            if ((previous != snapshot || previousError != analysisError) && !closed.get()) onChanged()
            synchronized(errors) { errors.remove("读取原生解析状态") }
            if (state.optBoolean("needsNetworks")) requestCredentials()
        } catch (error: Exception) {
            report("读取原生解析状态", error)
        }
    }

    private fun refreshCredentialFingerprint() {
        val current = try {
            fingerprint(savedNetworks())
        } catch (error: Exception) {
            report("读取已保存网络变更", error)
            return
        }
        synchronized(errors) { errors.remove("读取已保存网络变更") }
        if (savedNetworkFingerprint != current) {
            parser.invalidateCredentials()
            credentialAfter = null
            savedNetworkFingerprint = current
        }
    }

    @Suppress("DEPRECATION")
    private fun fingerprint(networks: List<WifiConfiguration>): String = networks.asSequence()
        .map { configuration ->
            listOf(
                configuration.SSID.orEmpty(),
                configuration.preSharedKey.orEmpty(),
                configuration.allowedKeyManagement.toString(),
            ).joinToString("\u0000")
        }
        .sorted()
        .joinToString("\u0001")

    private fun requestCredentials() {
        if (resolving) {
            requestedAgain = true
            return
        }
        resolving = true
        requestedAgain = false
        try {
            val request = JSONObject().put("limit", 50)
            credentialAfter?.let { request.put("after", it) }
            val page = query("credentialRequests", request)
            credentialAfter = if (page.isNull("nextAfter")) null else page.getString("nextAfter")
            val values = page.getJSONArray("values")
            if (values.length() == 0) {
                resolving = false
                return
            }
            credentials.execute {
                try {
                    if (closed.get()) return@execute
                    val networks = try {
                        savedNetworks()
                    } catch (error: Exception) {
                        for (index in 0 until values.length()) {
                            if (closed.get()) return@execute
                            val value = values.getJSONObject(index)
                            parser.updateCredentialResult(Base64.decode(value.getString("ssidBase64"), Base64.NO_WRAP),
                                "", false, true, value.getLong("credentialEpoch"))
                        }
                        report("读取抓包解密所需的已保存网络", error)
                        return@execute
                    }
                    synchronized(errors) { errors.remove("读取抓包解密所需的已保存网络") }
                    for (index in 0 until values.length()) {
                        if (closed.get()) return@execute
                        val value = values.getJSONObject(index)
                        val ssid = Base64.decode(value.getString("ssidBase64"), Base64.NO_WRAP)
                        require(ssid.size in 1..32)
                        val configuration = networks.firstOrNull { matches(it, ssid) }
                        val stored = configuration?.preSharedKey
                        parser.updateCredentialResult(ssid, stored?.removeSurrounding("\"").orEmpty(),
                            stored != null && !stored.startsWith('"') && stored.length == 64,
                            false, value.getLong("credentialEpoch"))
                    }
                } catch (error: Exception) {
                    report("更新原生解析已知凭据", error)
                } finally {
                    postNotification {
                        resolving = false
                        if (requestedAgain || credentialAfter != null) {
                            try { requestCredentials() }
                            catch (error: Exception) { report("读取原生解析状态", error) }
                        }
                    }
                }
            }
        } catch (error: Exception) {
            resolving = false
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun matches(configuration: WifiConfiguration, ssid: ByteArray): Boolean {
        if (!configuration.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA_PSK) &&
            !configuration.allowedKeyManagement.get(WifiConfiguration.KeyMgmt.WPA2_PSK)) return false
        val password = configuration.preSharedKey
        if (password.isNullOrBlank() || password == "*" || password == "\"*\"") return false
        val value = configuration.SSID.orEmpty()
        val bytes = if (value.startsWith('"') && value.endsWith('"') && value.length >= 2) {
            value.removeSurrounding("\"").toByteArray(Charsets.UTF_8)
        } else {
            runCatching {
                require(value.length % 2 == 0)
                ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            }.getOrElse { value.toByteArray(Charsets.UTF_8) }
        }
        return bytes.contentEquals(ssid)
    }

    private fun report(operation: String, error: Exception) {
        if (closed.get()) return
        val message = error.message ?: error.javaClass.simpleName
        val changed = synchronized(errors) { errors.put(operation, message) != message }
        if (changed) onError(operation, error)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        notifications.shutdownNow()
        credentials.shutdownNow()
        parser.close()
    }
}
