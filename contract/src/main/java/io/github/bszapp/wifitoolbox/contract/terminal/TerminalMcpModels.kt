package io.github.bszapp.wifitoolbox.contract.terminal

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

enum class TerminalMcpMode {
    OFF,
    SESSION,
    ALWAYS,
}

@Parcelize
data class TerminalMcpConfiguration(
    val mode: TerminalMcpMode = TerminalMcpMode.OFF,
    val authenticationEnabled: Boolean = false,
    val token: String = "",
) : Parcelable

@Parcelize
data class TerminalMcpStatus(
    val configuration: TerminalMcpConfiguration = TerminalMcpConfiguration(),
    val running: Boolean = false,
    val bindAddress: String = "0.0.0.0",
    val port: Int = -1,
    val addresses: List<String> = emptyList(),
    val error: String? = null,
) : Parcelable
