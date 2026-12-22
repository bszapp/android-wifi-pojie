package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

interface WorldConfiguration : Parcelable {
    @Parcelize
    data class Filter(val types: Set<FlowType> = emptySet()) : WorldConfiguration

    @Parcelize
    data class Valve(val limit: Int? = null) : WorldConfiguration {
        init { require(limit == null || limit >= 0) { "需求限额不能为负数" } }
    }

}
