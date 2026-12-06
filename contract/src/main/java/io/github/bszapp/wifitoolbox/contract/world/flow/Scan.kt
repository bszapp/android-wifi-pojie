package io.github.bszapp.wifitoolbox.contract.world.flow

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

@Parcelize
data class WorldScan(
    val results: List<WorldNetwork>,
    val scanning: Boolean,
) : Parcelable
