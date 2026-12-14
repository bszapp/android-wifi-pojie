package io.github.bszapp.wifitoolbox.service.world.modules.scanner

import io.github.bszapp.wifitoolbox.service.*

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerInputPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** 仅使用本输入口交付的托管来源，向下游提供合并后的扫描状态。 */
internal class WorldScanControllers(
    private val flows: WorldModuleFlows,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val subscriptions = mutableMapOf<String, Job>()
    private val state = MutableStateFlow(readState())

    fun flow(): ScanFlow = object : ScanFlow {
        override val state: StateFlow<ScanState> = this@WorldScanControllers.state.asStateFlow()

        override suspend fun scan(): FlowCommandResult {
            val inputs = managedInputs()
            if (inputs.isEmpty()) return FlowCommandResult(false, "扫描控制器没有MANAGED输入")
            val failures = mutableListOf<String>()
            for ((index, input) in inputs.withIndex()) {
                try {
                    flows.managedFlow(ScannerInputPort.id, input.id)
                        .execute(ManagedCommand.Scan)
                        .await()
                } catch (error: Throwable) {
                    failures += "MANAGED输入${index + 1}:${error.message ?: error.javaClass.simpleName}"
                }
            }
            updateState()
            return if (failures.isEmpty()) FlowCommandResult(true, null)
            else FlowCommandResult(false, failures.joinToString("\n"))
        }
    }

    fun refresh(inputs: List<WorldInputSource>) {
        val ids = inputs.filter { it.type == FlowType.MANAGED }.mapTo(mutableSetOf()) { it.id }
        for (id in subscriptions.keys - ids) subscriptions.remove(id)?.cancel()
        for (id in ids) {
            if (subscriptions[id]?.isActive == true) continue
            subscriptions[id] = scope.launch {
                try {
                    flows.managedFlow(ScannerInputPort.id, id).state.collect { updateState() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IllegalStateException) {
                    // 供给可能已在下一轮输入交付前撤回。
                    updateState()
                }
            }
        }
        updateState()
    }

    @Synchronized
    private fun updateState() {
        runCatching { readState() }.onSuccess { state.value = it }
    }

    override fun close() {
        scope.cancel()
        subscriptions.clear()
    }

    fun scan(): FlowCommandResult = runBlocking { flow().scan() }

    fun state(): WorldScan = flow().state.value.toWorldScan()

    private fun readState(): ScanState {
        val states = managedInputs().mapNotNull { input ->
            runCatching {
                flows.managedFlow(ScannerInputPort.id, input.id).state.value
            }.getOrNull()
        }
        return ScanState(
            scanning = states.any { it.scanning },
            results = states.flatMap { it.scanResults }
                .groupBy { it.bssid to it.frequency }
                .values
                .map { rows -> rows.maxBy { it.level } },
        )
    }

    private fun managedInputs() = flows.inputs(ScannerInputPort.id)
        .filter { it.type == FlowType.MANAGED }

    private fun ScanState.toWorldScan() = WorldScan(
        results = results,
        scanning = scanning,
    )
}
