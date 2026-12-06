package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.task.TaskProgress
import io.github.bszapp.wifitoolbox.contract.task.TaskRequestPayload
import io.github.bszapp.wifitoolbox.contract.task.TaskStartRequest
import kotlinx.parcelize.Parcelize

@Parcelize
data class UsbMonitorTaskProgress(
    val usbConnected: Boolean,
    val clientConnected: Boolean,
    val capturing: Boolean,
) : TaskProgress()

@Parcelize
data object UsbMonitorTaskPayload : TaskRequestPayload()

fun TaskStartRequest.Companion.usbMonitor() = TaskStartRequest(UsbMonitorTaskPayload)
