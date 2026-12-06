package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.service.world.flow.managed.*
import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 世界模块只能凭自身连接UUID经过这里读写标准流。 */
internal class WorldFlowManager(
    private val router: WorldRouter,
) : AutoCloseable {
    private val managedBackends = mutableListOf<ManagedFlowBackend>()
    private val monitorBackends = mutableListOf<MonitorFlowBackend>()
    private var scanProvider: ((Long) -> ScanFlow)? = null
    private val managedFlows = mutableMapOf<Pair<Long, String>, ManagedProxy>()
    private val executor = Executors.newCachedThreadPool { task ->
        Thread(task, "world-flow-operation").apply { isDaemon = true }
    }

    fun attachManagedBackend(value: ManagedFlowBackend) {
        managedBackends += value
    }

    fun attachMonitorBackend(value: MonitorFlowBackend) {
        monitorBackends += value
    }

    fun attachScanProvider(value: (Long) -> ScanFlow) {
        scanProvider = value
    }

    fun inputUuids(world: String, module: Long, type: FlowType): List<String> =
        router.inputConnectionUuids(world, module, type)

    fun outputUuids(world: String, module: Long, type: FlowType): List<String> =
        router.outputConnectionUuids(world, module, type)

    fun wireId(world: String, module: Long, connectionUuid: String): Long =
        router.connectionWireId(world, module, connectionUuid)

    fun connectionUuid(world: String, module: Long, wireId: Long, type: FlowType): String =
        router.connectionUuid(world, module, wireId, type)

    fun interfaceFlow(world: String, module: Long, connectionUuid: String): InterfaceFlow =
        InterfaceFlow(router.connectionSourceName(world, module, connectionUuid, FlowType.INTERFACE))

    @Synchronized
    fun managedFlow(world: String, module: Long, connectionUuid: String): ManagedFlow {
        router.connectionProvider(world, module, connectionUuid, FlowType.MANAGED)
        val key = module to connectionUuid
        return managedFlows.getOrPut(key) { ManagedProxy(module, connectionUuid) }.also { it.refresh() }
    }

    fun monitorFlow(world: String, module: Long, connectionUuid: String): MonitorFlow {
        router.connectionProvider(world, module, connectionUuid, FlowType.MONITOR)
        return MonitorProxy(module, connectionUuid)
    }

    fun scanFlow(world: String, module: Long, connectionUuid: String): ScanFlow {
        val provider = router.connectionProvider(world, module, connectionUuid, FlowType.SCAN)
        return requireNotNull(scanProvider) { "SCAN提供端尚未启动" }(provider)
    }

    @Synchronized
    fun refresh() {
        val iterator = managedFlows.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (runCatching { entry.value.refresh() }.isFailure) iterator.remove()
        }
    }

    private fun managedState(module: Long, connectionUuid: String): ManagedState {
        val endpoint = router.connectionProvider(router.id, module, connectionUuid, FlowType.MANAGED)
        return runCatching { managedBackend(endpoint).state(endpoint) }.getOrNull()
            ?: ManagedState(false, false, emptyList(), null, false, false)
    }

    private fun managedBackend(endpoint: Long): ManagedFlowBackend =
        managedBackends.singleOrNull { it.accepts(endpoint) }
            ?: error("MANAGED提供端不可用")

    private fun monitorBackend(endpoint: Long): MonitorFlowBackend =
        monitorBackends.singleOrNull { it.accepts(endpoint) }
            ?: error("MONITOR提供端不可用")

    private inner class ManagedProxy(
        private val module: Long,
        private val connectionUuid: String,
    ) : ManagedFlow {
        override val upstreamName: String
            get() = router.connectionSourceName(
                router.id,
                module,
                connectionUuid,
                FlowType.MANAGED,
            )
        private val mutableState = MutableStateFlow(managedState(module, connectionUuid))
        override val state: StateFlow<ManagedState> = mutableState.asStateFlow()

        fun refresh() {
            mutableState.value = managedState(module, connectionUuid)
        }

        override fun <Result> execute(command: ManagedCommand<Result>): ManagedOperation<Result> {
            val endpoint = router.connectionProvider(router.id, module, connectionUuid, FlowType.MANAGED)
            val backend = managedBackend(endpoint)
            val source = upstreamName
            val submittedAt = SystemClock.elapsedRealtime()
            return BufferedManagedOperation(
                executor = executor,
                stillValid = {
                    router.connectionProvider(router.id, module, connectionUuid, FlowType.MANAGED) == endpoint
                },
                cancelBackend = {
                    if (command is ManagedCommand.Wps) backend.cancelWps(endpoint)
                },
            ) { sink ->
                val backendStartedAt = SystemClock.elapsedRealtime()
                if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                    Log.d(
                        "WorldAuditPerfTest",
                            "flow.begin input=$connectionUuid source=$source endpoint=$endpoint " +
                            "command=${command.javaClass.simpleName} " +
                            "executorQueueMs=${backendStartedAt - submittedAt}",
                    )
                }
                try {
                    @Suppress("UNCHECKED_CAST")
                    when (command) {
                        ManagedCommand.Scan -> {
                            backend.execute(endpoint, ManagedRequest.Scan, sink)
                            refresh()
                            Unit
                        }
                        is ManagedCommand.Connect -> {
                            val result = backend.execute(
                                endpoint,
                                ManagedRequest.Connect(command.request),
                                sink,
                            ) as ManagedResult.Connection
                            refresh()
                            result
                        }
                        is ManagedCommand.Disconnect -> {
                            backend.execute(
                                endpoint,
                                ManagedRequest.Disconnect(command.connectionId),
                                sink,
                            )
                            refresh()
                            Unit
                        }
                        is ManagedCommand.Wps -> backend.execute(
                            endpoint,
                            ManagedRequest.Wps(command.request),
                            sink,
                        ) as ManagedResult.Wps
                    } as Result
                } finally {
                    if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                        Log.d(
                            "WorldAuditPerfTest",
                            "flow.end input=$connectionUuid source=$source endpoint=$endpoint " +
                            "command=${command.javaClass.simpleName} " +
                                "backendMs=${SystemClock.elapsedRealtime() - backendStartedAt} " +
                                "totalMs=${SystemClock.elapsedRealtime() - submittedAt}",
                        )
                    }
                }
            }
        }
    }

    private inner class MonitorProxy(
        private val module: Long,
        private val connectionUuid: String,
    ) : MonitorFlow {
        override fun open(): MonitorInput {
            val endpoint = router.connectionProvider(router.id, module, connectionUuid, FlowType.MONITOR)
            return MonitorInputImpl(module, connectionUuid, endpoint)
        }
    }

    private inner class MonitorInputImpl(
        private val module: Long,
        private val connectionUuid: String,
        private val endpoint: Long,
    ) : MonitorInput {
        private val closed = AtomicBoolean()
        private val mutablePackets = MutableSharedFlow<PcapRecord>()
        private val mutableState = MutableStateFlow(readMonitorState())
        private var subscription: AutoCloseable? = null
        override val state: StateFlow<MonitorState> = mutableState.asStateFlow()
        override val packets: Flow<PcapRecord> = mutablePackets.asSharedFlow()

        private fun ensureValid() {
            check(!closed.get()) { "MONITOR输入已关闭" }
            check(router.connectionProvider(router.id, module, connectionUuid, FlowType.MONITOR) == endpoint) {
                "MONITOR输入已变更"
            }
        }

        private fun readMonitorState(): MonitorState {
            val source = runCatching { monitorBackend(endpoint).state(endpoint) }.getOrNull()
                ?: return MonitorState(emptyList(), null)
            return MonitorState(source.channels, source.channel)
        }

        override suspend fun setReceiving(enabled: Boolean): FlowCommandResult = runCatching {
            ensureValid()
            val backend = monitorBackend(endpoint)
            if (enabled && subscription == null) {
                backend.initialize(endpoint)
                subscription = backend.subscribe(endpoint, object : MonitorFlowBackend.Sink {
                    override fun frame(header: ByteArray, bytes: ByteArray, offset: Int, length: Int) {
                        if (closed.get()) return
                        val record = PcapRecord(header.copyOf(), bytes.copyOfRange(offset, offset + length))
                        runBlocking { mutablePackets.emit(record) }
                    }
                })
            } else if (!enabled) {
                subscription?.close()
                subscription = null
            }
            mutableState.value = readMonitorState()
        }.fold(
            onSuccess = { FlowCommandResult(true, null) },
            onFailure = { FlowCommandResult(false, it.message ?: it.javaClass.simpleName) },
        )

        override suspend fun setChannel(value: MonitorChannelSetting): FlowCommandResult = runCatching {
            ensureValid()
            val backend = monitorBackend(endpoint)
            val applied = backend.setFrequency(
                endpoint,
                value.primaryMhz,
                value,
            )
            mutableState.value = MonitorState(
                backend.state(endpoint).channels,
                applied,
            )
        }.fold(
            onSuccess = { FlowCommandResult(true, null) },
            onFailure = { FlowCommandResult(false, it.message ?: it.javaClass.simpleName) },
        )

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { subscription?.close() }
            subscription = null
        }
    }

    override fun close() {
        synchronized(this) { managedFlows.clear() }
        executor.shutdownNow()
    }
}

