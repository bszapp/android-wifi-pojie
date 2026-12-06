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
class CaptureReadTasks : Parcelable

@Parcelize
data class CaptureReadTask(val taskId: Long) : Parcelable

@Parcelize
data class CaptureStopTask(val taskId: Long) : Parcelable

@Parcelize
data class CaptureLong(val value: Long) : Parcelable
