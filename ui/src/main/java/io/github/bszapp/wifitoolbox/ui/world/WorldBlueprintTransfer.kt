package io.github.bszapp.wifitoolbox.ui.world

import io.github.bszapp.wifitoolbox.contract.settings.WorldBlueprint
import io.github.bszapp.wifitoolbox.contract.settings.WorldBlueprintsSetting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 五位站点ID按62进制读写。十进制固定九位，保留前导零。 */
internal object BlueprintCode {
    private const val digits = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private val link = Regex("https://paste[.]rs/([0-9A-Za-z]{5})")

    fun fromUrl(value: String): String {
        val id = requireNotNull(link.matchEntire(value.trim())).groupValues[1]
        val number = id.fold(0) { acc, ch -> acc * digits.length + digits.indexOf(ch) }
        return number.toString().padStart(9, '0')
    }

    fun id(code: String): String {
        require(code.length == 9 && code.all { it in '0'..'9' })
        var number = code.toInt()
        val result = CharArray(5)
        for (index in result.indices.reversed()) {
            result[index] = digits[number % digits.length]
            number /= digits.length
        }
        require(number == 0)
        return result.concatToString()
    }
}

internal object WorldBlueprintTransfer {
    private const val ROOT = "https://paste.rs/"
    private val sending = MutableStateFlow(false)
    val busy = sending.asStateFlow()

    private fun request(method: String, id: String = "", payload: String? = null): Pair<Int, String> {
        val connection = URL(ROOT + id).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Accept", "text/plain")
            if (payload != null) {
                val bytes = payload.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            if (method == "DELETE" || status !in 200..299) return status to ""
            val body = ByteArrayOutputStream()
            val maxBytes = if (method == "GET") 4 * 1024 * 1024 else 1024
            connection.inputStream.use { source ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    if (body.size() + count > maxBytes) throw IOException("返回内容过大")
                    body.write(buffer, 0, count)
                }
            }
            return status to body.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } finally {
            connection.disconnect()
        }
    }

    suspend fun read(value: String): WorldBlueprint = withContext(Dispatchers.IO) {
        val input = value.trim()
        val json = if (input.startsWith('{')) input else {
            val (status, text) = request("GET", BlueprintCode.id(input))
            require(status == 200)
            text
        }
        WorldBlueprint.importJson(json)
    }

    private fun remove(code: String) {
        val status = request("DELETE", BlueprintCode.id(code)).first
        if (status !in 200..299 && status != 404 && status != 410) throw IOException("删除分享失败，HTTP$status")
    }

    private fun upload(json: String): String {
        val (status, text) = request("POST", payload = json)
        if (status == 206) {
            throw IOException("蓝图过大，站点仅接收了部分内容")
        }
        if (status != 201) throw IOException("上传失败，HTTP$status")
        return try {
            BlueprintCode.fromUrl(text)
        } catch (_: IllegalArgumentException) {
            throw IOException("站点返回的分享地址无效")
        }
    }

    // 换码先持久化新码，再尽力清理旧分享。上传或解析失败时不动原记录。
    suspend fun change(settings: WorldBlueprintsSetting, entry: WorldBlueprint, publish: Boolean) {
        check(sending.compareAndSet(false, true)) { "正在处理分享" }
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                check(settings.current.any { it === entry }) { "蓝图已变更" }
                val old = entry.shareCode
                val next = if (publish) upload(entry.exportJson()) else {
                    remove(requireNotNull(old))
                    null
                }
                val items = settings.current.toMutableList()
                val index = items.indexOfFirst { it === entry }
                check(index >= 0) { "蓝图已变更" }
                items[index] = entry.copy(shareCode = next)
                settings.set(items)
                if (next != null && old != null && old != next) {
                    runCatching { remove(old) }
                }
            }
        } finally {
            sending.value = false
        }
    }
}
