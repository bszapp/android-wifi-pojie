package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.task.WpsCapturedNetwork
import io.github.bszapp.wifitoolbox.contract.task.WpsHandshake
import io.github.bszapp.wifitoolbox.contract.task.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.task.WpsHandshakeStage
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskPhase
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskSlot
import io.github.bszapp.wifitoolbox.contract.world.WorldWpsStart
import io.github.bszapp.wifitoolbox.contract.world.WorldWpsState
import io.github.bszapp.wifitoolbox.contract.world.WorldNetwork
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
    val settingsChanged: Boolean,
    val firstHalfValid: Boolean,
    val maxMMessage: Int,
    val failure: WorldWpsFailure?,
    val handshake: WpsHandshake?,
    val status: String,
    val timedOut: Boolean,
)

/** 供应方只需实现结构化WPS会话；上层不识别供应方日志或传输协议。 */
internal interface WorldWpsProvider {
    fun supports(route: ManagedRoute): Boolean
    fun supportsLocalMac(route: ManagedRoute): Boolean
    fun open(
        route: ManagedRoute,
        sink: WorldWpsSink,
        onProgress: (WpsHandshakeProgress) -> Unit,
    ): WorldWpsSession
}

internal interface WorldWpsSession : AutoCloseable {
    fun start()
    fun run(
        request: WorldWpsRequest,
        changed: () -> Boolean = { false },
    ): WorldWpsResult
}

