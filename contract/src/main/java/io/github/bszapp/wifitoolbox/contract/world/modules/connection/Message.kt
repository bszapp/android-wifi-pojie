package io.github.bszapp.wifitoolbox.contract.world.modules.connection

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.wifilist.WifiConfigPatch
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldManagedInputState
import kotlinx.parcelize.Parcelize

@Parcelize
class ConnectionReadTasks : Parcelable

@Parcelize
data class ConnectionReadTask(val taskId: Long) : Parcelable

@Parcelize
data class ConnectionStopTask(val taskId: Long) : Parcelable

@Parcelize
class ConnectionReadScan : Parcelable

@Parcelize
class ConnectionReadManagedInputs : Parcelable

@Parcelize
class ConnectionReadSavedNetworks : Parcelable

@Parcelize
data class ConnectionSaveNetwork(
    val name: String,
    val password: String,
    val expectedId: Int,
) : Parcelable

@Parcelize
data class ConnectionChangeSavedNetwork(
    val id: Int,
    val patch: WifiConfigPatch,
) : Parcelable

@Parcelize
data class ConnectionForgetSavedNetwork(val id: Int) : Parcelable

@Parcelize
class ConnectionReadSystemWifi : Parcelable

@Parcelize
data class ConnectionSetSystemWifi(val enabled: Boolean) : Parcelable

@Parcelize
class ConnectionRequestScan : Parcelable

@Parcelize
data class ConnectionManagedInputs(
    val values: List<WorldManagedInputState>,
) : Parcelable

@Parcelize
data class ConnectionScanResult(
    val error: String?,
) : Parcelable
