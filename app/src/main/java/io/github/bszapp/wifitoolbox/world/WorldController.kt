package io.github.bszapp.wifitoolbox.world

import io.github.bszapp.wifitoolbox.contract.world.WorldTransport
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldScan
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.WorldRecipe
import io.github.bszapp.wifitoolbox.contract.world.modules.worldModuleKindIndex
import io.github.bszapp.wifitoolbox.contract.world.modules.worldActionIndex
import io.github.bszapp.wifitoolbox.service.IMainService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class WorldController(
    private val scope: CoroutineScope,
    private val context: android.content.Context,
    private val reportError: (Throwable) -> Unit,
) : IWorldController {
    private val state = MutableStateFlow<WorldSnapshot?>(null)
    override val snapshot = state.asStateFlow()
    @Volatile private var service: IMainService? = null
    private var subscription: Job? = null

    override suspend fun transact(
        worldId: String,
        moduleId: Long,
        request: android.os.Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor = withContext(Dispatchers.IO) {
        requireNotNull(service) { "服务尚未连接" }
            .transactModule(worldId, moduleId, request, attachment)
    }

    fun connect(remote: IMainService) {
        disconnect()
        service = remote
        subscription = scope.launch {
            var lastError: String? = null
            while (isActive) {
                try {
                    refresh(remote)
                    lastError = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val message = error.message ?: error.javaClass.name
                    if (message != lastError) {
                        reportError(error)
                        lastError = message
                    }
                }
                delay(650)
            }
        }
    }

    fun disconnect() {
        service = null
        subscription?.cancel()
        subscription = null
        state.value = null
    }

    override suspend fun add(worldId: String, kind: ModuleKind, x: Int, y: Int) =
        edit(worldId, 0, first = x.toLong(), firstPort = worldModuleKindIndex(kind), second = y.toLong())
    override suspend fun remove(worldId: String, id: Long) = edit(worldId, 1, first = id)
    override suspend fun wire(worldId: String, from: WorldPort, to: WorldPort) =
        edit(worldId, 2, from.moduleId, from.index, to.moduleId, to.index)
    override suspend fun unwire(worldId: String, id: Long) = edit(worldId, 3, first = id)
    override suspend fun move(worldId: String, id: Long, x: Int, y: Int) =
        edit(worldId, 4, first = id, firstPort = x, secondPort = y)

    private suspend fun edit(
        worldId: String, operation: Int, first: Long = 0L, firstPort: Int = 0, second: Long = 0L, secondPort: Int = 0,
    ) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        withContext(Dispatchers.IO) {
            remote.editWorld(worldId, operation, first, firstPort, second, secondPort)
        }
        refresh(remote)
    }

    private suspend fun refresh(remote: IMainService) {
        val known = state.value
        val updated = withContext(Dispatchers.IO) {
            remote.getWorldSnapshot(known?.worldId.orEmpty(), known?.revision ?: -1L)?.let(WorldTransport::readGraph)
        } ?: return
        if (service !== remote) return
        val previous = state.value
        if (previous?.worldId != updated.worldId || updated.revision > previous.revision) {
            state.value = updated
        }
    }

    override suspend fun action(worldId: String, moduleId: Long, action: WorldAction, argument: String, value: String) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        withContext(Dispatchers.IO) { remote.worldAction(worldId, moduleId, worldActionIndex(action), argument, value) }
        refresh(remote)
    }

}
