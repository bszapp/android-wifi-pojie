package io.github.bszapp.wifitoolbox.ui.world

import io.github.bszapp.wifitoolbox.contract.wifilist.createScanResultCompat
import io.github.bszapp.wifitoolbox.contract.world.flow.WorldNetwork

internal fun WorldNetwork.asScanResult() = createScanResultCompat().also { row ->
    row.SSID = ssid
    row.BSSID = bssid
    row.frequency = frequency
    row.level = level
    row.capabilities = security
    channelWidth?.let { row.channelWidth = it }
    center0?.let { row.centerFreq0 = it }
    center1?.let { row.centerFreq1 = it }
}
