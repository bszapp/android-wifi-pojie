package io.github.bszapp.wifitoolbox.service

import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.WorldScan
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class WorldSupplicantPool(
    private val router: WorldRouter,
    private val terminals: TerminalManager,
    private val onEvents: (Long, List<WorldSupplicant.Event>) -> Unit,
    private val onLogs: (Long, List<WorldSupplicant.LogLine>) -> Unit,
) : AutoCloseable {
    private data class Session(
        val backend: WorldSupplicant,
        val startedAt: Long,
        var state: WorldScan? = null,
        var eventCursor: Long = 0,
        var logCursor: Long = 0,
    )

    private fun backend(id: Long, name: String) = WorldSupplicant(name, terminals) { line ->
        onLogs(id, listOf(WorldSupplicant.LogLine(-1, System.currentTimeMillis(), line)))
    }

    private val executor = Executors.newSingleThreadScheduledExecutor { job ->
        Thread(job, "world-card-managers").apply { isDaemon = true }
    }
    private val lock = Any()
    private val sessions = mutableMapOf<Long, Session>()
    private val managedLeases = mutableMapOf<Long, String>()
    private val retryAt = mutableMapOf<Long, Long>()
    private var available = true
    private val errors = mutableMapOf<Long, String>()

    fun start(dispatch: (() -> Unit) -> Unit) {
        executor.scheduleWithFixedDelay({
            try {
                dispatch(::synchronize)
            } catch (error: Exception) {
                Log.e("WorldSupplicantPool", "更新网卡管理器状态失败", error)
            }
        }, 0, 750, TimeUnit.MILLISECONDS)
    }

    fun setContainerAvailable(value: Boolean) = synchronized(lock) {
        available = value
        if (!value) sessions.keys.toList().forEach(::dispose)
        retryAt.clear()
        publish()
    }

    fun detachInvalid() {
        val inputs = router.managerInputs()
        synchronized(lock) {
            sessions.keys.toList().forEach { id ->
                val session = sessions.getValue(id)
                if (session.backend.interfaceName != inputs[id]) {
                    dispose(id)
                    retryAt.remove(id)
                    errors.remove(id)
                }
            }
            publish()
        }
    }

    private fun publish() {
        val inputs = router.managerInputs()
        val leased = if (available) managedLeases.filter { (id, name) -> inputs[id] == name } else emptyMap()
        router.managerState(
            sessions.filter { (id, session) -> session.state != null && inputs[id] == session.backend.interfaceName }
                .mapValues { (_, session) -> session.backend.interfaceName } + leased,
            errors.toMap(),
        )
    }

    private fun synchronize() {
        synchronized(lock) {
            if (!available) return
            val inputs = router.managerInputs()
            sessions.keys.toList().forEach { id ->
                val session = sessions.getValue(id)
                if (session.backend.interfaceName != inputs[id]) dispose(id)
            }
            retryAt.keys.retainAll(inputs.keys)
            errors.keys.retainAll(inputs.keys)
            for ((id, name) in inputs) {
                if (id in managedLeases) continue
                val now = SystemClock.elapsedRealtime()
                if (sessions[id] == null && (retryAt[id] ?: 0) <= now) {
                    var backend: WorldSupplicant? = null
                    try {
                        backend = backend(id, name)
                        backend.start()
                        sessions[id] = Session(backend, now)
                        errors.remove(id)
                    } catch (error: Exception) {
                        runCatching { backend?.close() }
                        cannotRun(id, error)
                    }
                }
                val session = sessions[id] ?: continue
                try {
                    if (session.backend.attach()) {
                        session.state = session.backend.scanState()
                        flushEvents(id, session)
                        flushLogs(id, session)
                    } else if (now - session.startedAt >= 10_000) {
                        error("容器网卡控制接口启动超时")
                    }
                } catch (error: Exception) {
                    dispose(id)
                    cannotRun(id, error)
                }
            }
            publish()
        }
    }

    private fun cannotRun(id: Long, error: Throwable) {
        retryAt[id] = SystemClock.elapsedRealtime() + 5_000
        val text = error.message ?: "网卡管理器未能启动"
        if (errors.put(id, text) != text) Log.w("WorldSupplicantPool", text, error)
    }

    private fun dispose(id: Long) {
        val session = sessions.remove(id) ?: return
        runCatching { session.backend.close() }
            .onFailure { Log.e("WorldSupplicantPool", "网卡进程收尾失败", it) }
    }

    fun state(id: Long): WorldScan? = synchronized(lock) {
        sessions[id]?.state
    }

    private fun flushEvents(id: Long, session: Session) {
        val batch = session.backend.events(session.eventCursor)
        val events = if (session.eventCursor + 1 < batch.oldest) {
            listOf(WorldSupplicant.Event(batch.oldest - 1, System.currentTimeMillis(), "网卡事件缓冲已满，部分日志丢失")) + batch.entries
        } else batch.entries
        if (events.isNotEmpty()) onEvents(id, events)
        session.eventCursor = batch.latest
    }

    private fun flushLogs(id: Long, session: Session) {
        val batch = session.backend.logs(session.logCursor)
        val entries = if (session.logCursor + 1 < batch.oldest) {
            listOf(WorldSupplicant.LogLine(batch.oldest - 1, System.currentTimeMillis(), "网卡日志缓冲已满，部分日志丢失")) + batch.entries
        } else batch.entries
        if (entries.isNotEmpty()) onLogs(id, entries)
        session.logCursor = batch.latest
    }

    fun flushEvents(id: Long) = synchronized(lock) {
        sessions[id]?.let {
            flushEvents(id, it)
            flushLogs(id, it)
        }
    }

    fun validAddress(address: String) = address.matches(Regex("(?:[0-9a-fA-F]{2}:){5}[0-9a-fA-F]{2}")) &&
        address != "00:00:00:00:00:00" && address.take(2).toInt(16) and 1 == 0

    internal class ManagedLease internal constructor(
        val interfaceName: String,
        private val release: () -> Unit,
    ) : AutoCloseable {
        private val closed = java.util.concurrent.atomic.AtomicBoolean()
        override fun close() {
            if (closed.compareAndSet(false, true)) release()
        }
    }

    fun acquireManaged(route: ManagedRoute): ManagedLease = synchronized(lock) {
        require(route.provider == ManagedProvider.CARD_MANAGER) { "MANAGED线路未指向网卡管理器" }
        val id = route.endpoint
        check(available) { "容器系统当前不可用" }
        check(id !in managedLeases) { "这个MANAGED控制后端已有运行中的任务" }
        val name = requireNotNull(router.managerInputs()[id]) { "网卡管理器上游已变更" }
        require(name == route.sourceName) { "MANAGED线路来源已变更" }
        val session = requireNotNull(sessions[id]) { "网卡管理器尚未就绪" }
        require(session.backend.interfaceName == name) { "网卡管理器上游已变更" }
        managedLeases[id] = name
        dispose(id)
        errors.remove(id)
        publish()
        ManagedLease(name) { releaseManaged(id, name) }
    }

    fun acquireWps(route: ManagedRoute): ManagedLease = acquireManaged(route)

    private fun releaseManaged(id: Long, interfaceName: String) = synchronized(lock) {
        if (managedLeases[id] != interfaceName) return@synchronized
        managedLeases.remove(id)
        if (available && router.managerInputs()[id] == interfaceName) {
            var backend: WorldSupplicant? = null
            try {
                backend = this@WorldSupplicantPool.backend(id, interfaceName)
                val startedAt = SystemClock.elapsedRealtime()
                backend.start()
                while (!backend.attach()) {
                    check(SystemClock.elapsedRealtime() - startedAt < 12_000) { "恢复网卡管理器超时" }
                    Thread.sleep(50)
                }
                sessions[id] = Session(backend, startedAt, backend.scanState())
                errors.remove(id)
            } catch (error: Exception) {
                runCatching { backend?.close() }
                cannotRun(id, error)
            }
        }
        publish()
    }

    fun applyAddress(id: Long, address: String) = synchronized(lock) {
        require(validAddress(address)) { "本机MAC必须为有效的单播地址" }
        val name = requireNotNull(router.managerInputs()[id]) { "网卡管理器上游已变更" }
        val old = requireNotNull(sessions[id]) { "网卡管理器尚未就绪" }
        require(old.backend.interfaceName == name) { "网卡管理器上游已变更" }
        val current = java.net.NetworkInterface.getByName(name)?.hardwareAddress
            ?.joinToString(":") { "%02x".format(it.toInt() and 255) }
        if (address.equals(current, true)) return@synchronized
        dispose(id)
        val backend = backend(id, name)
        try {
            val start = SystemClock.elapsedRealtime()
            backend.start(address)
            while (!backend.attach()) {
                check(SystemClock.elapsedRealtime() - start < 12_000) { "设置本机MAC后等待网卡管理器超时" }
                Thread.sleep(50)
            }
            sessions[id] = Session(backend, start, backend.scanState())
            errors.remove(id)
        } catch (error: Exception) {
            runCatching { backend.close() }
            cannotRun(id, error)
            throw error
        } finally { publish() }
    }

    fun testConnection(id: Long, ssid: String, password: String): TemporaryWifiNetworkRequest = synchronized(lock) {
        val session = requireNotNull(sessions[id]) { "网卡管理器尚未就绪" }
        require(router.managerInputs()[id] == session.backend.interfaceName) { "网卡管理器上游已变更" }
        val network = session.backend.temporary(ssid, password)
        TemporaryWifiNetworkRequest(network, removedExistingConfiguration = false) {
            synchronized(lock) {
                if (sessions[id] === session) {
                    session.backend.removeTemporary(network)
                    session.state = session.backend.scanState()
                }
            }
        }
    }

    fun <T> execute(id: Long, action: (WorldSupplicant) -> T): T = synchronized(lock) {
        check(id !in managedLeases) { "MANAGED控制后端正在执行任务" }
        val session = requireNotNull(sessions[id]) { "网卡管理器尚未就绪" }
        require(router.managerInputs()[id] == session.backend.interfaceName) { "网卡管理器上游已变更" }
        val result = action(session.backend)
        session.state = session.backend.scanState()
        result
    }

    override fun close() {
        executor.shutdownNow()
        synchronized(lock) {
            check(managedLeases.isEmpty()) { "MANAGED控制任务尚未结束" }
            sessions.keys.toList().forEach(::dispose)
        }
    }
}
