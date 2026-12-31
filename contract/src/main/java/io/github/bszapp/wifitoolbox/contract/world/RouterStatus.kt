package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
data object ReadRouterStatus : Parcelable

@Parcelize
data class StartRouterPbc(val input: String) : Parcelable

@Parcelize
data class RouterClient(
    val port: String,
    val name: String,
    val addresses: List<String>,
    val seconds: Long?,
    val mac: String? = null,
    val signal: Int? = null,
    val online: Boolean = true,
) : Parcelable

@Parcelize
data class RouterRadio(
    val input: String,
    val state: String,
    val mac: String,
    val channel: Int?,
    val frequency: Int?,
    val clients: List<RouterClient>,
    val pbc: String = "",
) : Parcelable

@Parcelize
data class RouterStatus(
    val ipv4: String?,
    val ipv6: String?,
    val exitV4: String?,
    val exitV6: String?,
    val dns: List<String>,
    val wired: List<RouterClient>,
    val radios: List<RouterRadio>,
    val pending: List<String> = emptyList(),
) : Parcelable
