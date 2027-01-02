package io.github.bszapp.wifitoolbox.service

import android.os.SystemClock
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.FlowType
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.SharedFlow
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedEventSink
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedConnectionState
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedRequest
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedResult
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedState
import kotlinx.coroutines.Job
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow

internal val WorldFlow.protocolType: FlowType
    get() = when (this) {
        is InterfaceFlow -> FlowType.INTERFACE
        is AndroidControlFlow -> FlowType.ANDROID_CONTROL
        is ManagedFlow -> FlowType.MANAGED
        is MonitorFlow -> FlowType.MONITOR
        is ScanFlow -> FlowType.SCAN
        is NetworkFlow -> FlowType.NETWORK
        LogicFlow -> FlowType.LOGIC
    }

/** 此端只持有本输入源的定位操作。每次协议调用都重新取得当前供给。 */
internal class FlowChannel(
    val changes: SharedFlow<Unit>,
    val name: () -> String,
    val read: () -> WorldFlow,
    val receive: (WorldFlow) -> Unit,
)

private class PullState<T>(
    private val changes: SharedFlow<Unit>,
    private val read: () -> T,
) : StateFlow<T> {
    override val value: T get() = read()
    override val replayCache: List<T> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<T>): Nothing = changes.collect(
        object : FlowCollector<Unit> {
            override suspend fun emit(value: Unit) = collector.emit(read())
        },
    )
}

internal class WorldFlowAdapters(private val backends: WorldFlowBackends) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun observe(value: WorldFlow, notify: () -> Unit): Job? {
        if (value !is ManagedFlow && value !is ScanFlow) return null
        return scope.launch {
            val state = when (value) {
                is ManagedFlow -> value.state
                is ScanFlow -> value.state
                else -> return@launch
            }
            state.collect { notify() }
        }
    }

    fun interfaceFlow(channel: FlowChannel) = InterfaceFlow { (channel.read() as InterfaceFlow).interfaceName }

    fun scan(channel: FlowChannel): ScanFlow = object : ScanFlow {
        override val state = PullState(channel.changes) { (channel.read() as ScanFlow).state.value }
        override suspend fun scan() = (channel.read() as ScanFlow).scan()
    }

    fun managed(channel: FlowChannel): ManagedFlow = object : ManagedFlow {
        override val upstreamName get() = channel.name()
        override val state = PullState(channel.changes) {
            backends.current(channel.read() as ManagedFlow)
        }

        override fun <Result> execute(command: ManagedCommand<Result>): ManagedOperation<Result> {
            val provider = channel.read() as ManagedFlow
            val operation = provider.execute(command)
            return object : ManagedOperation<Result> {
                override val events = flow {
                    operation.events.collect { event ->
                        channel.receive(provider)
                        emit(event)
                    }
                }

                override suspend fun await(): Result {
                    check(channel.read() === provider) { "当前供给已变更" }
                    return operation.await()
                }

                override fun cancel() {
                    check(channel.read() === provider) { "当前供给已变更" }
                    operation.cancel()
                }
            }
        }
    }

    fun monitor(channel: FlowChannel): MonitorFlow = object : MonitorFlow {
        override fun open(): MonitorInput {
            val provider = channel.read() as MonitorFlow
            val subscription = provider.open()
            return object : MonitorInput {
                @Volatile private var detached = false
                override val unreadBytes get() = subscription.unreadBytes
                private fun current(): MonitorInput {
                    check(channel.read() === provider) { "当前供给已变更" }
                    return subscription
                }

                override val state = object : StateFlow<MonitorState> {
                    override val value get() = current().state.value
                    override val replayCache get() = listOf(value)
                    override suspend fun collect(collector: FlowCollector<MonitorState>): Nothing =
                        current().state.collect(object : FlowCollector<MonitorState> {
                            override suspend fun emit(value: MonitorState) {
                                channel.receive(provider)
                                collector.emit(current().state.value)
                            }
                        })
                }
                override val packets = flow {
                    // 固定截止位置后只消费已取得的本地文件，不再依赖当前路由。
                    subscription.packets.collect { record ->
                        if (!detached) channel.receive(provider)
                        emit(record)
                    }
                }
                // 停止的是open时取得的订阅。上游发生切换也必须让旧订阅固定结束位置。
                override suspend fun setReceiving(enabled: Boolean): FlowCommandResult {
                    detached = !enabled
                    return if (enabled) current().setReceiving(true) else subscription.setReceiving(false)
                }
                override suspend fun setChannel(value: MonitorChannelSetting) = current().setChannel(value)
                // 释放本次open取得的本地订阅，即使输入源已经失效也须释放原句柄。
                override fun close() = subscription.close()
            }
        }
    }

    override fun close() = scope.cancel()
}

/** 标准协议的提供端适配，只持有模块提供的后端。 */
internal class WorldFlowBackends : AutoCloseable {
    private val diagnosticScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val executor = Executors.newCachedThreadPool { task ->
        Thread(task, "world-flow-operation").apply { isDaemon = true }
    }

    fun managed(endpoint: Long, backend: ManagedFlowBackend): ManagedFlow = BackendManagedFlow(endpoint, backend)
    fun monitor(endpoint: Long, backend: MonitorFlowBackend): MonitorFlow = BackendMonitorFlow(endpoint, backend)

