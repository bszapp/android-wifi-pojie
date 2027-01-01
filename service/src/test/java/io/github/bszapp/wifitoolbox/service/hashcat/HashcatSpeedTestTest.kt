package io.github.bszapp.wifitoolbox.service.hashcat

import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestCredential
import io.github.bszapp.wifitoolbox.contract.hashcat.HashcatSpeedTestProtocol
import io.github.bszapp.wifitoolbox.contract.world.modules.capture.Hc22000Validator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HashcatSpeedTestTest {
    @Test
    fun allSixCombinationsCrackWithTheFinalDictionaryLine() {
        for (protocol in HashcatSpeedTestProtocol.entries) {
            for (credential in HashcatSpeedTestCredential.entries) {
                val fixture = HashcatSpeedTest.generate(protocol, credential)
                val lines = fixture.dictionary.lineSequence().filter { it.isNotEmpty() }.toList()
                assertEquals(HashcatSpeedTest.DICTIONARY_LINES + 1, lines.size.toLong())
                val password = lines.last()
                val expectedPrefix = if (credential == HashcatSpeedTestCredential.PMKID) "WPA*01*" else "WPA*02*"
                assertTrue(fixture.handshake.startsWith(expectedPrefix))
                assertTrue(Hc22000Validator.validate(fixture.handshake, password))
                assertFalse(Hc22000Validator.validate(fixture.handshake, "00000000"))
            }
        }
    }
}
