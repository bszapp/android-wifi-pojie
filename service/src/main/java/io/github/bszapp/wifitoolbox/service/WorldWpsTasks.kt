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
import io.github.bszapp.wifitoolbox.service.task.old.WpsFifoSession
import io.github.bszapp.wifitoolbox.service.task.old.WpsSessionContext
import org.json.JSONArray
import org.json.JSONObject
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
    fun sourceName(route: ManagedRoute): String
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

/** 本地网卡适配器：租用控制后端后直接复用旧版wps.py FIFO协议。 */
internal class TerminalWorldWpsProvider(
    private val terminals: TerminalManager,
    private val managers: WorldSupplicantPool,
) : WorldWpsProvider {
    override fun supports(route: ManagedRoute) =
        route.provider == ManagedProvider.CARD_MANAGER &&
            route.sourceName != null && ManagedCapability.WPS in route.capabilities
    override fun sourceName(route: ManagedRoute) = requireNotNull(route.sourceName) { "MANAGED线路没有声明来源名称" }
    override fun supportsLocalMac(route: ManagedRoute) =
        supports(route) && ManagedCapability.LOCAL_MAC in route.capabilities

    override fun open(
        route: ManagedRoute,
        sink: WorldWpsSink,
        onProgress: (WpsHandshakeProgress) -> Unit,
    ): WorldWpsSession {
        val lease = managers.acquireWps(route)
        val context = object : WpsSessionContext {
            override fun ensureRunning() = sink.ensureRunning()
            override fun log(text: String) = sink.log(text)
            override fun logAuditResult(text: String) = sink.logAuditResult(text)
        }
        val fifo = try {
            WpsFifoSession(terminals, context, lease.interfaceName, onProgress)
        } catch (error: Throwable) {
            lease.close()
            throw error
        }
        return object : WorldWpsSession {
            override fun start() = fifo.start()
            override fun run(request: WorldWpsRequest, changed: () -> Boolean): WorldWpsResult {
                val command = JSONObject()
                    .put("mode", request.mode.name.lowercase())
                    .put("mac", request.targetMac ?: JSONObject.NULL)
                    .put("pin", request.pin ?: JSONObject.NULL)
                    .put("localMac", request.localMac ?: JSONObject.NULL)
                    .put("completeProtocol", request.completeProtocol)
                    .put("excludeMacs", JSONArray(request.excludeMacs))
                val result = fifo.run(command, changed = changed)
                return WorldWpsResult(
                    network = result.network,
                    success = result.success,
                    settingsChanged = result.settingsChanged,
                    firstHalfValid = result.firstHalfValid,
                    maxMMessage = result.maxMMessage,
                    failure = result.failure?.let { WorldWpsFailure(it.code, it.detail, it.maxMMessage) },
                    handshake = result.handshake,
                    status = result.status,
                    timedOut = result.timedOut,
                )
            }
            override fun close() {
                try {
                    fifo.close()
                } finally {
                    lease.close()
                }
            }
        }
    }
}

internal class WorldWpsTasks(
    terminals: TerminalManager,
    managers: WorldSupplicantPool,
    private val androidApi: () -> AndroidApi,
    private val reportError: (String, Throwable) -> Unit,
    private val routeValid: (module: Long, route: ManagedRoute) -> Boolean,
    private val onFinished: (module: Long) -> Unit,
    providers: List<WorldWpsProvider>? = null,
) : AutoCloseable {
    private val providers = providers ?: listOf(TerminalWorldWpsProvider(terminals, managers))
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
    fun sourceName(route: ManagedRoute) = provider(route).sourceName(route)
    fun supportsLocalMac(route: ManagedRoute) = provider(route).supportsLocalMac(route)

    private class Active(
        val module: Long,
        val route: ManagedRoute,
        val taskId: Long,
        val sourceName: String,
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
                sourceName = sourceName,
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

    fun start(module: Long, route: ManagedRoute, input: WorldWpsStart, targetMac: String, store: WorldModuleTasks) {
        require(input.action == WorldAction.WPS_PIN || input.action == WorldAction.WPS_PBC) { "无效的WPS任务类型" }
        val selectedProvider = provider(route)
        val source = selectedProvider.sourceName(route)
        val title = if (input.action == WorldAction.WPS_PIN) "WPS PIN" else "WPS-PBC"
        val initial = "任务已创建：type=" + if (input.action == WorldAction.WPS_PIN) "WpsPin" else "WpsPbc"
        val initialState = WorldWpsState(
            sourceName = source,
            ssid = input.ssid,
            pin = input.pin,
            targetMac = targetMac,
            localMac = input.localMac,
            continuousCapture = input.continuousCapture,
            autoSaveToDevice = input.autoSaveToDevice,
            useIncompleteProtocol = input.useIncompleteProtocol,
            ignoreRepeatedDevices = input.ignoreRepeatedDevices,
        )
        store.begin(WorldTaskSlot.WPS, input.action, title,
            listOf(input.ssid, targetMac).filter(String::isNotBlank).joinToString("，"), initialState, initial)
        val task = Active(module, route, store.currentId(), source, input, targetMac, store)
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
                check(routeValid(task.module, task.route)) { "WPS控制输入已变更" }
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
            onFinished(task.module)
            task.done.countDown()
        }
    }

    private fun runPin(task: Active, session: WorldWpsSession, context: WorldWpsSink) {
        context.log("使用 PIN 配网：${task.input.ssid}，本次最强接入点=${task.targetMac}")
        try {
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
        } finally {
            synchronized(task.values) { task.handshake = WpsHandshakeProgress(WpsHandshakeStage.RESTORING_SYSTEM) }
            task.store.updateWps(WorldTaskSlot.WPS, task.state())
        }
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