    fun refresh(provider: ManagedFlow) {
        require(provider is BackendManagedFlow) { "MANAGED流不属于当前后端适配器" }
        provider.refresh()
    }

    fun current(provider: ManagedFlow): ManagedState {
        if (provider is BackendManagedFlow) provider.refresh()
        return provider.state.value
    }

    private inner class BackendManagedFlow(
        private val endpoint: Long,
        private val backend: ManagedFlowBackend,
    ) : ManagedFlow {
        private val mutableState = MutableStateFlow(readState())
        override val state: StateFlow<ManagedState> = mutableState.asStateFlow()
        override val upstreamName: String = ""

        override fun <Result> execute(command: ManagedCommand<Result>): ManagedOperation<Result> {
            val submittedAt = SystemClock.elapsedRealtime()
            return BufferedManagedOperation(executor, { backend.accepts(endpoint) }, {
                if (command is ManagedCommand.Wps) backend.cancelWps(endpoint)
            }) { sink ->
                val backendStartedAt = SystemClock.elapsedRealtime()
                try {
                    @Suppress("UNCHECKED_CAST")
                    when (command) {
                        ManagedCommand.Scan -> backend.execute(endpoint, ManagedRequest.Scan, sink).let { Unit }
                        is ManagedCommand.Connect -> backend.execute(
                            endpoint, ManagedRequest.Connect(command.request), sink,
                        ) as ManagedResult.Connection
                        is ManagedCommand.Disconnect -> backend.execute(
                            endpoint, ManagedRequest.Disconnect(command.connectionId), sink,
                        ).let { Unit }
                        is ManagedCommand.Wps -> backend.execute(
                            endpoint, ManagedRequest.Wps(command.request), sink,
                        ) as ManagedResult.Wps
                    } as Result
                } finally {
                    refresh()
                    if (Log.isLoggable("WorldAuditPerfTest", Log.DEBUG)) {
                        Log.d("WorldAuditPerfTest", "flow.end endpoint=$endpoint " +
                            "command=${command.javaClass.simpleName} " +
                            "backendMs=${SystemClock.elapsedRealtime() - backendStartedAt} " +
                            "totalMs=${SystemClock.elapsedRealtime() - submittedAt}")
                    }
                }
            }
        }

        fun refresh() {
            mutableState.value = readState()
        }

        private fun readState(): ManagedState = runCatching { backend.state(endpoint) }.getOrNull()
            ?: ManagedState(false, false, emptyList(), null, false, false)
    }

    private inner class BackendMonitorFlow(
        private val endpoint: Long,
        private val backend: MonitorFlowBackend,
    ) : MonitorFlow {
        override fun open(): MonitorInput = object : MonitorInput {
            private val closed = AtomicBoolean()
            private val mutableState = MutableStateFlow(readState())
            @Volatile private var subscription: MonitorFlowBackend.Subscription? = null
            override val unreadBytes get() = subscription?.unreadBytes ?: 0L
            private val diagnostics = CaptureQueueDiagnostics(endpoint, diagnosticScope) { subscription?.unreadBytes ?: 0L }
            override val state: StateFlow<MonitorState> = mutableState.asStateFlow()
            override val packets: Flow<PcapRecord> = flow {
                val reader = checkNotNull(subscription) { "监听输入尚未开始接收" }
                try {
                    while (!closed.get()) {
                        val record = reader.read()
                        if (record == null) {
                            if (reader.finished) break
                            delay(16)
                            continue
                        }
                        // emit返回前不读下一条。落后时只有读取位置滞后，包体留在原文件中。
                        val bytes = record.header.size.toLong() + record.bytes.size
                        diagnostics.offering(bytes)
                        var delivered = false
                        try {
                            emit(record)
                            delivered = true
                        } finally {
                            diagnostics.completed(bytes, delivered)
                        }
                    }
                    diagnostics.sample("drained")
                } finally {
                    reader.close()
                }
            }

            override suspend fun setReceiving(enabled: Boolean): FlowCommandResult = runCatching {
                if (enabled) {
                    ensureValid()
                    if (subscription == null || subscription?.finished == true) {
                        backend.initialize(endpoint)
                        subscription = backend.subscribe(endpoint)
                        diagnostics.sample("start")
                    }
                } else {
                    try {
                        subscription?.stop()
                    } finally {
                        diagnostics.sample("stop")
                    }
                }
                mutableState.value = readState()
            }.fold({ FlowCommandResult(true, null) }, { FlowCommandResult(false, it.message) })

            override suspend fun setChannel(value: MonitorChannelSetting): FlowCommandResult = runCatching {
                ensureValid()
                val applied = backend.setFrequency(endpoint, value.primaryMhz, value)
                val current = backend.state(endpoint)
                mutableState.value = MonitorState(current.channels, applied, current.interfaceName)
            }.fold({ FlowCommandResult(true, null) }, { FlowCommandResult(false, it.message) })

            private fun ensureValid() {
                check(!closed.get()) { "MONITOR输入已关闭" }
                check(backend.accepts(endpoint)) { "MONITOR供给已撤销" }
            }

            private fun readState(): MonitorState = runCatching { backend.state(endpoint) }
                .getOrElse { MonitorState(emptyList(), null) }

            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                runCatching { subscription?.close() }
                subscription = null
                diagnostics.close()
            }
        }
    }

    override fun close() {
        diagnosticScope.cancel()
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
                        check(stillValid()) { "供给已撤销" }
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
