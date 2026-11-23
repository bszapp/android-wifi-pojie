package io.github.bszapp.wifitoolbox.service

import io.github.bszapp.wifitoolbox.contract.world.WorldScan

/** 扫描控制器只观察自身接入的MANAGED输入线，并将汇总结果经SCAN输出提供给下游。 */
internal class WorldScanControllers(
    private val router: WorldRouter,
    private val managed: WorldManagedConnections,
) {
    fun scan(world: String, scanner: Long) {
        val inputs = router.scannerInputs(world, scanner)
        check(inputs.isNotEmpty()) { "扫描控制器没有MANAGED输入" }
        var failure: Throwable? = null
        inputs.forEach { input ->
            try {
                managed.scan(input.route)
            } catch (error: Throwable) {
                failure?.addSuppressed(error) ?: run { failure = error }
            }
        }
        failure?.let { throw it }
    }

    fun scanFromConsumer(world: String, module: Long) {
        val inputs = router.scanInputs(world, module)
        check(inputs.isNotEmpty()) { "模块的SCAN输入为空" }
        inputs.forEach { scan(world, it.scanner) }
    }

    fun state(world: String, scanner: Long): WorldScan {
        val states = router.scannerInputs(world, scanner).mapNotNull { managed.state(it.route) }
        return WorldScan(
            results = states.flatMap { it.results }
                .groupBy { it.bssid to it.frequency }.values.map { rows -> rows.maxBy { it.level } },
            scanning = states.any { it.scanning },
            connectedName = null,
            connectedId = null,
        )
    }

    fun stateForConsumer(world: String, module: Long): WorldScan {
        val states = router.scanInputs(world, module).map { state(world, it.scanner) }
        return WorldScan(
            results = states.flatMap { it.results }
                .groupBy { it.bssid to it.frequency }.values.map { rows -> rows.maxBy { it.level } },
            scanning = states.any { it.scanning },
            connectedName = null,
            connectedId = null,
        )
    }
}
