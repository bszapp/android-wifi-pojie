package io.github.bszapp.wifitoolbox.service.world.modules.capture

import android.os.ParcelFileDescriptor
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.*

/** 监听录制器的服务契约。 */
internal interface CaptureRecorder : AutoCloseable {
    val analysisError: String?
    val recording: Boolean

    fun start()
    fun clear(keep: Boolean)
    fun clearProgress(): MonitorCaptureClearProgress?
    fun interruptClear(operation: Long)
    fun settleClear()
    fun acceptFrame(source: Long, header: ByteArray, data: ByteArray, offset: Int, length: Int)
    fun flush()
    fun stop()

    fun changes(session: Long, revision: Long): MonitorChangesPage
    fun range(): MonitorCommunicationRange
    fun records(session: Long, ranges: LongArray, filter: String): MonitorCommunicationPage
    fun search(session: Long, keyword: String, after: Long, through: Long): MonitorCommunicationSearchPage
    fun updates(after: Long): WorldRecordUpdates
    fun detail(session: Long, bssid: String, mac: String, record: String, cursor: Long, channel: String): MonitorCommunicationDetailPage

    fun accessPoints(): List<MonitorAccessPoint>
    fun entityCounts(): Triple<Int, Int, Long>
    fun accessPoints(session: Long, after: String?): MonitorAccessPointPage
    fun devices(session: Long, bssid: String, after: String?): MonitorDevicePage
    fun handshakes(session: Long, bssid: String, mac: String, after: String?): MonitorHandshakePage
    fun disconnections(session: Long, after: String?): MonitorDisconnectionPage
    fun nonHandshakeBytes(): Long
    fun bytes(): Long
    fun exportRecord(bssid: String, device: String, handshake: String, disconnection: String, subtypes: Array<String>): ParcelFileDescriptor
    fun export(): ParcelFileDescriptor
}
