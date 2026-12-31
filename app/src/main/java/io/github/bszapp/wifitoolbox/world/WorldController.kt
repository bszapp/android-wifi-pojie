package io.github.bszapp.wifitoolbox.world

import io.github.bszapp.wifitoolbox.contract.settings.WorldLayout
import io.github.bszapp.wifitoolbox.contract.settings.WorldLayoutSetting
import io.github.bszapp.wifitoolbox.contract.world.WorldCorePlacement
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class WorldController(
    private val scope: CoroutineScope,
    private val savedLayout: WorldLayoutSetting,
    private val reportError: (String, String, Throwable, String?) -> Unit,
) : IWorldController {
    private val edits = Mutex()
    private val state = MutableStateFlow<WorldSnapshot?>(null)
    override val snapshot = state.asStateFlow()
    private val moduleChangeEvents = MutableSharedFlow<WorldModuleChange>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val moduleChanges = moduleChangeEvents
    @Volatile private var service: IMainService? = null
    private var subscription: Job? = null
    private val changes = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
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
        // 首次读取也走同一个订阅。读取过程中保留一次待刷新通知，不中断已经开始的快照传输。
        changes.tryEmit(Unit)
        subscription = scope.launch(Dispatchers.IO) {
            changes.collect {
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

    private fun submit(remote: IMainService, patch: WorldPatch): WorldPatchResult =
        PagedDataTransport.encode(patch).use { encoded ->
            remote.patchWorld(encoded).use { PagedDataTransport.decode(it, WorldPatchResult::class.java) }
        }

    override suspend fun patch(patch: WorldPatch): WorldPatchResult {
        val remote = requireNotNull(service) { "服务尚未连接" }
        return withContext(Dispatchers.IO) {
            edits.withLock {
                check(service === remote && state.value != null) { "地图尚未就绪" }
                val result = submit(remote, patch)
                // 服务已提交就立即记录。即使此时离开编辑器，也不等下一次世界通知。
                if (patch.paused == null || patch != WorldPatch(paused = patch.paused)) {
                    savedLayout.set(WorldLayout.capture(result.snapshot))
                }
                accept(remote, result.snapshot)
                result
            }
        }
    }

    private suspend fun refresh(remote: IMainService) = withContext(Dispatchers.IO) {
        if (service !== remote) return@withContext
        val known = state.value
        if (known != null) {
            remote.getWorldSnapshot(known.revision)?.let {
                val updated = WorldTransport.readGraph(it)
                edits.withLock {
                    val current = state.value ?: return@withLock
                    if (service !== remote || updated.revision <= current.revision) return@withLock
                    if (updated.modules.any { m ->
                        val router = m.configuration as? io.github.bszapp.wifitoolbox.contract.world.HotspotConfig
                        router != null && current.modules.find { old -> old.id == m.id }?.configuration != router
                    }) savedLayout.set(WorldLayout.capture(updated))
                    accept(remote, updated)
                }
            }
            return@withContext
        }
        // 首帧和编辑串行。只给初始空地图放置一次，重连已有服务时沿用它的世界。
        edits.withLock {
            if (service !== remote || state.value != null) return@withLock
            val initial = remote.getWorldSnapshot(-1L)?.let(WorldTransport::readGraph) ?: return@withLock
            val empty = !initial.canUndo && !initial.canRedo && initial.modules.isEmpty() && initial.belts.isEmpty() && initial.pipes.isEmpty() && initial.coreSources.isEmpty() &&
                initial.corePlacement == WorldCorePlacement(0, 0, 0)
            val layout = WorldLayout.capture(initial)
            if (!empty) {
                savedLayout.set(layout)
                accept(remote, initial)
                return@withLock
            }
            val saved = savedLayout.layoutForRestore()
            if (saved == layout) {
                accept(remote, initial)
                return@withLock
            }
            try {
                accept(remote, submit(remote, saved.placement()).snapshot)
            } catch (error: Exception) {
                reportError("App.World", "恢复路由地图", error, null)
                accept(remote, initial)
            }
        }
    }

    private fun accept(remote: IMainService, updated: WorldSnapshot) {
        state.update { previous ->
            if (service === remote && (previous == null || updated.revision > previous.revision)) updated else previous
        }
    }

    override suspend fun action(moduleId: Long, action: WorldAction, argument: String, value: String) {
        val remote = requireNotNull(service) { "服务尚未连接" }
        withContext(Dispatchers.IO) { remote.worldAction(moduleId, worldActionIndex(action), argument, value) }
        refresh(remote)
    }

}
