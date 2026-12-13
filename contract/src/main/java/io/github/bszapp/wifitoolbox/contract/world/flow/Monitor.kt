package io.github.bszapp.wifitoolbox.contract.world.flow

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
data class MonitorChannel(
    val channel: Int,
    val frequencyMhz: Int,
) : Parcelable
