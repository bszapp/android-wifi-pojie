package io.github.bszapp.wifitoolbox.service.terminalmcp

import android.util.Log
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpConfiguration
import io.github.bszapp.wifitoolbox.service.TerminalManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class TerminalMcpHttpServer(
    terminals: TerminalManager,
    private val authentication: () -> TerminalMcpConfiguration,
    private val onFailure: (Throwable) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val protocol = TerminalMcpProtocol(terminals)
    private val clients: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "terminal-mcp-client").apply { isDaemon = true }
    }
    private var socket: ServerSocket? = null
    private var acceptThread: Thread? = null

    var port: Int = -1
        private set

    fun start(firstPort: Int) {
        check(socket == null) { "终端MCP监听已经启动" }
        var candidate = firstPort
        var bound: ServerSocket? = null
        while (candidate <= MAX_PORT) {
            val attempt = ServerSocket()
            attempt.reuseAddress = true
            try {
                attempt.bind(InetSocketAddress(InetAddress.getByName(BIND_ADDRESS), candidate))
                bound = attempt
                break
            } catch (_: BindException) {
                attempt.close()
                candidate++
            } catch (failure: Throwable) {
                attempt.close()
                throw failure
            }
        }
        socket = checkNotNull(bound) { "从端口${firstPort}开始没有可用端口" }
        port = candidate
        acceptThread = Thread(::acceptLoop, "terminal-mcp-accept").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { socket?.close() }
        clients.shutdownNow()
    }

    private fun acceptLoop() {
        try {
            while (!closed.get()) {
                val client = checkNotNull(socket).accept()
                clients.execute { serve(client) }
            }
        } catch (failure: Throwable) {
            if (!closed.get()) onFailure(failure)
        }
    }

    private fun serve(client: Socket) {
        client.use { socket ->
            socket.soTimeout = CLIENT_TIMEOUT_MILLIS
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            runCatching { handle(input, output) }
                .onFailure { failure ->
                    Log.w(TAG, "处理终端MCP请求失败：${failure.message}", failure)
                    runCatching {
                        writeJson(
                            output,
                            400,
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", JSONObject.NULL)
                                .put("error", JSONObject()
                                    .put("code", -32700)
                                    .put("message", failure.message ?: failure.javaClass.name)),
                        )
                    }
                }
        }
    }

    private fun handle(input: BufferedInputStream, output: BufferedOutputStream) {
        val requestLine = readHttpLine(input) ?: return
        val requestParts = requestLine.split(' ', limit = 3)
        require(requestParts.size == 3) { "HTTP请求行无效" }
        val method = requestParts[0].uppercase(Locale.ROOT)
        val path = requestParts[1].substringBefore('?')
        val headers = linkedMapOf<String, String>()
        while (true) {
            val line = readHttpLine(input) ?: throw EOFException("HTTP请求头未完成")
            if (line.isEmpty()) break
            val separator = line.indexOf(':')
            require(separator > 0) { "HTTP请求头无效" }
            headers[line.substring(0, separator).trim().lowercase(Locale.ROOT)] =
                line.substring(separator + 1).trim()
        }

        if (method == "OPTIONS") {
            writeEmpty(output, 204)
            return
        }
        if (path != MCP_PATH) {
            writeEmpty(output, 404)
            return
        }
        if (method != "POST") {
            writeEmpty(output, 405)
            return
        }
        val currentAuthentication = authentication()
        if (currentAuthentication.authenticationEnabled &&
            headers["authorization"] != "Bearer ${currentAuthentication.token}"
        ) {
            writeEmpty(output, 401, mapOf("WWW-Authenticate" to "Bearer"))
            return
        }

        val body = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true ->
                readChunkedBody(input)
            headers["content-length"] != null -> {
                val length = headers.getValue("content-length").toLong()
                require(length in 0..Int.MAX_VALUE.toLong()) { "HTTP请求体长度无效" }
                readExactly(input, length.toInt())
            }
            else -> ByteArray(0)
        }
        require(body.isNotEmpty()) { "MCP请求体为空" }
        val request = JSONObject(String(body, StandardCharsets.UTF_8))
        val response = protocol.handle(request)
        if (response == null) writeEmpty(output, 202) else writeJson(output, 200, response)
    }

    private fun readChunkedBody(input: InputStream): ByteArray {
        val result = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readHttpLine(input) ?: throw EOFException("分块请求体未完成")
            val size = sizeLine.substringBefore(';').trim().toLong(16)
            require(size in 0..Int.MAX_VALUE.toLong()) { "HTTP分块长度无效" }
            if (size == 0L) {
                while (readHttpLine(input).orEmpty().isNotEmpty()) {
                    // 忽略分块请求体尾部声明。
                }
                break
            }
            result.write(readExactly(input, size.toInt()))
            require(readHttpLine(input).orEmpty().isEmpty()) { "HTTP分块结束符无效" }
        }
        return result.toByteArray()
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val data = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(data, offset, length - offset)
            if (count < 0) throw EOFException("HTTP请求体未完成")
            offset += count
        }
        return data
    }

    private fun readHttpLine(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) return if (bytes.size() == 0) null else throw EOFException("HTTP行未完成")
            if (value == '\n'.code) break
            if (value != '\r'.code) bytes.write(value)
        }
        return bytes.toString(StandardCharsets.ISO_8859_1.name())
    }

    private fun writeJson(output: OutputStream, status: Int, value: JSONObject) {
        val body = value.toString().toByteArray(StandardCharsets.UTF_8)
        writeHeaders(
            output,
            status,
            mapOf(
                "Content-Type" to "application/json; charset=utf-8",
                "Content-Length" to body.size.toString(),
                "MCP-Protocol-Version" to TerminalMcpProtocol.PROTOCOL_VERSION,
            ),
        )
        output.write(body)
        output.flush()
    }

    private fun writeEmpty(
        output: OutputStream,
        status: Int,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        writeHeaders(output, status, extraHeaders + ("Content-Length" to "0"))
        output.flush()
    }

    private fun writeHeaders(output: OutputStream, status: Int, headers: Map<String, String>) {
        val reason = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "Error"
        }
        val text = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Connection: close\r\n")
            headers.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        output.write(text.toByteArray(StandardCharsets.ISO_8859_1))
    }

    companion object {
        private const val TAG = "TerminalMcpHttp"
        private const val BIND_ADDRESS = "0.0.0.0"
        private const val MCP_PATH = "/mcp"
        private const val MAX_PORT = 65_535
        private const val CLIENT_TIMEOUT_MILLIS = 60_000
    }
}

