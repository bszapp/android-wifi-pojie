package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.task.ConnectWifiStage
import io.github.bszapp.wifitoolbox.contract.task.ConnectWifiFailureFlags
import io.github.bszapp.wifitoolbox.contract.task.ConnectWifiTaskConfig
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldConnectionStart
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskPhase
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskSlot
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 网络连接模块只持有自身任务状态，并通过MANAGED线路提交通用请求。 */
internal class WorldConnectionTasks(
    private val router: WorldRouter,
    private val managed: WorldManagedConnections,
    private val tasks: (Long) -> WorldModuleTasks,
) : AutoCloseable {
    private data class Key(val module: Long, val inputId: Long)
    private class Active(
        val key: Key,
        val input: ManagedInput,
        val request: WorldConnectionStart,
        val store: WorldModuleTasks,
    ) {
        val stop = AtomicBoolean()
        @Volatile var thread: Thread? = null
        @Volatile var ssid = request.ssid
        @Volatile var handshakeStep = 0
    }

    private val lock = Any()
    private val active = linkedMapOf<Key, Active>()
    private val executor = Executors.newCachedThreadPool { job ->
        Thread(job, "world-connection-task").apply { isDaemon = true }
    }

    fun start(world: String, module: Long, input: WorldConnectionStart) {
        val snapshot = router.snapshot()
        require(world == snapshot.worldId && snapshot.modules.any {
            it.id == module && it.kind == ModuleKind.CONNECTION
        }) { "连接模块已移除" }
        val selected = selectInput(world, module, input.managedInputId, input.action)
        val address = input.localMac.trim()
        if (address.isNotEmpty()) require(managed.validLocalMac(address)) { "本机MAC必须为有效的单播地址" }
        val store = tasks(module)
        require(!store.active()) { "当前模块已有运行中的任务" }
        val title = when (input.action) {
            WorldAction.CONNECT_SAVED -> "使用已保存配置连接"
            WorldAction.TEST_CONNECTION -> "测试连通性"
            WorldAction.CONNECT, WorldAction.CONNECT_REPLACE -> "连接网络"
            else -> error("无效的任务类型")
        }
        store.begin(
            WorldTaskSlot.CONNECTION, input.action, title,
            listOf(input.ssid, input.bssid).filter(String::isNotBlank).joinToString("，"),
            firstLog = "任务类型：$title",
        )
        val task = Active(Key(module, selected.wire), selected, input, store)
        synchronized(lock) { active[task.key] = task }
        executor.execute { run(task) }
    }

    private fun run(task: Active) {
        task.thread = Thread.currentThread()
        val input = task.request
        val config = input.config ?: ConnectWifiTaskConfig(
            timeoutMillis = 8_000,
            failureFlags = ConnectWifiFailureFlags(
                passwordError = true,
                handshakeAttemptsExceeded = null,
                handshakeTimeout = null,
            ),
        )
        val sink = object : ManagedEventSink {
            override fun ensureRunning() {
                if (task.stop.get() || Thread.currentThread().isInterrupted ||
                    synchronized(lock) { active[task.key] !== task }) {
                    throw InterruptedException("连接任务已停止")
                }
                check(router.connectionInput(router.id, task.key.module, task.key.inputId)?.route == task.input.route) {
                    "连接输入已变更"
                }
            }

            override fun userLog(text: String, time: Long) {
                if (synchronized(lock) { active[task.key] === task }) {
                    task.store.append(WorldTaskSlot.CONNECTION, text, time)
                }
            }

            override fun connectionState(value: ManagedConnectionState) {
                value.wpaHandshakeStep?.let { task.handshakeStep = it }
                value.stage?.let { task.store.setStage(WorldTaskSlot.CONNECTION, stageText(it)) }
            }
        }
        try {
            val result = managed.execute(task.input.route, ManagedRequest.Connect(ManagedConnectRequest(
                mode = if (input.action == WorldAction.CONNECT_SAVED) ManagedConnectionMode.SAVED else ManagedConnectionMode.NEW,
                ssid = input.ssid,
                credential = input.credential,
                savedNetworkId = input.networkId,
                replaceExisting = input.replaceExisting || input.action == WorldAction.CONNECT_REPLACE,
                localMac = input.localMac.takeIf(String::isNotBlank),
                deviceName = input.deviceName.trim().takeIf(String::isNotBlank),
                timeoutMillis = config.timeoutMillis,
                handshakeTimeoutMillis = config.failureFlags.handshakeTimeout?.handshakeStepTimeoutMillis,
                maxHandshakeAttempts = config.failureFlags.handshakeAttemptsExceeded?.maxHandshakeAttempts,
                passwordError = config.failureFlags.passwordError,
                handshakeOnly = false,
                retainConnection = input.action != WorldAction.TEST_CONNECTION,
                retainConfiguration = input.action != WorldAction.TEST_CONNECTION,
            )), sink) as ManagedResult.Connection
            task.ssid = result.ssid
            when (result.outcome) {
                ManagedConnectionOutcome.SUCCESS -> finish(task, WorldTaskPhase.SUCCEEDED,
                    if (input.action == WorldAction.TEST_CONNECTION) "测试连通性成功，连接已释放" else "连接成功")
                ManagedConnectionOutcome.FAILED -> finish(task, WorldTaskPhase.FAILED,
                    result.failureReason ?: failureStage("连接失败", task))
                ManagedConnectionOutcome.TIMEOUT -> finish(task, WorldTaskPhase.FAILED,
                    result.failureReason ?: failureStage("连接超时", task))
                ManagedConnectionOutcome.REJECTED -> finish(task, WorldTaskPhase.FAILED,
                    result.rejectionDescription ?: "路由器拒绝接入")
                ManagedConnectionOutcome.ERROR -> finish(task, WorldTaskPhase.FAILED, "连接执行异常")
            }
        } catch (_: InterruptedException) {
            finish(task, WorldTaskPhase.STOPPED, "任务已停止")
            Thread.interrupted()
        } catch (error: Throwable) {
            val message = error.message ?: error.javaClass.name
            task.store.append(WorldTaskSlot.CONNECTION, message)
            finish(task, WorldTaskPhase.FAILED, message)
        } finally {
            task.thread = null
        }
    }

    private fun selectInput(world: String, module: Long, inputId: Long, action: WorldAction): ManagedInput {
        val required = if (action == WorldAction.TEST_CONNECTION) WorldAction.CONNECT else action
        val inputs = router.connectionInputs(world, module)
        val selected = if (inputId >= 0L) inputs.firstOrNull { it.wire == inputId }
        else inputs.firstOrNull { required in managed.state(it.route)?.controls.orEmpty() }
        selected ?: error("所选MANAGED输入已移除")
        check(required in managed.state(selected.route)?.controls.orEmpty()) { "所选MANAGED输入不支持此连接操作" }
        return selected
    }

    private fun finish(task: Active, phase: WorldTaskPhase, stage: String) {
        synchronized(lock) {
            if (active.remove(task.key) !== task) return
        }
        task.store.finish(WorldTaskSlot.CONNECTION, phase, stage)
    }

    fun observe() = Unit

    fun stopTask(module: Long, taskId: Long): Boolean {
        val current = tasks(module).task(taskId) ?: return false
        if (current.slot != WorldTaskSlot.CONNECTION || current.phase != WorldTaskPhase.RUNNING) return false
        return stopWhere({ it.key.module == module }, "手动停止")
    }

    fun removeModule(module: Long) = stopWhere({ it.key.module == module }, "模块已移除")

    fun detachInvalid() = stopWhere({ task ->
        runCatching { router.connectionInput(router.id, task.key.module, task.key.inputId)?.route != task.input.route }
            .getOrDefault(true)
    }, "连接输入已变更")

    private fun stopWhere(predicate: (Active) -> Boolean, stage: String): Boolean {
        val matches = synchronized(lock) { active.values.filter(predicate) }
        matches.forEach {
            it.store.append(WorldTaskSlot.CONNECTION, stage)
            it.stop.set(true)
            it.thread?.interrupt()
        }
        return matches.isNotEmpty()
    }

    fun disconnect(world: String, module: Long, ssid: String, inputId: Long?) {
        val normalized = ssid.removeSurrounding("\"")
        val inputs = router.connectionInputs(world, module).filter { input ->
            val state = managed.state(input.route)
            when {
                inputId != null -> input.wire == inputId
                normalized.isNotEmpty() -> state?.connectedName?.removeSurrounding("\"") == normalized
                else -> !state?.connectedName.isNullOrBlank()
            }
        }
        if (inputId != null) require(inputs.isNotEmpty()) { "所选MANAGED输入已移除" }
        val running = synchronized(lock) {
            active.values.filter { task -> task.key.module == module && inputs.any { it.wire == task.key.inputId } }
        }
        running.forEach {
            it.stop.set(true)
            it.thread?.interrupt()
        }
        inputs.forEach { input ->
            managed.execute(input.route, ManagedRequest.Disconnect(managed.state(input.route)?.connectedId), silentSink)
        }
    }

    fun activitySummary(): String? = synchronized(lock) {
        active.keys.sortedWith(compareBy<Key> { it.module }.thenBy { it.inputId })
            .takeIf { it.isNotEmpty() }?.joinToString("，") { "网络连接（${it.module}）执行中" }
    }

    private fun failureStage(text: String, task: Active) =
        if (task.handshakeStep > 0) "$text，出错阶段=${task.handshakeStep}/4" else text

    private fun stageText(stage: ConnectWifiStage): String = when (stage) {
        ConnectWifiStage.ROUTER_COMMUNICATION -> "与路由器建立通信"
        ConnectWifiStage.WPA_HANDSHAKE_1_OF_4 -> "WPA握手1/4"
        ConnectWifiStage.WPA_HANDSHAKE_2_OF_4 -> "WPA握手2/4"
        ConnectWifiStage.WPA_HANDSHAKE_3_OF_4 -> "WPA握手3/4"
        ConnectWifiStage.WPA_HANDSHAKE_4_OF_4 -> "WPA握手4/4"
        ConnectWifiStage.IP_NEGOTIATION -> "获取IP地址"
    }

    private val silentSink = object : ManagedEventSink {
        override fun ensureRunning() = Unit
        override fun userLog(text: String, time: Long) = Unit
    }

    override fun close() {
        synchronized(lock) { active.values.toList() }.forEach {
            it.stop.set(true)
            it.thread?.interrupt()
        }
        executor.shutdownNow()
    }
}
