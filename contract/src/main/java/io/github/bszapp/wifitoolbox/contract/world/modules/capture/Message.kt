package io.github.bszapp.wifitoolbox.contract.world.modules.capture

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
class CaptureReadState : Parcelable

@Parcelize
class CaptureReadNonHandshakeBytes : Parcelable

@Parcelize
class CaptureReadSavedNetworks : Parcelable

@Parcelize
data class CaptureReadChanges(val session: Long, val revision: Long) : Parcelable

@Parcelize
data class CaptureReadAccessPoints(val session: Long, val after: String? = null) : Parcelable

@Parcelize
data class CaptureReadDevices(
    val session: Long,
    val bssid: String,
    val after: String? = null,
) : Parcelable

@Parcelize
data class CaptureReadHandshakes(
    val session: Long,
    val bssid: String,
    val mac: String,
    val after: String? = null,
) : Parcelable

@Parcelize
data class CaptureReadDisconnections(val session: Long, val after: String? = null) : Parcelable

@Parcelize
data class CaptureReadWindow(
    val query: MonitorCommunicationQuery,
    val start: Int,
    val limit: Int,
    val session: Long? = null,
    val before: LongArray? = null,
) : Parcelable

@Parcelize
data class CaptureReadOptions(val session: Long, val after: Long, val through: Long) : Parcelable

@Parcelize
data class CaptureReadRecords(
    val session: Long,
    val ranges: LongArray,
    val filter: String,
) : Parcelable

@Parcelize
data class CaptureReadUpdates(val after: Long) : Parcelable

@Parcelize
data class CaptureSearchRecords(
    val session: Long,
    val keyword: String,
    val after: Long,
    val through: Long,
) : Parcelable

@Parcelize
data class CaptureReadDetail(
    val session: Long,
    val bssid: String,
    val mac: String,
    val record: String,
    val cursor: Long,
    val channel: String,
) : Parcelable

@Parcelize
class CaptureExport : Parcelable

@Parcelize
data class CaptureExportRecord(
    val bssid: String,
    val device: String,
    val handshake: String,
    val disconnection: String,
    val subtypes: List<String>,
) : Parcelable

@Parcelize
data class CaptureLong(val value: Long) : Parcelable

@Parcelize
data class CaptureBoolean(val value: Boolean) : Parcelable

@Parcelize
class CaptureReadDeauthState : Parcelable

@Parcelize
class CaptureReadMonitorInputs : Parcelable

@Parcelize
data class CaptureStartDeauth(
    val request: CaptureDeauthRequest,
) : Parcelable

@Parcelize
class CaptureStopDeauth : Parcelable
