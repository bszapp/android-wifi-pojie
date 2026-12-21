package io.github.bszapp.wifitoolbox.service.terminalmcp

import android.util.AtomicFile
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpConfiguration
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpMode
import io.github.bszapp.wifitoolbox.contract.terminal.TerminalMcpStatus
import io.github.bszapp.wifitoolbox.service.TerminalManager
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

internal class TerminalMcpService(
    private val terminals: TerminalManager,
    private val onStatusChanged: (TerminalMcpStatus) -> Unit,
) : AutoCloseable {
    private val lock = Any()
    private val random = SecureRandom()
    private var configuration = TerminalMcpConfiguration()
    private var server: TerminalMcpHttpServer? = null
    private var configurationFile: AtomicFile? = null
    private var initialized = false
    private var closed = false
    private var error: String? = null

    fun initialize(appDataPath: String) {
        val status = synchronized(lock) {
            check(!closed) { "终端MCP服务已经关闭" }
            if (initialized) return
            val file = File(appDataPath, CONFIGURATION_PATH)
            configurationFile = AtomicFile(file)
            configuration = loadConfiguration(file).let { loaded ->
                if (loaded.mode == TerminalMcpMode.SESSION) {
                    loaded.copy(mode = TerminalMcpMode.OFF)
                } else {
                    loaded
                }
            }
            initialized = true
            if (configuration.mode == TerminalMcpMode.ALWAYS) startLocked()
            statusLocked()
        }
        onStatusChanged(status)
    }

    fun status(): TerminalMcpStatus = synchronized(lock) {
        check(initialized) { "终端MCP服务尚未初始化" }
        statusLocked()
    }

    fun configure(value: TerminalMcpConfiguration): TerminalMcpStatus {
        val status = synchronized(lock) {
            check(initialized) { "终端MCP服务尚未初始化" }
            check(!closed) { "终端MCP服务已经关闭" }
            require('\r' !in value.token && '\n' !in value.token) { "鉴权令牌不能包含换行" }
            configuration = value.copy(
                token = if (value.authenticationEnabled && value.token.isEmpty()) {
                    randomToken()
                } else {
                    value.token
                },
            )
            persistLocked()
            error = null
            when (configuration.mode) {
                TerminalMcpMode.OFF -> stopLocked()
                TerminalMcpMode.SESSION,
                TerminalMcpMode.ALWAYS,
                -> startLocked()
            }
            statusLocked()
        }
        onStatusChanged(status)
        return status
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            stopLocked()
        }
    }

    private fun startLocked() {
        if (server != null) return
        runCatching {
            TerminalMcpHttpServer(
                terminals = terminals,
                authentication = { synchronized(lock) { configuration } },
                onFailure = ::onServerFailure,
            ).also {
                it.start(DEFAULT_PORT)
                server = it
                error = null
                Log.i(TAG, "终端MCP服务已启动: address=$BIND_ADDRESS port=${it.port}")
            }
        }.onFailure { failure ->
            error = failure.message ?: failure.javaClass.name
            Log.e(TAG, "启动终端MCP服务失败", failure)
        }
    }

    private fun stopLocked() {
        server?.let { running ->
            server = null
            running.close()
            Log.i(TAG, "终端MCP服务已停止")
        }
    }

    private fun onServerFailure(failure: Throwable) {
        val status = synchronized(lock) {
            if (closed) return
            server = null
            error = failure.message ?: failure.javaClass.name
            statusLocked()
        }
        Log.e(TAG, "终端MCP监听异常结束", failure)
        onStatusChanged(status)
    }

    private fun statusLocked(): TerminalMcpStatus = TerminalMcpStatus(
        configuration = configuration,
        running = server != null,
        bindAddress = BIND_ADDRESS,
        port = server?.port ?: -1,
        addresses = localIpv4Addresses(),
        error = error,
    )

    private fun persistLocked() {
        val stored = if (configuration.mode == TerminalMcpMode.SESSION) {
            configuration.copy(mode = TerminalMcpMode.OFF)
        } else {
            configuration
        }
        val bytes = JSONObject()
            .put("mode", stored.mode.name)
            .put("authenticationEnabled", stored.authenticationEnabled)
            .put("token", stored.token)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val file = checkNotNull(configurationFile)
        val output = file.startWrite()
        try {
            output.write(bytes)
            output.flush()
            file.finishWrite(output)
        } catch (failure: Throwable) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun loadConfiguration(file: File): TerminalMcpConfiguration {
        if (!file.isFile) return TerminalMcpConfiguration()
        return runCatching {
            val json = JSONObject(file.readText())
            TerminalMcpConfiguration(
                mode = runCatching {
                    TerminalMcpMode.valueOf(json.optString("mode", TerminalMcpMode.OFF.name))
                }.getOrDefault(TerminalMcpMode.OFF),
                authenticationEnabled = json.optBoolean("authenticationEnabled", false),
                token = json.optString("token", ""),
            )
        }.onFailure { failure ->
            Log.w(TAG, "读取终端MCP配置失败，使用默认配置", failure)
        }.getOrDefault(TerminalMcpConfiguration())
    }

    private fun randomToken(): String = ByteArray(TOKEN_BYTE_COUNT).also(random::nextBytes)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun localIpv4Addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .flatMap { network ->
                network.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .map { address -> address.hostAddress.orEmpty() }
            }
            .filter(String::isNotEmpty)
            .distinct()
            .sortedWith(compareBy<String>({ it != "127.0.0.1" }, { it }))
    }.onFailure { failure ->
        Log.w(TAG, "枚举本机IPv4地址失败", failure)
    }.getOrDefault(listOf("127.0.0.1"))

    companion object {
        private const val TAG = "TerminalMcpService"
        private const val BIND_ADDRESS = "0.0.0.0"
        private const val DEFAULT_PORT = 3579
        private const val TOKEN_BYTE_COUNT = 32
        private const val CONFIGURATION_PATH = "no_backup/terminal-mcp.json"
    }
}
