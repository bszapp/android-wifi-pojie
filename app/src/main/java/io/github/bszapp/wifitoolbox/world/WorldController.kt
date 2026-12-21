package io.github.bszapp.wifitoolbox.world

import android.util.Log
import io.github.bszapp.wifitoolbox.contract.world.WorldTransport
import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.WorldAction
import io.github.bszapp.wifitoolbox.contract.world.WorldPatch
import io.github.bszapp.wifitoolbox.contract.world.WorldPatchResult
import io.github.bszapp.wifitoolbox.contract.world.WorldSnapshot
import io.github.bszapp.wifitoolbox.contract.world.WorldModuleChange
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.modules.worldActionIndex
import io.github.bszapp.wifitoolbox.service.IMainService
import io.github.bszapp.wifitoolbox.service.IMainServiceCallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class WorldController(
    private val scope: CoroutineScope,
    private val context: android.content.Context,
    private val reportError: (String, String, Throwable, String?) -> Unit,
) : IWorldController {
    private val state = MutableStateFlow<WorldSnapshot?>(null)
    override val snapshot = state.asStateFlow()
    private val moduleChangeEvents = MutableSharedFlow<WorldModuleChange>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val moduleChanges = moduleChangeEvents
    @Volatile private var service: IMainService? = null
    private var subscription: Job? = null
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val callback = object : IMainServiceCallback.Stub() {
        override fun onServiceError(source: String, operation: String, message: String, details: String) {
            reportError(source, operation, IllegalStateException(message), details)
        }

        override fun onWorldChanged() {
            changes.tryEmit(Unit)
        }

        override fun onWorldModuleChanged(module: Long, revision: Long) {
            moduleChangeEvents.tryEmit(WorldModuleChange(module, revision))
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
            try {
                refresh(remote)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                reportError("App.World", "读取路由世界", error, null)
            }
            changes.collectLatest {
                try {
                    refresh(remote)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reportError("App.World", "读取路由世界", error, null)
                }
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

    override suspend fun patch(patch: WorldPatch): WorldPatchResult {
        val remote = requireNotNull(service) { "服务尚未连接" }
        Log.i("WorldController", "开始提交世界补丁 新增模块=${patch.addModules.size} " +
            "移除模块=${patch.removeModules.size} 新增传送带=${patch.addBelts.size} 核心出口=${patch.coreSources.size}")
        val result = withContext(Dispatchers.IO) {
            PagedDataTransport.encode(patch).use { encoded ->
                Log.i("WorldController", "世界补丁编码完成，调用服务")
                remote.patchWorld(encoded).use {
                    Log.i("WorldController", "服务返回世界补丁结果，开始解码")
                    PagedDataTransport.decode(it, WorldPatchResult::class.java)
                }
            }
        }
        Log.i("WorldController", "世界补丁解码完成 修订=${result.snapshot.revision}")
        if (service === remote) state.value = result.snapshot
        return result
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
