package io.github.bszapp.wifitoolbox.service.world.modules.connection

import io.github.bszapp.wifitoolbox.service.*
import io.github.bszapp.wifitoolbox.service.world.flow.managed.*

import io.github.bszapp.wifitoolbox.contract.world.flow.WpsCapturedNetwork
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshake
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeStage
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskPhase
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WorldWpsStart
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WorldWpsState
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsTaskSlot
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal interface WorldWpsSink {
    fun ensureRunning()
    fun log(text: String)
    fun logAuditResult(text: String)
}

internal enum class WorldWpsMode { PIN, PBC }

internal data class WorldWpsRequest(
    val mode: WorldWpsMode,
    val targetMac: String? = null,
    val pin: String? = null,
    val localMac: String? = null,
    val completeProtocol: Boolean = true,
    val excludeMacs: List<String> = emptyList(),
)

internal data class WorldWpsFailure(val code: String, val detail: String, val maxMMessage: Int)

internal data class WorldWpsResult(
    val network: WpsCapturedNetwork?,
    val success: Boolean,
    val firstHalfValid: Boolean,
    val maxMMessage: Int,
    val failure: WorldWpsFailure?,
    val handshake: WpsHandshake?,
    val status: String,
    val timedOut: Boolean,
)

/** 供应方只需实现结构化WPS会话；上层不识别供应方日志或传输协议。 */
internal interface WorldWpsProvider {
    fun supports(module: Long, connectionUuid: String): Boolean
    fun supportsLocalMac(module: Long, connectionUuid: String): Boolean
    fun open(
        module: Long,
        connectionUuid: String,
        sink: WorldWpsSink,
        onProgress: (WpsHandshakeProgress) -> Unit,
    ): WorldWpsSession
}

internal interface WorldWpsSession : AutoCloseable {
    fun start()
    fun run(request: WorldWpsRequest, restartRequested: () -> Boolean = { false }): WorldWpsResult
    fun cancel(): Boolean
}

internal class WpsSettingsChangedException : RuntimeException("WPS运行配置已更新")