private class TerminalMcpProtocol(
    private val terminals: TerminalManager,
) {
    fun handle(request: JSONObject): JSONObject? {
        require(request.optString("jsonrpc") == "2.0") { "仅支持JSON-RPC 2.0" }
        val method = request.getString("method")
        if (!request.has("id")) {
            if (method == "notifications/initialized" || method == "notifications/cancelled") return null
            return null
        }
        val id = request.opt("id") ?: JSONObject.NULL
        return try {
            val result = when (method) {
                "initialize" -> initialize(request.optJSONObject("params"))
                "server/discover" -> discovery()
                "ping" -> JSONObject().put("resultType", "complete")
                "tools/list" -> listTools()
                "tools/call" -> callTool(request.getJSONObject("params"))
                else -> return error(id, -32601, "未知MCP方法：$method")
            }
            JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result)
        } catch (failure: Throwable) {
            Log.w(TAG, "执行MCP方法失败: method=$method message=${failure.message}", failure)
            error(id, -32602, failure.message ?: failure.javaClass.name)
        }
    }

    private fun initialize(params: JSONObject?): JSONObject {
        val requested = params?.optString("protocolVersion").orEmpty()
        val selected = requested.takeIf { it in SUPPORTED_PROTOCOL_VERSIONS } ?: PROTOCOL_VERSION
        return JSONObject()
            .put("protocolVersion", selected)
            .put("capabilities", capabilities())
            .put("serverInfo", serverInfo())
            .put("instructions", INSTRUCTIONS)
    }

    private fun discovery(): JSONObject = JSONObject()
        .put("protocolVersion", PROTOCOL_VERSION)
        .put("capabilities", capabilities())
        .put("serverInfo", serverInfo())
        .put("instructions", INSTRUCTIONS)

    private fun capabilities(): JSONObject = JSONObject()
        .put("tools", JSONObject().put("listChanged", false))

    private fun serverInfo(): JSONObject = JSONObject()
        .put("name", "wifitoolbox-terminal")
        .put("version", "1.0")

    private fun listTools(): JSONObject = JSONObject()
        .put("resultType", "complete")
        .put("tools", JSONArray().apply {
            put(tool("terminal_create", "创建终端", "创建一个服务侧chroot交互终端", emptySchema()))
            put(tool("terminal_list", "列出终端", "列出当前服务中存活的终端及输出范围", emptySchema()))
            put(tool(
                "terminal_read",
                "查看终端",
                "按日志ID分页读取终端输出，同时返回当前未换行的提示符",
                objectSchema(
                    properties = JSONObject()
                        .put("terminal_id", integerProperty("终端ID"))
                        .put("from_id", integerProperty("起始日志ID，省略时从最早可用日志开始"))
                        .put("to_id", integerProperty("结束日志ID，省略时最多读取500行")),
                    required = listOf("terminal_id"),
                ),
            ))
            put(tool(
                "terminal_execute",
                "执行命令",
                "向指定终端写入一行命令并提交，随后可调用terminal_read读取输出",
                objectSchema(
                    properties = JSONObject()
                        .put("terminal_id", integerProperty("终端ID"))
                        .put("command", stringProperty("要执行的命令")),
                    required = listOf("terminal_id", "command"),
                ),
            ))
            put(tool(
                "terminal_key",
                "发送快捷键",
                "向终端发送控制键或方向键，不额外提交回车",
                objectSchema(
                    properties = JSONObject()
                        .put("terminal_id", integerProperty("终端ID"))
                        .put("key", stringProperty(
                            "快捷键名称",
                            listOf("CTRL_C", "CTRL_D", "CTRL_Z", "CTRL_L", "TAB", "ESCAPE", "ENTER", "UP", "DOWN", "LEFT", "RIGHT", "HOME", "END"),
                        )),
                    required = listOf("terminal_id", "key"),
                ),
            ))
            put(tool(
                "terminal_clear",
                "清空终端输出",
                "清空指定终端当前保存的输出记录",
                objectSchema(JSONObject().put("terminal_id", integerProperty("终端ID")), listOf("terminal_id")),
            ))
            put(tool(
                "terminal_delete",
                "删除终端",
                "停止并移除指定终端",
                objectSchema(JSONObject().put("terminal_id", integerProperty("终端ID")), listOf("terminal_id")),
            ))
        })
        .put("ttlMs", 300_000)
        .put("cacheScope", "public")

    private fun callTool(params: JSONObject): JSONObject {
        val name = params.getString("name")
        val arguments = params.optJSONObject("arguments") ?: JSONObject()
        return runCatching {
            when (name) {
                "terminal_create" -> {
                    val id = terminals.createChrootTerminal()
                    toolResult(JSONObject().put("terminal_id", id))
                }
                "terminal_list" -> toolResult(listTerminalData())
                "terminal_read" -> toolResult(readTerminal(arguments))
                "terminal_execute" -> {
                    val terminalId = arguments.getLong("terminal_id")
                    terminals.writeInput(terminalId, arguments.getString("command"))
                    toolResult(JSONObject().put("terminal_id", terminalId).put("submitted", true))
                }
                "terminal_key" -> {
                    val terminalId = arguments.getLong("terminal_id")
                    val key = arguments.getString("key").uppercase(Locale.ROOT)
                    terminals.writeRawInput(terminalId, keySequence(key))
                    toolResult(JSONObject().put("terminal_id", terminalId).put("key", key).put("submitted", true))
                }
                "terminal_clear" -> {
                    val terminalId = arguments.getLong("terminal_id")
                    terminals.clearLogs(terminalId)
                    toolResult(JSONObject().put("terminal_id", terminalId).put("cleared", true))
                }
                "terminal_delete" -> {
                    val terminalId = arguments.getLong("terminal_id")
                    terminals.stopTerminal(terminalId, "终端MCP请求删除")
                    toolResult(JSONObject().put("terminal_id", terminalId).put("deleted", true))
                }
                else -> throw IllegalArgumentException("未知终端工具：$name")
            }
        }.getOrElse { failure ->
            Log.w(TAG, "终端MCP工具执行失败: tool=$name message=${failure.message}", failure)
            toolError(failure.message ?: failure.javaClass.name)
        }
    }

    private fun listTerminalData(): JSONObject = JSONObject().put(
        "terminals",
        JSONArray().apply {
            terminals.terminalSnapshots().forEach { range ->
                put(JSONObject()
                    .put("terminal_id", range.terminalId)
                    .put("generation", range.generation)
                    .put("oldest_available_id", range.oldestAvailableId)
                    .put("latest_id", range.latestId)
                    .put("line_count", range.lineCount)
                    .put("prompt", runCatching { terminals.getInputPrompt(range.terminalId) }.getOrNull() ?: JSONObject.NULL))
            }
        },
    )

    private fun readTerminal(arguments: JSONObject): JSONObject {
        val terminalId = arguments.getLong("terminal_id")
        val range = terminals.getLogRange(terminalId)
        val from = if (arguments.has("from_id")) arguments.getLong("from_id") else range.oldestAvailableId
        val defaultTo = maxOf(from, minOf(from + READ_BATCH_SIZE - 1L, range.latestId))
        val to = if (arguments.has("to_id")) arguments.getLong("to_id") else defaultTo
        require(from >= 0L) { "起始日志ID必须大于等于0" }
        require(to >= from) { "结束日志ID不能小于起始日志ID" }
        val batch = terminals.getLogs(terminalId, from, to)
        val next = batch.entries.lastOrNull()?.id?.plus(1L)
        return JSONObject()
            .put("terminal_id", terminalId)
            .put("generation", batch.generation)
            .put("oldest_available_id", batch.oldestAvailableId)
            .put("latest_id", batch.latestId)
            .put("line_count", batch.lineCount)
            .put("lines", JSONArray().apply {
                batch.entries.forEach { entry ->
                    put(JSONObject().put("id", entry.id).put("text", entry.text))
                }
            })
            .put("next_from_id", next ?: JSONObject.NULL)
            .put("has_more", next != null && next <= batch.latestId)
            .put("prompt", terminals.getInputPrompt(terminalId) ?: JSONObject.NULL)
    }

    private fun keySequence(key: String): String = when (key) {
        "CTRL_C" -> "\u0003"
        "CTRL_D" -> "\u0004"
        "CTRL_Z" -> "\u001a"
        "CTRL_L" -> "\u000c"
        "TAB" -> "\t"
        "ESCAPE" -> "\u001b"
        "ENTER" -> "\n"
        "UP" -> "\u001b[A"
        "DOWN" -> "\u001b[B"
        "RIGHT" -> "\u001b[C"
        "LEFT" -> "\u001b[D"
        "HOME" -> "\u001b[H"
        "END" -> "\u001b[F"
        else -> throw IllegalArgumentException("不支持的快捷键：$key")
    }

    private fun toolResult(data: JSONObject): JSONObject = JSONObject()
        .put("resultType", "complete")
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", data.toString(2))))
        .put("structuredContent", data)
        .put("isError", false)

    private fun toolError(message: String): JSONObject = JSONObject()
        .put("resultType", "complete")
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
        .put("isError", true)

    private fun tool(name: String, title: String, description: String, schema: JSONObject): JSONObject =
        JSONObject()
            .put("name", name)
            .put("title", title)
            .put("description", description)
            .put("inputSchema", schema)

    private fun emptySchema(): JSONObject = objectSchema(JSONObject(), emptyList())

    private fun objectSchema(properties: JSONObject, required: List<String>): JSONObject = JSONObject()
        .put("type", "object")
        .put("properties", properties)
        .put("required", JSONArray(required))

    private fun integerProperty(description: String): JSONObject = JSONObject()
        .put("type", "integer")
        .put("description", description)

    private fun stringProperty(description: String, values: List<String> = emptyList()): JSONObject =
        JSONObject()
            .put("type", "string")
            .put("description", description)
            .also { value -> if (values.isNotEmpty()) value.put("enum", JSONArray(values)) }

    private fun error(id: Any, code: Int, message: String): JSONObject = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put("error", JSONObject().put("code", code).put("message", message))

    companion object {
        const val PROTOCOL_VERSION = "2026-07-28"
        private const val TAG = "TerminalMcpProtocol"
        private const val READ_BATCH_SIZE = 500L
        private const val INSTRUCTIONS =
            "先调用terminal_create创建chroot终端，再用terminal_execute执行命令，使用terminal_read按日志ID读取输出。"
        private val SUPPORTED_PROTOCOL_VERSIONS = setOf(
            "2024-11-05",
            "2025-03-26",
            "2025-06-18",
            "2025-11-25",
            PROTOCOL_VERSION,
        )
    }
}