internal class WorldWpsTasks(
    private val androidApi: () -> AndroidApi,
    private val reportError: (String, Throwable) -> Unit,
    private val routeValid: (module: Long, inputId: Long, route: ManagedRoute) -> Boolean,
    private val providers: List<WorldWpsProvider>,
) : AutoCloseable {
    private val executor = Executors.newCachedThreadPool { job ->
        Thread(job, "world-wps-task").apply { isDaemon = true }
    }
    private val lock = Any()
    private val active = mutableMapOf<Long, Active>()

    private fun provider(route: ManagedRoute): WorldWpsProvider =
        providers.firstOrNull { it.supports(route) } ?: error("当前控制后端未提供WPS能力")

    fun supports(route: ManagedRoute) = providers.any { it.supports(route) }
    fun diagnostic(route: ManagedRoute): String = providers.joinToString(prefix = "[", postfix = "]") { provider ->
        val result = runCatching { provider.supports(route) }
        provider.javaClass.simpleName + "=" + result.fold(
            onSuccess = { it.toString() },
            onFailure = { "error:${it.javaClass.simpleName}:${it.message}" },
        )
    }
    fun supportsLocalMac(route: ManagedRoute) = provider(route).supportsLocalMac(route)

    private class Active(
        val module: Long,
        val inputId: Long,
        val route: ManagedRoute,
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
        var scriptSettingsRevision = 0L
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
        route: ManagedRoute,
        input: WorldWpsStart,
        scanResults: List<WorldNetwork>,
        store: WorldModuleTasks,
    ) {
        require(input.action == WorldAction.WPS_PIN || input.action == WorldAction.WPS_PBC) { "无效的WPS任务类型" }
        val localMac = input.localMac.trim()
        if (localMac.isNotEmpty()) {
            require(supportsLocalMac(route)) { "当前WPS控制后端不支持设置本机MAC" }
            require(localMac.matches(Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) &&
                localMac != "00:00:00:00:00:00" && localMac.take(2).toInt(16) and 1 == 0) {
                "本机MAC必须为有效的单播地址"
            }
        }
        val normalized = input.copy(localMac = localMac)
        val targetMac = if (input.action == WorldAction.WPS_PIN) {
            require(input.ssid.toByteArray(Charsets.UTF_8).size in 1..32) { "SSID长度应为1到32字节" }
            require(input.pin.matches(Regex("(?:[0-9]{4}|[0-9]{8})"))) { "PIN应为4位或8位数字" }
            scanResults.filter { it.ssid == input.ssid && (it.wps != null || it.security.contains("WPS")) }
                .maxByOrNull { if (it.level == 0) Int.MIN_VALUE else it.level }?.bssid
                ?: error("当前SCAN输入没有同名且带WPS广播的接入点")
        } else ""
        val selectedProvider = provider(route)
        val title = if (input.action == WorldAction.WPS_PIN) "WPS PIN" else "WPS-PBC"
        val initial = "任务已创建：type=" + if (input.action == WorldAction.WPS_PIN) "WpsPin" else "WpsPbc"
        val initialState = WorldWpsState(
            inputName = route.name,
            ssid = normalized.ssid,
            pin = normalized.pin,
            targetMac = targetMac,
            localMac = normalized.localMac,
            continuousCapture = normalized.continuousCapture,
            autoSaveToDevice = normalized.autoSaveToDevice,
            useIncompleteProtocol = normalized.useIncompleteProtocol,
            ignoreRepeatedDevices = normalized.ignoreRepeatedDevices,
        )
        store.begin(WorldTaskSlot.WPS, normalized.action, title,
            listOf(normalized.ssid, targetMac).filter(String::isNotBlank).joinToString("，"), initialState, initial)
        val task = Active(module, normalized.managedInputId, route, store.currentId(), route.name, normalized, targetMac, store)
        synchronized(lock) {
            check(active[module] == null) { "当前网络连接模块已有WPS任务" }
            active[module] = task
        }
        executor.execute { execute(task, selectedProvider) }
    }

    fun stop(module: Long, taskId: Long): Boolean {
        val task = synchronized(lock) { active[module]?.takeIf { it.taskId == taskId } } ?: return false
        task.stop.set(true)
        task.thread?.interrupt()
        return true
    }

    fun update(module: Long, action: WorldAction, enabled: Boolean): Boolean {
        val task = synchronized(lock) { active[module] } ?: return false
        if (task.input.action != WorldAction.WPS_PBC) return false
        val message = synchronized(task.values) {
            when (action) {
                WorldAction.WPS_CAPTURE_CONTINUOUS -> {
                    task.continuousCapture = enabled
                    "持续捕获已更新为 $enabled"
                }
                WorldAction.WPS_AUTO_SAVE -> {
                    task.autoSaveToDevice = enabled
                    "自动保存已更新为 $enabled"
                }
                WorldAction.WPS_INCOMPLETE_PROTOCOL -> {
                    if (task.useIncompleteProtocol != enabled) {
                        task.useIncompleteProtocol = enabled
                        task.scriptSettingsRevision++
                    }
                    "不使用完整协议已更新为 $enabled"
                }
                WorldAction.WPS_IGNORE_REPEATED -> {
                    if (task.ignoreRepeatedDevices != enabled) {
                        task.ignoreRepeatedDevices = enabled
                        task.scriptSettingsRevision++
                    }
                    "忽略重复握手设备已更新为 $enabled"
                }
                else -> return false
            }
        }
        task.store.append(WorldTaskSlot.WPS, message)
        task.store.updateWps(WorldTaskSlot.WPS, task.state())
        return true
    }

    fun stopAll() {
        val tasks = synchronized(lock) { active.values.toList() }
        tasks.forEach { it.stop.set(true); it.thread?.interrupt() }
        tasks.forEach { it.done.await(20, TimeUnit.SECONDS) }
    }

    fun activeModules(): List<Long> = synchronized(lock) { active.keys.sorted() }

    private fun execute(task: Active, provider: WorldWpsProvider) {
        task.thread = Thread.currentThread()
        val context = object : WorldWpsSink {
            override fun ensureRunning() {
                if (task.stop.get() || Thread.currentThread().isInterrupted) throw InterruptedException("任务已收到停止请求")
                check(routeValid(task.module, task.inputId, task.route)) { "WPS控制输入已变更" }
            }

            override fun log(text: String) = task.store.append(WorldTaskSlot.WPS, text)
            override fun logAuditResult(text: String) = log(text)
        }
        try {
            provider.open(task.route, context) { progress ->
                synchronized(task.values) { task.handshake = progress }
                task.store.updateWps(WorldTaskSlot.WPS, task.state())
            }.use { session ->
                session.start()
                if (task.input.action == WorldAction.WPS_PIN) runPin(task, session, context)
                else runPbc(task, session, context)
            }
            task.store.finish(WorldTaskSlot.WPS, WorldTaskPhase.SUCCEEDED)
        } catch (_: InterruptedException) {
            task.store.append(WorldTaskSlot.WPS, "任务已停止")
            task.store.finish(WorldTaskSlot.WPS, WorldTaskPhase.STOPPED, "任务已停止")
            Thread.interrupted()
        } catch (error: Throwable) {
            val message = "任务失败：${error.message ?: error.javaClass.name}"
            task.store.append(WorldTaskSlot.WPS, message)
            task.store.finish(WorldTaskSlot.WPS, WorldTaskPhase.FAILED, message)
            reportError("WPS任务", error)
        } finally {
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
        val network = result.network
        if (network != null) {
            synchronized(task.values) {
                task.networks += network
                task.handshake = WpsHandshakeProgress(WpsHandshakeStage.SAVING_NETWORK)
            }
            task.store.updateWps(WorldTaskSlot.WPS, task.state())
            save(network, context)
            context.log("已获取网络名称和密码：${network.ssid}")
        } else context.log("未获取到网络密码")
        context.log(if (result.success) "WPS PIN 配网完成" else "WPS PIN 本轮未完成协议，详情见日志")
    }

    private fun runPbc(task: Active, session: WorldWpsSession, context: WorldWpsSink) {
        var attempt = 0L
        while (true) {
            context.ensureRunning()
            val revision: Long
            val command: WorldWpsRequest
            synchronized(task.values) {
                revision = task.scriptSettingsRevision
                command = WorldWpsRequest(
                    mode = WorldWpsMode.PBC,
                    localMac = task.input.localMac.takeIf(String::isNotBlank),
                    completeProtocol = !task.useIncompleteProtocol,
                    excludeMacs = if (task.ignoreRepeatedDevices) {
                        task.networks.map { it.mac.lowercase() }.distinct()
                    } else emptyList(),
                )
            }
            context.log("开始第 ${++attempt} 次 WPS-PBC 捕获")
            val result = session.run(command) {
                synchronized(task.values) { task.scriptSettingsRevision != revision }
            }
            result.network?.let { network ->
                synchronized(task.values) { task.networks += network }
                context.log("已获取网络：ssid=${network.ssid} mac=${network.mac}")
                task.store.updateWps(WorldTaskSlot.WPS, task.state())
                if (synchronized(task.values) { task.autoSaveToDevice }) save(network, context)
            }
            if (result.settingsChanged) {
                context.log("脚本选项已更新，使用最新参数重新执行")
                continue
            }
            if (!synchronized(task.values) { task.continuousCapture }) return
            context.log("持续捕获已开启，提交下一轮 PBC 命令")
        }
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
