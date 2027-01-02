package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiConfiguration
import io.github.bszapp.wifitoolbox.contract.PagedDataTransport
import io.github.bszapp.wifitoolbox.contract.world.IWorldController
import io.github.bszapp.wifitoolbox.contract.world.WorldTransport
import io.github.bszapp.wifitoolbox.contract.wifilist.*
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal abstract class CaptureReader(
    private val repository: CaptureRepository,
    private val module: Long,
    protected val context: Context,
) {
    abstract val changes: Flow<Unit>
    abstract suspend fun state(): WorldCaptureState?
    abstract suspend fun accessPoints(session: Long): List<MonitorAccessPointSummary>
    open suspend fun savedNetworks(): List<WifiConfiguration> = emptyList()
    abstract suspend fun exportRecord(record: MonitorCommunicationRecord, destination: Uri)

    suspend fun window(
        query: MonitorCommunicationQuery,
        first: Int,
        last: Int,
    ): MonitorCommunicationWindow = repository.window(module, query, first, last)

    fun prepareDetail(session: Long, record: MonitorCommunicationRecord): String =
        repository.prepare(module, session, record)

    fun detailRecord(token: String): MonitorCommunicationRecord? = repository.record(module, token)

    suspend fun markViewed(session: Long, id: String) = repository.markViewed(module, session, id)

    suspend fun refreshDetail(token: String): Boolean = repository.refresh(token)

    suspend fun packetPage(token: String, cursor: Long, bytes: Boolean, stream: Boolean) =
        repository.packetPage(token, cursor, bytes, stream)

    suspend fun readDetail(
        token: String,
        channel: MonitorCommunicationChannel,
        preview: suspend (MonitorCommunicationDetailPage) -> Unit,
    ): CaptureDetailPages = repository.read(token, channel, preview)

    suspend fun saveDetail(token: String, channel: MonitorCommunicationChannel, destination: Uri) {
        repository.save(token, channel, destination)
    }

    fun releaseDetail(token: String) {
        repository.release(token)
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
        val hc22000 = record.hc22000?.takeIf(String::isNotBlank)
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

internal class CaptureClient(
    private val controller: IWorldController,
    private val module: Long,
    context: Context,
) : CaptureReader(CaptureRepositories.get(context, controller), module, context) {
    override val changes = controller.moduleChanges.filter { it.moduleId == module }.map { Unit }

    suspend fun configure(options: CaptureParserOptions): WorldCaptureState = withContext(Dispatchers.IO) {
        PagedDataTransport.decode(controller.transact(module, options), WorldCaptureState::class.java)
    }

    override suspend fun state(): WorldCaptureState = withContext(Dispatchers.IO) {
        PagedDataTransport.decode(
            controller.transact(module, CaptureReadState()),
            WorldCaptureState::class.java,
        )
    }

    override suspend fun accessPoints(session: Long): List<MonitorAccessPointSummary> = withContext(Dispatchers.IO) {
        if (session == 0L) return@withContext emptyList()
        var expected = session
        var after: String? = null
        val values = mutableListOf<MonitorAccessPointSummary>()
        while (true) {
            val page = PagedDataTransport.decode(
                controller.transact(module, CaptureReadAccessPoints(expected, after)),
                MonitorAccessPointPage::class.java,
            )
            if (page.reset) {
                values.clear()
                expected = page.sessionGeneration
                after = null
                continue
            }
            values += page.values
            after = page.nextAfter ?: break
        }
        values
    }

    suspend fun devices(session: Long, bssid: String): List<MonitorDevice> = withContext(Dispatchers.IO) {
        if (session == 0L) return@withContext emptyList()
        var expected = session
        var after: String? = null
        val values = mutableListOf<MonitorDevice>()
        while (true) {
            val page = PagedDataTransport.decode(
                controller.transact(module, CaptureReadDevices(expected, bssid, after)),
                MonitorDevicePage::class.java,
            )
            if (page.reset) {
                values.clear()
                expected = page.sessionGeneration
                after = null
                continue
            }
            values += page.values
            after = page.nextAfter ?: break
        }
        values
    }

    suspend fun handshakes(session: Long, bssid: String, mac: String): List<MonitorHandshakeRecord> =
        withContext(Dispatchers.IO) {
            if (session == 0L) return@withContext emptyList()
            var expected = session
            var after: String? = null
            val values = mutableListOf<MonitorHandshakeRecord>()
            while (true) {
                val page = PagedDataTransport.decode(
                    controller.transact(module, CaptureReadHandshakes(expected, bssid, mac, after)),
                    MonitorHandshakePage::class.java,
                )
                if (page.reset) {
                    values.clear()
                    expected = page.sessionGeneration
                    after = null
                    continue
                }
                values += page.values
                after = page.nextAfter ?: break
            }
            values
        }

    suspend fun disconnections(session: Long): List<MonitorDisconnectionRecord> = withContext(Dispatchers.IO) {
        if (session == 0L) return@withContext emptyList()
        var expected = session
        var after: String? = null
        val values = mutableListOf<MonitorDisconnectionRecord>()
        while (true) {
            val page = PagedDataTransport.decode(
                controller.transact(module, CaptureReadDisconnections(expected, after)),
                MonitorDisconnectionPage::class.java,
            )
            if (page.reset) {
                values.clear()
                expected = page.sessionGeneration
                after = null
                continue
            }
            values += page.values
            after = page.nextAfter ?: break
        }
        values
    }

    suspend fun nonHandshakeBytes(): Long = withContext(Dispatchers.IO) {
        PagedDataTransport.decode(
            controller.transact(module, CaptureReadNonHandshakeBytes()),
            CaptureLong::class.java,
        ).value
    }

    override suspend fun savedNetworks() = withContext(Dispatchers.IO) {
        PagedDataTransport.decode(
            controller.transact(module, CaptureReadSavedNetworks()),
            SavedWifiList::class.java,
        ).networks
    }

    suspend fun export(destination: Uri) = withContext(Dispatchers.IO) {
        WorldTransport.copyPcap(controller.transact(module, CaptureExport())) {
            requireNotNull(context.contentResolver.openOutputStream(destination, "wt")) {
                "无法打开保存位置"
            }
        }
    }

    override suspend fun exportRecord(record: MonitorCommunicationRecord, destination: Uri) {
        exportSelection(record.bssid, record.deviceMac, record.handshake?.id.orEmpty(), "", emptyList(), destination)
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
            module,
            CaptureExportRecord(bssid, device, handshake, disconnection, subtypes),
        )
        WorldTransport.copyPcap(handle) {
            requireNotNull(context.contentResolver.openOutputStream(destination, "wt")) {
                "无法打开保存位置"
            }
        }
    }

    suspend fun deauthState(): CaptureDeauthState = withContext(Dispatchers.IO) {
        PagedDataTransport.decode(
            controller.transact(module, CaptureReadDeauthState()),
            CaptureDeauthState::class.java,
        )
    }

    suspend fun monitorInputs(): List<CaptureMonitorInputState> = withContext(Dispatchers.IO) {
        PagedDataTransport.decode(
            controller.transact(module, CaptureReadMonitorInputs()),
            CaptureMonitorInputs::class.java,
        ).values
    }

    suspend fun startDeauth(request: CaptureDeauthRequest): Boolean = withContext(Dispatchers.IO) {
        PagedDataTransport.decode(
            controller.transact(module, CaptureStartDeauth(request)),
            CaptureBoolean::class.java,
        ).value
    }

    suspend fun stopDeauth(): Boolean = withContext(Dispatchers.IO) {
        PagedDataTransport.decode(
            controller.transact(module, CaptureStopDeauth()),
            CaptureBoolean::class.java,
        ).value
    }
}
