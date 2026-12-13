package io.github.bszapp.wifitoolbox.service.world.modules.scanner

import io.github.bszapp.wifitoolbox.service.*

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerInputPort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking

/** 扫描控制器只凭自己的MANAGED连接UUID工作，并发布标准SCAN流。 */
internal class WorldScanControllers(
    private val flows: WorldModuleFlows,
) {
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
            this@WorldScanControllers.state.value = readState()
            return if (failures.isEmpty()) FlowCommandResult(true, null)
            else FlowCommandResult(false, failures.joinToString("\n"))
        }
    }

    fun refresh() {
        runCatching { readState() }.onSuccess { state.value = it }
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