private class BufferedManagedOperation<Result>(
    executor: java.util.concurrent.ExecutorService,
    private val stillValid: () -> Boolean,
    private val cancelBackend: () -> Unit,
    private val block: (ManagedEventSink) -> Result,
) : ManagedOperation<Result> {
    private val cancelled = AtomicBoolean()
    private val started = AtomicBoolean()
    private val finished = AtomicBoolean()
    private val channel = Channel<ManagedEvent>(Channel.UNLIMITED)
    private val completion = CompletableDeferred<Result>()
    private val future = AtomicReference<Future<*>?>()
    override val events: Flow<ManagedEvent> = channel.receiveAsFlow()

    init {
        val submitted = executor.submit {
            started.set(true)
            try {
                val result = block(object : ManagedEventSink {
                    override fun ensureRunning() {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) {
                            throw InterruptedException("操作已取消")
                        }
                        check(stillValid()) { "连接已变更" }
                    }

                    override fun userLog(text: String, time: Long) {
                        channel.trySend(ManagedEvent.Log(time, text))
                    }

                    override fun connectionState(value: ManagedConnectionState) {
                        channel.trySend(ManagedEvent.ConnectionProgress(value))
                    }

                    override fun wpsProgress(value: io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress) {
                        channel.trySend(ManagedEvent.WpsProgress(value))
                    }
                })
                if (cancelled.get()) finishCancelled() else finishSuccess(result)
            } catch (_: InterruptedException) {
                finishCancelled()
                Thread.interrupted()
            } catch (error: Throwable) {
                if (cancelled.get()) finishCancelled() else finishFailure(error)
            }
        }
        future.set(submitted)
        if (cancelled.get()) submitted.cancel(true)
    }

    override suspend fun await(): Result = completion.await()

    override fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        runCatching(cancelBackend)
        future.get()?.cancel(true)
        if (!started.get()) finishCancelled()
    }

    private fun finishSuccess(result: Result) {
        if (!finished.compareAndSet(false, true)) return
        channel.close()
        completion.complete(result)
    }

    private fun finishFailure(error: Throwable) {
        if (!finished.compareAndSet(false, true)) return
        channel.close()
        completion.completeExceptionally(error)
    }

    private fun finishCancelled() {
        if (!finished.compareAndSet(false, true)) return
        channel.close()
        completion.cancel(CancellationException("操作已取消"))
    }
}
