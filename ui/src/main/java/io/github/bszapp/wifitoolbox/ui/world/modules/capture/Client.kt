package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.content.Context
import android.net.Uri
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.WorldTransport
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskList
import io.github.bszapp.wifitoolbox.contract.world.WorldTaskState
import io.github.bszapp.wifitoolbox.contract.wifilist.*
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import io.github.bszapp.wifitoolbox.ui.world.ModuleTaskSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class CaptureClient(
    private val controller: IWorldController,
    private val world: String,
    private val module: Long,
    private val context: Context,
) : ModuleTaskSource {
    private val mirror = CaptureMirror()
    private val repository = CaptureRepositories.get(context, controller)

    override suspend fun tasks(): WorldTaskList = PagedDataTransport.decode(
        controller.transact(world, module, CaptureReadTasks()),
        WorldTaskList::class.java,
    )

    override suspend fun task(taskId: Long): WorldTaskState = PagedDataTransport.decode(
        controller.transact(world, module, CaptureReadTask(taskId)),
        WorldTaskState::class.java,
    )

    override suspend fun stop(taskId: Long) {
        controller.transact(world, module, CaptureStopTask(taskId)).close()
    }

    suspend fun state(): WorldCaptureState {
        val state = PagedDataTransport.decode(
            controller.transact(world, module, CaptureReadState()),
            WorldCaptureState::class.java,
        )
        if (state.communicationSession == 0L) return state
        var page: MonitorChangesPage
        var target = -1L
        do {
            page = PagedDataTransport.decode(
                controller.transact(
                    world,
                    module,
                    CaptureReadChanges(mirror.session, mirror.revision),
                ),
                MonitorChangesPage::class.java,
            )
            if (target < 0L || page.header.sessionGeneration != mirror.session) {
                target = page.header.revision
            }
            mirror.apply(page)
        } while (mirror.revision < target)
        val statistics = mirror.snapshot(page.header)
        return state.copy(
            accessPoints = statistics.accessPoints,
            disconnections = statistics.disconnections,
        )
    }

    suspend fun nonHandshakeBytes(): Long = PagedDataTransport.decode(
        controller.transact(world, module, CaptureReadNonHandshakeBytes()),
        CaptureLong::class.java,
    ).value

    suspend fun savedNetworks() = PagedDataTransport.decode(
        controller.transact(world, module, CaptureReadSavedNetworks()),
        SavedWifiList::class.java,
    ).networks

    suspend fun window(
        query: MonitorCommunicationQuery,
        first: Int,
        last: Int,
    ): MonitorCommunicationWindow = repository.window(world, module, query, first, last)

    suspend fun prepareDetail(
        session: Long,
        record: MonitorCommunicationRecord,
        progress: (Long, Long) -> Unit,
    ): String = repository.prepare(world, module, session, record, progress)

    suspend fun refreshDetail(token: String): Boolean = repository.refresh(token)

    suspend fun readDetail(
        token: String,
        cursor: Long,
        channel: MonitorCommunicationChannel,
    ): MonitorCommunicationDetailPage = repository.read(token, cursor, channel)

    suspend fun saveDetail(token: String, channel: MonitorCommunicationChannel, destination: Uri) {
        repository.save(token, channel, destination)
    }

    fun releaseDetail(token: String) {
        repository.release(token)
    }

    suspend fun export(destination: Uri) = withContext(Dispatchers.IO) {
        WorldTransport.copyPcap(controller.transact(world, module, CaptureExport())) {
            requireNotNull(context.contentResolver.openOutputStream(destination, "wt")) {
                "无法打开保存位置"
            }
        }
    }

    suspend fun exportSelection(
        bssid: String,
        device: String,
        handshake: String,
        disconnection: String,
        subtypes: List<String>,
        destination: Uri,
    ) = withContext(Dispatchers.IO) {
        val handle = controller.transact(
            world,
            module,
            CaptureExportRecord(bssid, device, handshake, disconnection, subtypes),
        )
        WorldTransport.copyPcap(handle) {
            requireNotNull(context.contentResolver.openOutputStream(destination, "wt")) {
                "无法打开保存位置"
            }
        }
    }

    suspend fun saveHc22000(content: String, destination: Uri) = withContext(Dispatchers.IO) {
        try {
            val output = context.contentResolver.openOutputStream(destination, "wt")
                ?: throw java.io.IOException("无法打开HC22000文件写入流")
            output.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(content.trimEnd('\r', '\n'))
                writer.write("\n")
            }
        } catch (failure: Throwable) {
            runCatching { context.contentResolver.delete(destination, null, null) }
            throw failure
        }
    }

    suspend fun testHandshake(
        record: MonitorHandshakeRecord,
        password: String,
    ): MonitorHandshakeTestOutcome {
        val stored = state().accessPoints.asSequence()
            .flatMap { point -> point.devices.asSequence() }
            .flatMap { device -> device.handshakes.asSequence() }
            .firstOrNull { it.id == record.id }
            ?: error("找不到指定的握手记录")
        val hc22000 = stored.hc22000?.takeIf(String::isNotBlank)
            ?: error("该握手记录缺少可校验的HC22000数据")
        return withContext(Dispatchers.Default) {
            if (Hc22000Validator.validate(hc22000, password)) {
                MonitorHandshakeTestOutcome.MATCHED
            } else {
                MonitorHandshakeTestOutcome.NOT_MATCHED
            }
        }
    }
}

private class CaptureMirror {
    var session = -1L
        private set
    var revision = 0L
        private set
    private val points = linkedMapOf<String, MonitorAccessPoint>()
    private val devices = linkedMapOf<String, LinkedHashMap<String, MonitorDevice>>()
    private val handshakes = mutableMapOf<Pair<String, String>, LinkedHashMap<String, MonitorHandshakeRecord>>()
    private val disconnected = linkedMapOf<String, MonitorDisconnectionRecord>()
    private val dirtyPoints = linkedSetOf<String>()

    fun apply(page: MonitorChangesPage) {
        if (session != page.header.sessionGeneration) {
            points.clear()
            devices.clear()
            handshakes.clear()
            disconnected.clear()
            dirtyPoints.clear()
            session = page.header.sessionGeneration
            revision = 0L
        }
        for (change in page.changes) when (change) {
            is MonitorChange.AccessPoint -> {
                points[change.value.bssid] = change.value
                dirtyPoints += change.value.bssid
            }
            is MonitorChange.Device -> {
                devices.getOrPut(change.bssid) { linkedMapOf() }[change.value.mac] = change.value
                dirtyPoints += change.bssid
            }
            is MonitorChange.Handshake -> {
                handshakes.getOrPut(change.bssid to change.deviceMac) { linkedMapOf() }[change.value.id] = change.value
                dirtyPoints += change.bssid
            }
            is MonitorChange.Disconnection -> {
                val value = change.value
                disconnected["${value.bssid}:${value.deviceMac}:${value.id}"] = value
            }
        }
        revision = page.nextRevision
    }

    fun snapshot(header: MonitorModeStatistics): MonitorModeStatistics {
        dirtyPoints.forEach { bssid ->
            val point = points[bssid] ?: return@forEach
            points[bssid] = point.copy(devices = devices[bssid]?.values.orEmpty().map { device ->
                device.copy(handshakes = handshakes[bssid to device.mac]?.values.orEmpty().toList())
            })
        }
        dirtyPoints.clear()
        return header.copy(
            accessPoints = points.values.toList(),
            disconnections = disconnected.values.toList(),
        )
    }
}
