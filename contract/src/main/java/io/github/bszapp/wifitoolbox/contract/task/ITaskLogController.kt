package io.github.bszapp.wifitoolbox.contract.task

import kotlinx.coroutines.flow.StateFlow

interface ITaskLogController {
    val state: StateFlow<TaskLogControllerState>
    fun clearLogs()
}
