package io.github.bszapp.wifitoolbox.service.world.modules.connection

import io.github.bszapp.wifitoolbox.service.*
import io.github.bszapp.wifitoolbox.service.world.flow.managed.*

import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionConfig
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionFailureConditions
import io.github.bszapp.wifitoolbox.contract.world.flow.ManagedConnectionStage as ConnectWifiStage
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.WorldConnectionStart
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionTaskSlot
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskPhase
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 网络连接模块只持有自身任务状态，并通过MANAGED线路提交通用请求。 */
internal class WorldConnectionTasks(
    private val router: WorldRouter,
    private val flows: WorldFlowManager,
    private val tasks: (Long) -> WorldModuleTasks,
) : AutoCloseable {
    private data class Key(val module: Long, val connectionUuid: String)
    private class Active(
        val key: Key,
        val request: WorldConnectionStart,
        val store: WorldModuleTasks,
    ) {
        val stop = AtomicBoolean()
        @Volatile var thread: Thread? = null
        @Volatile var operation: ManagedOperation<ManagedResult.Connection>? = null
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
            it.id == module && it.kind == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionKind
        }) { "连接模块已移除" }
        val selected = selectInput(world, module, input.managedInputId)
        val address = input.localMac.trim()
        if (address.isNotEmpty()) require(validLocalMac(address)) { "本机MAC必须为有效的单播地址" }
        val store = tasks(module)
        require(!store.active()) { "当前模块已有运行中的任务" }
        val title = when (input.action) {
            io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectSavedAction -> "使用已保存配置连接"
            io.github.bszapp.wifitoolbox.contract.world.modules.connection.TestConnectionAction -> "测试连通性"
            io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectAction, io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectReplaceAction -> "连接网络"
            else -> error("无效的任务类型")
        }
        store.begin(
            ConnectionTaskSlot, input.action, title,
            listOf(input.ssid, input.bssid).filter(String::isNotBlank).joinToString("，"),
            firstLog = "任务类型：$title",
        )
        val task = Active(Key(module, selected), input, store)
        synchronized(lock) { active[task.key] = task }
        executor.execute { run(task) }
    }

    private fun run(task: Active) {
        task.thread = Thread.currentThread()
        val input = task.request
        val config = input.config ?: ManagedConnectionConfig(
            timeoutMillis = 8_000,
            failureFlags = ManagedConnectionFailureConditions(
                passwordError = true,
                handshakeAttemptsExceeded = null,
                handshakeTimeout = null,
            ),
        )
        try {
            val flow = flows.managedFlow(router.id, task.key.module, task.key.connectionUuid)
            val operation = flow.execute(ManagedCommand.Connect(ManagedConnectRequest(
                mode = if (input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectSavedAction) ManagedConnectionMode.SAVED else ManagedConnectionMode.NEW,
                ssid = input.ssid,
                credential = input.credential,
                savedNetworkId = input.networkId,
                replaceExisting = input.replaceExisting || input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectReplaceAction,
                localMac = input.localMac.takeIf(String::isNotBlank),
                deviceName = input.deviceName.trim().takeIf(String::isNotBlank),
                timeoutMillis = config.timeoutMillis,
                handshakeTimeoutMillis = config.failureFlags.handshakeTimeout?.handshakeStepTimeoutMillis,
                maxHandshakeAttempts = config.failureFlags.handshakeAttemptsExceeded?.maxHandshakeAttempts,
                passwordError = config.failureFlags.passwordError,
                handshakeOnly = false,
                retainConnection = input.action != io.github.bszapp.wifitoolbox.contract.world.modules.connection.TestConnectionAction,
                retainConfiguration = input.action != io.github.bszapp.wifitoolbox.contract.world.modules.connection.TestConnectionAction,
            )))
            task.operation = operation
            val result = runBlocking {
                operation.awaitEvents { event ->
                    if (synchronized(lock) { active[task.key] !== task }) return@awaitEvents
                    when (event) {
                        is ManagedEvent.Log -> task.store.append(ConnectionTaskSlot, event.text, event.timeMillis)
                        is ManagedEvent.ConnectionProgress -> {
                            event.value.wpaHandshakeStep?.let { task.handshakeStep = it }
                            event.value.stage?.let { task.store.setStage(ConnectionTaskSlot, stageText(it)) }
                        }
                        is ManagedEvent.WpsProgress -> Unit
                    }
                }
            }
            task.ssid = result.ssid
            when (result.outcome) {
                ManagedConnectionOutcome.SUCCESS -> finish(task, WorldTaskPhase.SUCCEEDED,
                    if (input.action == io.github.bszapp.wifitoolbox.contract.world.modules.connection.TestConnectionAction) "测试连通性成功，连接已释放" else "连接成功")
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
        } catch (_: CancellationException) {
            finish(task, WorldTaskPhase.STOPPED, "任务已停止")
            Thread.interrupted()
        } catch (error: Throwable) {
            val message = error.message ?: error.javaClass.name
            task.store.append(ConnectionTaskSlot, message)
            finish(task, WorldTaskPhase.FAILED, message)
        } finally {
            task.operation = null
            task.thread = null
        }
    }

    private fun selectInput(world: String, module: Long, inputId: Long): String {
        val inputs = flows.inputUuids(world, module, FlowType.MANAGED)
        val selected = if (inputId >= 0L) {
            runCatching { flows.connectionUuid(world, module, inputId, FlowType.MANAGED) }.getOrNull()
                ?.takeIf { it in inputs }
        } else inputs.firstOrNull { flows.managedFlow(world, module, it).state.value.available }
        return selected ?: error("所选MANAGED输入已移除")
    }

    private fun finish(task: Active, phase: WorldTaskPhase, stage: String) {
        synchronized(lock) {
            if (active.remove(task.key) !== task) return
        }
        task.store.finish(ConnectionTaskSlot, phase, stage)
    }

    fun observe() = Unit

    fun stopTask(module: Long, taskId: Long): Boolean {
        val current = tasks(module).task(taskId) ?: return false
        if (current.slot != ConnectionTaskSlot || current.phase != WorldTaskPhase.RUNNING) return false
        return stopWhere({ it.key.module == module }, "手动停止")
    }

    fun removeModule(module: Long) = stopWhere({ it.key.module == module }, "模块已移除")

    fun detachInvalid() = stopWhere({ task ->
        runCatching { flows.managedFlow(router.id, task.key.module, task.key.connectionUuid) }.isFailure
    }, "连接输入已变更")

    private fun stopWhere(predicate: (Active) -> Boolean, stage: String): Boolean {
        val matches = synchronized(lock) { active.values.filter(predicate) }
        matches.forEach {
            it.store.append(ConnectionTaskSlot, stage)
            it.stop.set(true)
            it.operation?.cancel()
            it.thread?.interrupt()
        }
        return matches.isNotEmpty()
    }

    fun disconnect(world: String, module: Long, ssid: String, inputId: Long?) {
        val normalized = ssid.removeSurrounding("\"")
        val inputs = flows.inputUuids(world, module, FlowType.MANAGED).filter { connectionUuid ->
            val state = flows.managedFlow(world, module, connectionUuid).state.value
            when {
                inputId != null -> flows.wireId(world, module, connectionUuid) == inputId
                normalized.isNotEmpty() -> state.link?.ssid?.removeSurrounding("\"") == normalized
                else -> !state.link?.ssid.isNullOrBlank()
            }
        }
        if (inputId != null) require(inputs.isNotEmpty()) { "所选MANAGED输入已移除" }
        val running = synchronized(lock) {
            active.values.filter { task -> task.key.module == module && task.key.connectionUuid in inputs }
        }
        running.forEach {
            it.stop.set(true)
            it.operation?.cancel()
            it.thread?.interrupt()
        }
        inputs.forEach { connectionUuid ->
            val flow = flows.managedFlow(world, module, connectionUuid)
            runBlocking {
                flow.execute(ManagedCommand.Disconnect(flow.state.value.link?.savedId)).await()
            }
        }
    }

    fun activitySummary(): String? = synchronized(lock) {
        active.keys.sortedWith(compareBy<Key> { it.module }.thenBy { it.connectionUuid })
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

    private fun validLocalMac(address: String) =
        address.matches(Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) &&
            address != "00:00:00:00:00:00" && address.take(2).toInt(16) and 1 == 0

    override fun close() {
        synchronized(lock) { active.values.toList() }.forEach {
            it.stop.set(true)
            it.operation?.cancel()
            it.thread?.interrupt()
        }
        executor.shutdownNow()
    }
}
