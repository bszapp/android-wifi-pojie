package io.github.bszapp.wifitoolbox.world

import io.github.bszapp.wifitoolbox.contract.world.WorldTransport
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.ModuleKind
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldPort
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.WorldEdit
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.modules.worldActionIndex
import io.github.bszapp.wifitoolbox.service.IMainService
import io.github.bszapp.wifitoolbox.service.IMainServiceCallback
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
    private val reportError: (String, String, Throwable, String?) -> Unit,
) : IWorldController {
    private val state = MutableStateFlow<WorldSnapshot?>(null)
    override val snapshot = state.asStateFlow()
    @Volatile private var service: IMainService? = null
    private var subscription: Job? = null
    private val callback = object : IMainServiceCallback.Stub() {
        override fun onServiceError(source: String, operation: String, message: String, details: String) {
            reportError(source, operation, IllegalStateException(message), details)
        }
    }

    override suspend fun transact(
        moduleId: Long,
        request: android.os.Parcelable,
        attachment: ParcelFileDescriptor?,
    ): ParcelFileDescriptor = withContext(Dispatchers.IO) {
        requireNotNull(service) { "服务尚未连接" }
            .transactModule(moduleId, request, attachment)
    }

    fun connect(remote: IMainService) {
        disconnect()
        service = remote
        remote.registerCallback(callback)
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
                        reportError("App.World", "读取路由世界", error, null)
                        lastError = message
                    }
                }
                delay(650)
            }
        }
    }

    fun disconnect() {
        service?.let { remote -> runCatching { remote.unregisterCallback(callback) } }
        service = null
        subscription?.cancel()
        subscription = null
        state.value = null
    }

    override suspend fun add(kind: ModuleKind, x: Int, y: Int) = edit(WorldEdit.AddModule(kind, x, y))
    override suspend fun remove(id: Long) = edit(WorldEdit.RemoveModule(id))
    override suspend fun connect(ports: List<WorldPort>) = edit(WorldEdit.Connect(ports))
    override suspend fun disconnect(connectionId: String) = edit(WorldEdit.Disconnect(connectionId))
    override suspend fun move(id: Long, x: Int, y: Int) = edit(WorldEdit.MoveModule(id, x, y))

    override suspend fun edit(edit: WorldEdit) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        withContext(Dispatchers.IO) {
            PagedDataTransport.encode(edit).use(remote::editWorld)
        }
        refresh(remote)
    }

    private suspend fun refresh(remote: IMainService) {
        val known = state.value
        val updated = withContext(Dispatchers.IO) {
            remote.getWorldSnapshot(known?.revision ?: -1L)?.let(WorldTransport::readGraph)
        } ?: return
        if (service !== remote) return
        val previous = state.value
        if (previous == null || updated.revision > previous.revision) {
            state.value = updated
        }
    }

    override suspend fun action(moduleId: Long, action: WorldAction, argument: String, value: String) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        withContext(Dispatchers.IO) { remote.worldAction(moduleId, worldActionIndex(action), argument, value) }
        refresh(remote)
    }

}
