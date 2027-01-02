package io.github.bszapp.wifitoolbox.service.world.modules.capture

import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthMode
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.CaptureDeauthRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AireplayArgumentsTest {
    private fun deauth(
        bssid: String? = "AA:BB:CC:DD:EE:FF",
        client: String? = null,
        count: Int = 3,
        reason: Int = 7,
        ssid: String = "测试网络",
        frequency: Int = 2437,
    ) = CaptureDeauthRequest(
        mode = CaptureDeauthMode.DEAUTH,
        monitorInputId = "monitor-1",
        frequencyMhz = frequency,
        ssid = ssid,
        bssid = bssid,
        clientMac = client,
        count = count,
        reasonCode = reason,
    )

    private fun injection(frequency: Int = 2412) = CaptureDeauthRequest(
        mode = CaptureDeauthMode.INJECTION_TEST,
        monitorInputId = "monitor-1",
        frequencyMhz = frequency,
        count = 0,
        reasonCode = 0,
    )

    @Test
    fun deauthBuildsExpectedArgumentsWithoutEssid() {
        val args = AireplayArguments.build(deauth(), "wlan1")
        assertEquals(listOf("-0", "3", "-D", "-a", "aa:bb:cc:dd:ee:ff", "--deauth-rc", "7", "wlan1"), args)
        assertFalse(args.contains("-e"))
        assertFalse(args.contains("测试网络"))
    }

    @Test
    fun directedDeauthUsesLowercaseClientAndCustomReason() {
        val args = AireplayArguments.build(deauth(client = "12:22:33:44:55:66", count = 1, reason = 0), "wlan1")
        assertEquals(
            listOf("-0", "1", "-D", "-a", "aa:bb:cc:dd:ee:ff", "-c", "12:22:33:44:55:66", "--deauth-rc", "0", "wlan1"),
            args,
        )
    }

    @Test
    fun continuousDeauthUsesCountZero() {
        val args = AireplayArguments.build(deauth(count = 0, reason = 254), "wlan1")
        assertEquals(listOf("-0", "0", "-D", "-a", "aa:bb:cc:dd:ee:ff", "--deauth-rc", "254", "wlan1"), args)
    }

    @Test
    fun injectionTestOnlyPassesTestModeAndInterface() {
        val args = AireplayArguments.build(injection(), "wlan1")
        assertEquals(listOf("-9", "wlan1"), args)
    }

    @Test
    fun rejectsInvalidBssid() {
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(bssid = null), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(bssid = "not-a-mac"), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(bssid = "ff:ff:ff:ff:ff:ff"), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(bssid = "01:00:5e:00:00:01"), "wlan1") }
    }

    @Test
    fun rejectsInvalidClientMac() {
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(client = "zz:zz:zz:zz:zz:zz"), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(client = "ff:ff:ff:ff:ff:ff"), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(client = "01:00:5e:00:00:01"), "wlan1") }
    }

    @Test
    fun rejectsOutOfRangeCountReasonAndFrequency() {
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(count = 101), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(count = -1), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(reason = 255), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(frequency = 2400), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(injection(frequency = 6000), "wlan1") }
    }

    @Test
    fun rejectsInvalidInterfaceAndOversizedSsid() {
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(), "wlan1; rm -rf /") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(), "a".repeat(16)) }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(ssid = "a".repeat(33)), "wlan1") }
        assertThrows(IllegalArgumentException::class.java) { AireplayArguments.build(deauth(ssid = "a\nb"), "wlan1") }
    }

    @Test
    fun injectionTestRejectsDeauthParameters() {
        assertThrows(IllegalArgumentException::class.java) {
            AireplayArguments.build(injection().copy(count = 1), "wlan1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            AireplayArguments.build(injection().copy(reasonCode = 7), "wlan1")
        }
    }

    @Test
    fun confirmsInjectionOutput() {
        assertTrue(AireplayArguments.confirmsInjection("Injection is working!"))
        assertFalse(AireplayArguments.confirmsInjection("Injection is NOT working"))
    }
}
