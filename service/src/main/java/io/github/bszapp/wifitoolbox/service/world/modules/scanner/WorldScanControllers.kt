package io.github.bszapp.wifitoolbox.service.world.modules.scanner

import io.github.bszapp.wifitoolbox.service.*

import io.github.bszapp.wifitoolbox.contract.world.FlowType
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking

/** 扫描控制器只凭自己的MANAGED连接UUID工作，并发布标准SCAN流。 */
internal class WorldScanControllers(
    private val router: WorldRouter,
    private val flows: WorldFlowManager,
) {
    private val states = mutableMapOf<Long, MutableStateFlow<ScanState>>()

    @Synchronized
    fun flow(scanner: Long): ScanFlow {
        val state = states.getOrPut(scanner) { MutableStateFlow(readState(scanner)) }
        return object : ScanFlow {
            override val state: StateFlow<ScanState> = state.asStateFlow()

            override suspend fun scan(): FlowCommandResult {
                val inputs = flows.inputUuids(router.id, scanner, FlowType.MANAGED)
                if (inputs.isEmpty()) return FlowCommandResult(false, "扫描控制器没有MANAGED输入")
                val failures = mutableListOf<String>()
                for ((index, connectionUuid) in inputs.withIndex()) {
                    try {
                        flows.managedFlow(router.id, scanner, connectionUuid)
                            .execute(ManagedCommand.Scan)
                            .await()
                    } catch (error: Throwable) {
                        failures += "MANAGED输入${index + 1}:${error.message ?: error.javaClass.simpleName}"
                    }
                }
                state.value = readState(scanner)
                return if (failures.isEmpty()) FlowCommandResult(true, null)
                else FlowCommandResult(false, failures.joinToString("\n"))
            }
        }
    }

    fun refresh() {
        val scanners = router.moduleIds(io.github.bszapp.wifitoolbox.contract.world.modules.scanner.ScannerKind).toSet()
        synchronized(this) {
            states.keys.retainAll(scanners)
            states.forEach { (scanner, state) ->
                runCatching { readState(scanner) }.onSuccess { state.value = it }
            }
        }
    }

    fun scan(world: String, scanner: Long): FlowCommandResult = runBlocking { flow(scanner).scan() }

    fun state(world: String, scanner: Long): WorldScan = flow(scanner).state.value.toWorldScan()

    private fun readState(scanner: Long): ScanState {
        val states = flows.inputUuids(router.id, scanner, FlowType.MANAGED).map { connectionUuid ->
            flows.managedFlow(router.id, scanner, connectionUuid).state.value
        }
        return ScanState(
            scanning = states.any { it.scanning },
            results = states.flatMap { it.scanResults }
                .groupBy { it.bssid to it.frequency }
                .values
                .map { rows -> rows.maxBy { it.level } },
        )
    }

    private fun ScanState.toWorldScan() = WorldScan(
        results = results,
        scanning = scanning,
    )
}
