package io.github.bszapp.wifitoolbox.contract.settings

import io.github.bszapp.wifitoolbox.contract.world.HotspotAuth
import io.github.bszapp.wifitoolbox.contract.world.HotspotBand
import io.github.bszapp.wifitoolbox.contract.world.HotspotConfig
import io.github.bszapp.wifitoolbox.contract.world.NetworkSegment
import io.github.bszapp.wifitoolbox.contract.world.WirelessAccessPoint
import io.github.bszapp.wifitoolbox.contract.world.modules.HotspotModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WpsSimulationConfigTest {
    private fun ap(input: String = "wlan0", wps: Boolean, lockDisabled: Boolean, randomDefect: Boolean) = WirelessAccessPoint(
        input = input,
        segment = NetworkSegment("192.168.50.0/24", "fd50::/64", true),
        ssid = "WiFiToolbox",
        passphrase = "12345678",
        band = HotspotBand.BAND_24,
        channel = 6,
        auth = HotspotAuth.WPA2,
        wps = wps,
        pin = "12345670",
        wpsLockDisabled = lockDisabled,
        wpsRandomDefect = randomDefect,
    )

    @Test
    fun wpsSimulationRequiresWps() {
        assertThrows(IllegalArgumentException::class.java) { ap(wps = false, lockDisabled = true, randomDefect = false) }
        assertThrows(IllegalArgumentException::class.java) { ap(wps = false, lockDisabled = false, randomDefect = true) }
        val valid = ap(wps = true, lockDisabled = true, randomDefect = true)
        assertTrue(valid.wpsLockDisabled && valid.wpsRandomDefect)
    }

    @Test
    fun wpsSimulationSurvivesBlueprintRoundTrip() {
        val original = WorldBlueprint(
            name = "WPS模拟",
            description = "模拟路由器",
            layout = WorldLayout(
                modules = listOf(
                    io.github.bszapp.wifitoolbox.contract.world.WorldModuleAddition(
                        kind = HotspotModule.kind,
                        x = 0,
                        y = 0,
                        turns = 0,
                        name = HotspotModule.kind.label,
                        configuration = HotspotConfig(
                            accessPoints = listOf(ap("wlan0", true, true, true), ap("wlan1", true, false, false)),
                        ),
                    ),
                ),
                belts = emptyList(),
            ),
        )
        val restored = WorldBlueprint.importJson(original.exportJson())
        val config = restored.layout.modules.single().configuration as HotspotConfig
        assertEquals(true, config.accessPoints[0].wpsLockDisabled)
        assertEquals(true, config.accessPoints[0].wpsRandomDefect)
        assertEquals(false, config.accessPoints[1].wpsLockDisabled)
        assertEquals(false, config.accessPoints[1].wpsRandomDefect)
    }
}
