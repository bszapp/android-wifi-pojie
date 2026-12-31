package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldLinkInfo
import kotlinx.parcelize.Parcelize

@Parcelize
data object ReadCardStatus : Parcelable

@Parcelize
data class CardStatus(val name: String, val mac: String?, val frequency: Int?, val monitor: Boolean,
    val observers: Int?, val link: WorldLinkInfo?, val gateway: String?, val dns: List<String>) : Parcelable