internal class WorldWpsTasks(
    private val androidApi: () -> AndroidApi,
    private val reportError: (String, Throwable) -> Unit,
    private val connectionValid: (module: Long, connectionUuid: String) -> Boolean,
    private val providers: List<WorldWpsProvider>,
) : AutoCloseable {
    private val executor = Executors.newCachedThreadPool { job ->
        Thread(job, "world-wps-task").apply { isDaemon = true }
    }
    private val lock = Any()
    private val active = mutableMapOf<Long, Active>()

    private fun provider(module: Long, connectionUuid: String): WorldWpsProvider =
        providers.firstOrNull { it.supports(module, connectionUuid) } ?: error("当前控制后端未提供WPS能力")

    fun supports(module: Long, connectionUuid: String) = providers.any { it.supports(module, connectionUuid) }
    fun diagnostic(module: Long, connectionUuid: String): String = providers.joinToString(prefix = "[", postfix = "]") { provider ->
        val result = runCatching { provider.supports(module, connectionUuid) }
        provider.javaClass.simpleName + "=" + result.fold(
            onSuccess = { it.toString() },
            onFailure = { "error:${it.javaClass.simpleName}:${it.message}" },
        )
    }
    fun supportsLocalMac(module: Long, connectionUuid: String) =
        provider(module, connectionUuid).supportsLocalMac(module, connectionUuid)

    private class Active(
        val module: Long,
        val connectionUuid: String,
        val taskId: Long,
        val inputName: String,
        val input: WorldWpsStart,
        val targetMac: String,
        val store: WorldModuleTasks,
    ) {
        val stop = AtomicBoolean()
        val done = CountDownLatch(1)
        val values = Any()
        val networks = mutableListOf<WpsCapturedNetwork>()
        var handshake: WpsHandshakeProgress? = null
        var continuousCapture = input.continuousCapture
        var autoSaveToDevice = input.autoSaveToDevice
        var useIncompleteProtocol = input.useIncompleteProtocol
        var ignoreRepeatedDevices = input.ignoreRepeatedDevices
        var settingsRevision = 0L
        @Volatile var session: WorldWpsSession? = null
        @Volatile var thread: Thread? = null

        fun state(): WorldWpsState = synchronized(values) {
            WorldWpsState(
                inputName = inputName,
                ssid = input.ssid,
                pin = input.pin,
                targetMac = targetMac,
                localMac = input.localMac,
                continuousCapture = continuousCapture,
                autoSaveToDevice = autoSaveToDevice,
                useIncompleteProtocol = useIncompleteProtocol,
                ignoreRepeatedDevices = ignoreRepeatedDevices,
                networkCount = networks.size,
                handshake = handshake,
                networks = networks.toList(),
            )
        }
    }

    fun start(
        module: Long,
        connectionUuid: String,
        input: WorldWpsStart,
        scanResults: List<WorldNetwork>,
        store: WorldModuleTasks,
    ) {
        require(input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction || input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcAction) { "无效的WPS任务类型" }
        val localMac = input.localMac.trim()
        if (localMac.isNotEmpty()) {
            require(supportsLocalMac(module, connectionUuid)) { "当前WPS控制后端不支持设置本机MAC" }
            require(localMac.matches(Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) &&
                localMac != "00:00:00:00:00:00" && localMac.take(2).toInt(16) and 1 == 0) {
                "本机MAC必须为有效的单播地址"
            }
        }
        val normalized = input.copy(localMac = localMac)
        val targetMac = if (input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction) {
            require(input.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "SSID长度应为1到32字节" }
            require(input.pin.matches(Regex("(?:[0-9]{4}|[0-9]{8})"))) { "PIN应为4位或8位数字" }
            scanResults.filter { it.ssid == input.ssid && (it.wps != null || it.security.contains("WPS")) }
                .maxByOrNull { if (it.level == 0) Int.MIN_VALUE else it.level }?.bssid
                ?: error("当前SCAN输入没有同名且带WPS广播的接入点")
        } else ""
        val selectedProvider = provider(module, connectionUuid)
        val title = if (input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction) "WPS PIN" else "WPS-PBC"
        val initial = "任务已创建：type=" + if (input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction) "WpsPin" else "WpsPbc"
        val initialState = WorldWpsState(
            inputName = "MANAGED输入",
            ssid = normalized.ssid,
            pin = normalized.pin,
            targetMac = targetMac,
            localMac = normalized.localMac,
            continuousCapture = normalized.continuousCapture,
            autoSaveToDevice = normalized.autoSaveToDevice,
            useIncompleteProtocol = normalized.useIncompleteProtocol,
            ignoreRepeatedDevices = normalized.ignoreRepeatedDevices,
        )
        store.begin(WpsTaskSlot, normalized.action, title,
            listOf(normalized.ssid, targetMac).filter(String::isNotBlank).joinToString("，"), initialState, initial)
        val task = Active(module, connectionUuid, store.currentId(), "MANAGED输入", normalized, targetMac, store)
        synchronized(lock) {
            check(active[module] == null) { "当前网络连接模块已有WPS任务" }
            active[module] = task
        }
        executor.execute { execute(task, selectedProvider) }
    }

    fun stop(module: Long, taskId: Long): Boolean {
        val task = synchronized(lock) {
            active[module]?.takeIf { it.taskId == taskId }?.also { active.remove(module, it) }
        } ?: return false
        task.stop.set(true)
        runCatching { task.session?.cancel() }
        task.store.append(WpsTaskSlot, "任务已停止")
        task.store.finish(WpsTaskSlot, WorldTaskPhase.STOPPED, "任务已停止")
        return true
    }

    fun update(module: Long, action: WorldAction, enabled: Boolean): Boolean {
        val task = synchronized(lock) { active[module] } ?: return false
        if (task.input.action != io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPbcAction) return false
        var restart = false
        val message = synchronized(task.values) {
            when (action) {
                io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsCaptureContinuousAction -> {
                    task.continuousCapture = enabled
                    "持续捕获已更新为 $enabled"
                }
                io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsAutoSaveAction -> {
                    task.autoSaveToDevice = enabled
                    "自动保存已更新为 $enabled"
                }
                io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsIncompleteProtocolAction -> {
                    restart = task.useIncompleteProtocol != enabled
                    task.useIncompleteProtocol = enabled
                    if (restart) task.settingsRevision++
                    "不使用完整协议已更新为 $enabled"
                }
                io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsIgnoreRepeatedAction -> {
                    restart = task.ignoreRepeatedDevices != enabled
                    task.ignoreRepeatedDevices = enabled
                    if (restart) task.settingsRevision++
                    "忽略重复握手设备已更新为 $enabled"
                }
                else -> return false
            }
        }
        task.store.append(WpsTaskSlot, message)
        task.store.updateDetail(WpsTaskSlot, task.state())
        if (restart) task.session?.cancel()
        return true
    }

    fun stopAll() {
        val tasks = synchronized(lock) { active.values.toList() }
        tasks.forEach { stop(it.module, it.taskId) }
    }

    fun activeModules(): List<Long> = synchronized(lock) { active.keys.sorted() }

    private fun owns(task: Active): Boolean = synchronized(lock) { active[task.module] === task }

    private fun execute(task: Active, provider: WorldWpsProvider) {
        task.thread = Thread.currentThread()
        val context = object : WorldWpsSink {
            override fun ensureRunning() {
                if (task.stop.get() || Thread.currentThread().isInterrupted) throw InterruptedException("任务已收到停止请求")
                check(connectionValid(task.module, task.connectionUuid)) { "WPS控制输入已变更" }
            }

            override fun log(text: String) {
                if (owns(task)) task.store.append(WpsTaskSlot, text)
            }
            override fun logAuditResult(text: String) = log(text)
        }
        try {
            provider.open(task.module, task.connectionUuid, context) progress@{ progress ->
                if (!owns(task)) return@progress
                synchronized(task.values) { task.handshake = progress }
                task.store.updateDetail(WpsTaskSlot, task.state())
            }.use { session ->
                task.session = session
                session.start()
                if (task.input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.WpsPinAction) runPin(task, session, context)
                else runPbc(task, session, context)
            }
            if (synchronized(lock) { active[task.module] === task }) {
                task.store.finish(WpsTaskSlot, WorldTaskPhase.SUCCEEDED)
            }
        } catch (_: InterruptedException) {
            if (synchronized(lock) { active[task.module] === task }) {
                task.store.append(WpsTaskSlot, "任务已停止")
                task.store.finish(WpsTaskSlot, WorldTaskPhase.STOPPED, "任务已停止")
            }
            Thread.interrupted()
        } catch (error: Throwable) {
            if (synchronized(lock) { active[task.module] === task }) {
                val message = "任务失败：${error.message ?: error.javaClass.name}"
                task.store.append(WpsTaskSlot, message)
                task.store.finish(WpsTaskSlot, WorldTaskPhase.FAILED, message)
                reportError("WPS任务", error)
            }
        } finally {
            task.session = null
            synchronized(lock) { active.remove(task.module, task) }
            task.done.countDown()
        }
    }

    private fun runPin(task: Active, session: WorldWpsSession, context: WorldWpsSink) {
        context.log("使用 PIN 配网：${task.input.ssid}，本次最强接入点=${task.targetMac}")
        val result = session.run(WorldWpsRequest(
            mode = WorldWpsMode.PIN,
            targetMac = task.targetMac,
            pin = task.input.pin,
            localMac = task.input.localMac.takeIf(String::isNotBlank),
            completeProtocol = true,
        ))
        if (!owns(task)) return
        val network = result.network
        if (network != null) {
            synchronized(task.values) {
                task.networks += network
                task.handshake = WpsHandshakeProgress(WpsHandshakeStage.SAVING_NETWORK)
            }
            task.store.updateDetail(WpsTaskSlot, task.state())
            save(network, context)
            context.log("已获取网络名称和密码：${network.ssid}")
        } else context.log("未获取到网络密码")
        context.log(if (result.success) "WPS PIN 配网完成" else "WPS PIN 本轮未完成协议，详情见日志")
    }

    private fun runPbc(task: Active, session: WorldWpsSession, context: WorldWpsSink) {
        var attempt = 0
        while (true) {
            context.ensureRunning()
            val (revision, request) = task.pbcAttempt()
            attempt++
            context.log("开始第${attempt}次WPS-PBC捕获")
            val result = try {
                session.run(request) { synchronized(task.values) { task.settingsRevision != revision } }
            } catch (_: WpsSettingsChangedException) {
                context.log("WPS运行配置已更新，使用最新参数重新创建PBC任务")
                continue
            }
            context.ensureRunning()
            if (synchronized(task.values) { task.settingsRevision != revision }) {
                context.log("WPS运行配置已更新，使用最新参数重新创建PBC任务")
                continue
            }
            result.network?.let { network ->
                synchronized(task.values) { task.networks += network }
                context.log("已获取网络：ssid=${network.ssid} mac=${network.mac}")
                task.store.updateDetail(WpsTaskSlot, task.state())
                if (synchronized(task.values) { task.autoSaveToDevice }) save(network, context)
            }
            if (!synchronized(task.values) { task.continuousCapture }) return
            context.log("持续捕获已开启，创建下一次WPS-PBC任务")
        }
    }

    private fun Active.pbcAttempt(): Pair<Long, WorldWpsRequest> = synchronized(values) {
        settingsRevision to WorldWpsRequest(
            mode = WorldWpsMode.PBC,
            localMac = input.localMac.takeIf(String::isNotBlank),
            completeProtocol = !useIncompleteProtocol,
            excludeMacs = if (ignoreRepeatedDevices) networks.map { it.mac.lowercase() }.distinct() else emptyList(),
        )
    }

    private fun save(network: WpsCapturedNetwork, context: WorldWpsSink) {
        runCatching { androidApi().saveWifiNetwork(network.ssid, network.password) }.onSuccess {
            context.log("已保存到 Android：networkId=$it，自动加入=false")
        }.onFailure {
            context.log("自动保存失败：${it.message}")
            reportError("自动保存WPS捕获网络", it)
        }
    }

    override fun close() {
        stopAll()
        executor.shutdownNow()
    }
}
