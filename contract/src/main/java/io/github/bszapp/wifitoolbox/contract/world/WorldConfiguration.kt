package io.github.bszapp.wifitoolbox.contract.world

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

enum class LogicMatch { ANY, ALL, EXACT }

@Parcelize
data class LogicRow(val c: Boolean = false, val d: Boolean = false) : Parcelable

sealed interface WorldConfiguration : Parcelable {
    @Parcelize
    data class Filter(val types: Set<FlowType> = emptySet()) : WorldConfiguration

    @Parcelize
    data class Valve(val limit: Int? = null) : WorldConfiguration {
        init { require(limit == null || limit >= 0) { "需求限额不能为负数" } }
    }

    @Parcelize
    data class Generator(
        val types: Set<FlowType> = emptySet(),
        val match: LogicMatch = LogicMatch.ANY,
    ) : WorldConfiguration

    /** 以A为高位、B为低位，依次为00、01、10、11。 */
    @Parcelize
    data class Calculator(val rows: List<LogicRow> = List(4) { LogicRow() }) : WorldConfiguration {
        init { require(rows.size == 4) { "真值表需要四行" } }
    }
}
