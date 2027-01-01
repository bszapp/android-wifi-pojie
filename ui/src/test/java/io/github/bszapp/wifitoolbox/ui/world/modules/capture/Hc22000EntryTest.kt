package io.github.bszapp.wifitoolbox.ui.world.modules.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class Hc22000EntryTest {
    private val pmkid = "WPA*01*806b21b85145dbee0a6fd75f21fab66a*1c3a60445566*" +
        "f09fc2112233*4368696e614e65742d486f6d652d3547***"
    private val eapol = "WPA*02*10b54d6a130e1d1d048eeadd543a50d2*1c3a60445566*" +
        "f09fc2112233*4368696e614e65742d486f6d652d3547*" +
        "1111111111111111111111111111111111111111111111111111111111111111*" +
        "0103005f02010a00200102030405060708" +
        "2222222222222222222222222222222222222222222222222222222222222222" +
        "0000000000000000000000000000000000000000000000000000000000000000" +
        "10b54d6a130e1d1d048eeadd543a50d20000*02"

    @Test
    fun entriesSplitPmkidAndEapolSeparately() {
        assertEquals(
            listOf(
                Hc22000Entry("WPA*01", "PMKID", pmkid),
                Hc22000Entry("WPA*02", "EAPOL", eapol),
            ),
            hc22000Entries("\n$eapol\n\n$pmkid\nnot-a-hash\n"),
        )
        assertEquals(emptyList<Hc22000Entry>(), hc22000Entries(null))
    }

    @Test
    fun passwordShorterThanEightDoesNotValidate() {
        assertNull(validateHc22000Password(pmkid, "1234567"))
        assertNull(validateHc22000Password(eapol, ""))
    }

    @Test
    fun passwordEightOrLongerValidatesEachLine() {
        assertEquals(true, validateHc22000Password(pmkid, "12345678"))
        assertEquals(true, validateHc22000Password(eapol, "12345678"))
        assertEquals(false, validateHc22000Password(pmkid, "87654321"))
        assertEquals(false, validateHc22000Password(eapol, "87654321"))
    }
}
