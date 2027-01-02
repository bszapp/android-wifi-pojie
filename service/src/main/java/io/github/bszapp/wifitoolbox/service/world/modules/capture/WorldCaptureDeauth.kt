package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthMode
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthRequest
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthState
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureMonitorInputState
import io.github.bszapp.wifitoolbox.service.MonitorChannelSetting
import io.github.bszapp.wifitoolbox.service.WorldInputSource
import io.github.bszapp.wifitoolbox.service.WorldModuleFlows
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * 监听模式业务圈的aireplay-ng注入操作。
 *
 * 使用随APK分发的原生可执行文件libaireplay.so，直接通过ProcessBuilder传参启动，
 * 不依赖rootfs、shell或chroot。启动前停用自动跳频并通过模块MONITOR输入把监听网卡
 * 调到目标频率，操作参数全部来自校验后的结构化字段。
 * 同一时间只允许一个注入操作，停止或模块关闭都会结束进程。
 */
internal class WorldCaptureDeauth(
    private val flows: WorldModuleFlows,
    private val executable: () -> File,
    private val portId: String,
    private val onPrepareChannel: (String) -> Unit = {},
    private val onChanged: () -> Unit,
) : AutoCloseable {
    private val lock = Any()
    private val operationLock = Any()
    private var active: Operation? = null
    private var state = CaptureDeauthState()
    private var closed = false

    private class Operation(
        val request: CaptureDeauthRequest,
        val startedAt: Long,
    ) {
        val output = mutableListOf<String>()
        @Volatile var process: Process? = null
        @Volatile var stopping = false
        var exited = false
    }

    fun monitorInputs(): List<CaptureMonitorInputState> = monitorSources().mapIndexed { index, source ->
        val name = interfaceName(source.id).orEmpty()
        val state = runCatching {
            val flow = flows.monitorFlow(portId, source.id)
            val input = flow.open()
            try {
                input.state.value
            } finally {
                runCatching { input.close() }
            }
        }.getOrNull()
        CaptureMonitorInputState(
            inputId = source.id,
            index = index,
            interfaceName = name,
            available = name.isNotEmpty() && state?.channels?.isNotEmpty() == true,
            frequencyMhz = state?.channel?.primaryMhz,
            channels = state?.channels.orEmpty(),
        )
    }

    fun state(): CaptureDeauthState = synchronized(lock) { state }

    fun start(request: CaptureDeauthRequest): Boolean = synchronized(operationLock) {
        AireplayArguments.validate(request)
        val binary = synchronized(lock) {
            check(!closed) { "监听模块正在关闭" }
            check(active == null) { "已有注入操作正在运行" }
            executable()
        }
        check(binary.isFile && binary.canExecute()) {
            "内置aireplay-ng不可用：${binary.absolutePath}，请重新安装应用"
        }
        val name = prepareMonitorInterface(request)
        val operation = activateOperation(request, name)
        onChanged()
        try {
            launchProcess(binary, operation, name)
        } catch (error: Throwable) {
            recordStartFailure(operation, error)
            throw error
        }
        true
    }

    private fun prepareMonitorInterface(request: CaptureDeauthRequest): String {
        val source = monitorSources().firstOrNull { it.id == request.monitorInputId }
            ?: error("所选监听输入已不可用")
        onPrepareChannel(source.id)
        val flow = flows.monitorFlow(portId, source.id)
        val input = flow.open()
        try {
            val result = runBlocking {
                input.setChannel(MonitorChannelSetting(request.frequencyMhz, 0, request.frequencyMhz, 0))
            }
            check(result.success) { result.message ?: "无法把监听网卡切换到目标频率" }
            val current = input.state.value
            val name = current.interfaceName.orEmpty()
            require(AireplayArguments.SafeInterface.matches(name)) { "无法读取所选监听网卡的合法名称" }
            check(current.channel?.primaryMhz == request.frequencyMhz) {
                "监听网卡未切换到目标频率，当前为${current.channel?.primaryMhz ?: 0}兆赫"
            }
            return name
        } finally {
            runCatching { input.close() }
        }
    }

    private fun activateOperation(request: CaptureDeauthRequest, interfaceName: String): Operation {
        val now = System.currentTimeMillis()
        val operation = Operation(request, now)
        synchronized(lock) {
            check(!closed) { "监听模块正在关闭" }
            check(active == null) { "已有注入操作正在运行" }
            active = operation
            state = CaptureDeauthState(
                mode = request.mode,
                running = true,
                targetSsid = request.ssid,
                bssid = request.bssid,
                clientMac = request.clientMac,
                frequencyMhz = request.frequencyMhz,
                interfaceName = interfaceName,
                count = request.count,
                reasonCode = request.reasonCode,
                message = if (request.mode == CaptureDeauthMode.DEAUTH) "正在准备解除认证" else "正在准备注入测试",
                startedAt = now,
                updatedAt = now,
            )
        }
        return operation
    }

    private fun launchProcess(binary: File, operation: Operation, interfaceName: String) {
        val process = ProcessBuilder(command(binary, operation.request, interfaceName))
            .redirectErrorStream(true)
            .start()
        val stopBeforeRead = synchronized(lock) {
            if (active === operation) operation.process = process
            operation.stopping || operation.exited
        }
        if (stopBeforeRead) {
            runCatching { process.destroyForciblyCompat() }
            return
        }
        Thread({ readOutput(operation, process) }, "capture-deauth-output")
            .apply { isDaemon = true; start() }
    }

    private fun recordStartFailure(operation: Operation, error: Throwable) {
        val known = synchronized(lock) {
            if (active !== operation) return@synchronized null
            active = null
            state = state.copy(
                running = false,
                message = "启动失败：${error.message ?: error.javaClass.name}",
                output = operation.output.toList(),
                updatedAt = System.currentTimeMillis(),
            )
            operation.process
        }
        known?.let { runCatching { it.destroyForciblyCompat() } }
        onChanged()
    }

    private fun readOutput(operation: Operation, process: Process) {
        try {
            process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (operation.stopping) break
                    handleOutput(operation, line)
                }
            }
        } catch (error: Throwable) {
            if (!operation.stopping) handleOutput(operation, "读取输出失败：${error.message ?: error.javaClass.name}")
        }
        val code = runCatching { process.waitFor() }.getOrDefault(-1)
        handleExit(operation, code)
    }

    private fun handleOutput(operation: Operation, line: String) {
        val text = redact(line)
        if (text.isBlank()) return
        val changed = synchronized(lock) {
            if (active !== operation) return@synchronized false
            operation.output.add(text)
            while (operation.output.size > MAX_OUTPUT_LINES) operation.output.removeAt(0)
            state = state.copy(
                output = operation.output.toList(),
                injectionConfirmed = state.injectionConfirmed || AireplayArguments.confirmsInjection(text),
                updatedAt = System.currentTimeMillis(),
            )
            true
        }
        if (changed) onChanged()
    }

    private fun handleExit(operation: Operation, code: Int) {
        val changed = synchronized(lock) {
            if (active !== operation) return@synchronized false
            operation.exited = true
            active = null
            val status = when {
                operation.stopping -> "已停止"
                code == 0 -> "操作完成"
                else -> "操作失败，退出码$code"
            }
            state = state.copy(
                running = false,
                exitCode = code,
                message = if (state.injectionConfirmed) "$status，注入已确认" else status,
                output = operation.output.toList(),
                updatedAt = System.currentTimeMillis(),
            )
            true
        }
        if (changed) onChanged()
    }

    fun stop(): Boolean {
        val target = synchronized(lock) {
            val current = active ?: return false
            current.stopping = true
            state = state.copy(message = "正在停止", updatedAt = System.currentTimeMillis())
            current
        }
        onChanged()
        val process = target.process
        if (process != null) {
            Thread({
                runCatching { process.destroyForciblyCompat() }
                    .onFailure { error ->
                        var changed = false
                        synchronized(lock) {
                            if (active === target) {
                                active = null
                                state = state.copy(
                                    running = false,
                                    message = "停止失败：${error.message ?: error.javaClass.name}",
                                    updatedAt = System.currentTimeMillis(),
                                )
                                changed = true
                            }
                        }
                        if (changed) onChanged()
                    }
            }, "capture-deauth-stop").apply { isDaemon = true; start() }
        }
        return true
    }

    private fun monitorSources(): List<WorldInputSource> =
        flows.inputs(portId).filter { it.type == FlowType.MONITOR }

    private fun interfaceName(inputSourceId: String): String? = runCatching {
        val flow = flows.monitorFlow(portId, inputSourceId)
        val input = flow.open()
        try {
            input.state.value.interfaceName?.takeIf(String::isNotEmpty)
        } finally {
            runCatching { input.close() }
        }
    }.getOrNull()

    private fun command(binary: File, request: CaptureDeauthRequest, interfaceName: String): List<String> {
        return listOf(binary.absolutePath) + AireplayArguments.build(request, interfaceName)
    }

    override fun close() {
        synchronized(operationLock) {
            val target = synchronized(lock) {
                if (closed) return
                closed = true
                active?.also { it.stopping = true }
            }
            target?.process?.let { runCatching { it.destroyForciblyCompat() } }
            synchronized(lock) {
                if (target != null && active === target) {
                    active = null
                    state = state.copy(running = false, message = "已停止", updatedAt = System.currentTimeMillis())
                }
            }
        }
    }

    private companion object {
        const val MAX_OUTPUT_LINES = 200
        fun redact(line: String): String = line.trimEnd().take(1000)
        fun Process.destroyForciblyCompat() {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) destroyForcibly() else destroy()
        }
    }
}
