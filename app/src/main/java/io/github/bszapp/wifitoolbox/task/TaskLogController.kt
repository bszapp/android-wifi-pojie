package io.github.bszapp.wifitoolbox.task

import android.os.DeadObjectException
import android.util.Log
import io.github.bszapp.wifitoolbox.contract.task.ITaskLogController
import io.github.bszapp.wifitoolbox.contract.task.TaskLogBatch
import io.github.bszapp.wifitoolbox.contract.task.TaskLogControllerState
import io.github.bszapp.wifitoolbox.contract.task.TaskLogState
import io.github.bszapp.wifitoolbox.contract.task.TaskLogTransport
import io.github.bszapp.wifitoolbox.service.IMainService
import io.github.bszapp.wifitoolbox.service.ITaskLogCallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.min

class TaskLogController(
    private val scope: CoroutineScope,
) : ITaskLogController {
    private val connectionLock = Any()
    private val _state = MutableStateFlow(TaskLogControllerState())
    override val state: StateFlow<TaskLogControllerState> = _state.asStateFlow()
    private var activeBinding: Binding? = null

    fun connect(service: IMainService) {
        lateinit var binding: Binding
        val callback = object : ITaskLogCallback.Stub() {
            override fun onTaskLogRangeChanged(
                generation: Long,
                oldestAvailableId: Long,
                latestId: Long,
                lineCount: Int,
            ) {
                if (isCurrent(binding)) binding.signal.trySend(Unit)
            }
        }
        binding = Binding(service, callback)
        val previous = synchronized(connectionLock) {
            activeBinding.also { activeBinding = binding }
        }
        release(previous)
        _state.value = TaskLogControllerState()
        binding.job = scope.launch(Dispatchers.IO) {
            try {
                synchronized(binding.registrationLock) {
                    if (!isCurrent(binding)) return@launch
                    service.registerTaskLogCallback(callback)
                    binding.registered = true
                }
                sync(binding)
                while (isActive && isCurrent(binding)) {
                    binding.signal.receive()
                    sync(binding)
                }
            } catch (error: Throwable) {
                if (isActive && isCurrent(binding) && error !is DeadObjectException) {
                    Log.w(TAG, "同步任务日志失败：${error.message}", error)
                }
            }
        }
    }

    fun disconnect() {
        val previous = synchronized(connectionLock) {
            activeBinding.also { activeBinding = null }
        }
        release(previous)
        _state.value = TaskLogControllerState()
    }

    override fun clearLogs() {
        val binding = synchronized(connectionLock) { activeBinding } ?: return
        scope.launch(Dispatchers.IO) {
            if (isCurrent(binding)) runCatching { binding.service.clearTaskLogs() }
        }
    }

    private fun sync(binding: Binding) {
        if (!isCurrent(binding)) return
        var range = readRange(binding.service)
        val local = ArrayList(_state.value.globalLogs.entries.filter {
            it.globalLineId in range.oldestAvailableId..range.latestId
        })
        if (local.isNotEmpty() && local.first().globalLineId != range.oldestAvailableId) local.clear()
        var from = local.lastOrNull()?.globalLineId?.plus(1L) ?: range.oldestAvailableId
        while (isCurrent(binding) && from <= range.latestId) {
            val batch = TaskLogTransport.decode(
                binding.service.getTaskLogs(from, min(from + FETCH_SIZE - 1L, range.latestId)),
            )
            range = batch.toRange()
            if (local.firstOrNull()?.globalLineId?.let { it < range.oldestAvailableId } == true) {
                local.clear()
            }
            val fetched = batch.entries.filter { it.globalLineId >= range.oldestAvailableId }
            if (fetched.isEmpty()) break
            val expected = local.lastOrNull()?.globalLineId?.plus(1L) ?: range.oldestAvailableId
            if (fetched.first().globalLineId != expected) {
                local.clear()
                from = range.oldestAvailableId
                continue
            }
            local.addAll(fetched)
            from = fetched.last().globalLineId + 1L
        }
        if (isCurrent(binding)) {
            _state.value = TaskLogControllerState(TaskLogState(
                scopeTaskId = 0L,
                generation = range.generation,
                oldestAvailableId = range.oldestAvailableId,
                latestId = range.latestId,
                lineCount = range.lineCount,
                entries = local,
            ))
        }
    }

    private fun readRange(service: IMainService): Range {
        val values = service.getTaskLogRange()
        require(values.size == 4) { "任务日志范围字段数非法：${values.size}" }
        return Range(values[0], values[1], values[2], values[3].toInt())
    }

    private fun TaskLogBatch.toRange() = Range(
        generation, oldestAvailableId, latestId, lineCount,
    )

    private fun isCurrent(binding: Binding): Boolean = synchronized(connectionLock) {
        activeBinding === binding && binding.service.asBinder().isBinderAlive
    }

    private fun release(binding: Binding?) {
        if (binding == null) return
        binding.signal.close()
        binding.job?.cancel()
        scope.launch(Dispatchers.IO) {
            synchronized(binding.registrationLock) {
                if (binding.registered && binding.service.asBinder().isBinderAlive) {
                    runCatching { binding.service.unregisterTaskLogCallback(binding.callback) }
                }
                binding.registered = false
            }
        }
    }

    private class Binding(
        val service: IMainService,
        val callback: ITaskLogCallback,
        val signal: Channel<Unit> = Channel(Channel.CONFLATED),
        val registrationLock: Any = Any(),
        @Volatile var registered: Boolean = false,
        @Volatile var job: Job? = null,
    )

    private data class Range(
        val generation: Long,
        val oldestAvailableId: Long,
        val latestId: Long,
        val lineCount: Int,
    )

    private companion object {
        const val TAG = "TaskLogController"
        const val FETCH_SIZE = 500L
    }
}
