package io.github.bszapp.wifitoolbox.contract.wifilist

enum class WifiMode(
    val wireValue: Int,
    val displayName: String,
) {
    NORMAL(0, "普通模式"),
    MONITOR(2, "监听模式");

    companion object {
        fun fromWireValue(value: Int): WifiMode =
            entries.firstOrNull { it.wireValue == value }
                ?: throw IllegalArgumentException("未知 Wi-Fi 信息源: $value")
    }
}
