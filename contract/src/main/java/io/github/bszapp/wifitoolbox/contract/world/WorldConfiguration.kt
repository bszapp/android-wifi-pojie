package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

interface WorldConfiguration : Parcelable {
    /** 和核心出口相同，null表示未指定，空串表示Android网络管理，其余为接口名。 */
    @Parcelize
    data class Outlet(val source: String? = null) : WorldConfiguration

    @Parcelize
    data class Filter(val types: Set<FlowType> = emptySet()) : WorldConfiguration

    @Parcelize
    data class Valve(val limit: Int? = null) : WorldConfiguration {
        init { require(limit == null || limit >= 0) { "需求限额不能为负数" } }
    }

}
