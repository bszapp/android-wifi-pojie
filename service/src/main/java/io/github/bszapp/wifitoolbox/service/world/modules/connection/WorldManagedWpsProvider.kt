package io.github.bszapp.wifitoolbox.service.world.modules.connection

import io.github.bszapp.wifitoolbox.service.WorldModuleFlows
import io.github.bszapp.wifitoolbox.service.ManagedCommand
import io.github.bszapp.wifitoolbox.service.ManagedEvent
import io.github.bszapp.wifitoolbox.service.ManagedOperation
import io.github.bszapp.wifitoolbox.service.awaitEvents
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedResult
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedWpsMode
import io.github.bszapp.wifitoolbox.service.world.flow.managed.ManagedWpsRequest
import io.github.bszapp.wifitoolbox.contract.world.flow.WpsHandshakeProgress
import io.github.bszapp.wifitoolbox.contract.world.modules.connection.ConnectionInputPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/** WPS任务只通过标准ManagedFlow启动和取消单次操作。 */
internal class WorldManagedWpsProvider(
    private val flows: WorldModuleFlows,
) : WorldWpsProvider {
    override fun supports(module: Long, connectionUuid: String): Boolean = runCatching {
        flows.managedFlow(ConnectionInputPort.id, connectionUuid).state.value.supportsWps
    }.getOrDefault(false)

    override fun supportsLocalMac(module: Long, connectionUuid: String): Boolean = runCatching {
        flows.managedFlow(ConnectionInputPort.id, connectionUuid).state.value.supportsLocalMac
    }.getOrDefault(false)

    override fun open(
        module: Long,
        connectionUuid: String,
        sink: WorldWpsSink,
        onProgress: (WpsHandshakeProgress) -> Unit,
    ): WorldWpsSession = object : WorldWpsSession {
        @Volatile private var operation: ManagedOperation<ManagedResult.Wps>? = null

        override fun start() = Unit

        override fun run(request: WorldWpsRequest, restartRequested: () -> Boolean): WorldWpsResult {
            sink.ensureRunning()
            val current = flows.managedFlow(ConnectionInputPort.id, connectionUuid).execute(
                ManagedCommand.Wps(ManagedWpsRequest(
                    mode = if (request.mode == WorldWpsMode.PIN) ManagedWpsMode.PIN else ManagedWpsMode.PBC,
                    targetMac = request.targetMac,
                    pin = request.pin,
                    localMac = request.localMac,
                    completeProtocol = request.completeProtocol,
                    excludeMacs = request.excludeMacs,
                )),
            )
            operation = current
            val result = try {
                runBlocking {
                    current.awaitEvents { event ->
                        sink.ensureRunning()
                        if (restartRequested()) {
                            current.cancel()
                            throw WpsSettingsChangedException()
                        }
                        when (event) {
                            is ManagedEvent.Log -> sink.log(event.text)
                            is ManagedEvent.WpsProgress -> onProgress(event.value)
                            is ManagedEvent.ConnectionProgress -> Unit
                        }
                    }
                }
            } catch (_: CancellationException) {
                if (restartRequested()) throw WpsSettingsChangedException()
                throw InterruptedException("WPS操作已取消")
            } finally {
                operation = null
            }
            return WorldWpsResult(
                result.network,
                result.success,
                result.firstHalfValid,
                result.maxMMessage,
                result.failure?.let { WorldWpsFailure(it.code, it.detail, it.maxMMessage) },
                result.handshake,
                result.status,
                result.timedOut,
            )
        }

        override fun cancel(): Boolean {
            val current = operation ?: return false
            current.cancel()
            return true
        }

        override fun close() = Unit
    }
}
