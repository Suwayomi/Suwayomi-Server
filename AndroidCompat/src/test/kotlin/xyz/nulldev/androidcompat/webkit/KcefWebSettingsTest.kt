package xyz.nulldev.androidcompat.webkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KcefWebSettingsTest {
    @Test
    fun parsesLinuxDesktopChromiumUserAgent() {
        val ua = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36"
        val meta = assertNotNull(KcefWebSettings.userAgentMetadataForOrNull(ua, osArch = "aarch64"))

        assertEquals("Linux", meta.platform)
        assertFalse(meta.mobile)
        assertEquals("arm", meta.architecture)
        assertEquals("64", meta.bitness)
        assertEquals(listOf("Desktop"), meta.formFactors)
        assertEquals("144", meta.brands?.first()?.version)
        assertEquals("144.0.0.0", meta.fullVersion)
    }

    @Test
    fun parsesFlareSolverrWindowsChromeUserAgent() {
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.85 Safari/537.36"
        val meta = assertNotNull(KcefWebSettings.userAgentMetadataForOrNull(ua))

        assertEquals("Windows", meta.platform)
        assertEquals("10.0.0", meta.platformVersion)
        assertFalse(meta.mobile)
        assertEquals("x86", meta.architecture)
        assertEquals("131", meta.brands?.first()?.version)
        assertEquals("131.0.6778.85", meta.fullVersion)
    }

    @Test
    fun parsesAndroidMobileUserAgent() {
        val ua = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/149.0.0.0 Mobile Safari/537.36"
        val meta = assertNotNull(KcefWebSettings.userAgentMetadataForOrNull(ua))

        assertEquals("Android", meta.platform)
        assertEquals("10.0.0", meta.platformVersion)
        assertTrue(meta.mobile)
        assertEquals(listOf("Mobile"), meta.formFactors)
        assertEquals("149", meta.brands?.first()?.version)
    }

    @Test
    fun returnsNullForNonChromiumUserAgent() {
        val firefoxUa = "Mozilla/5.0 (X11; Linux x86_64; rv:131.0) Gecko/20100101 Firefox/131.0"
        assertNull(KcefWebSettings.userAgentMetadataForOrNull(firefoxUa))
        assertNull(KcefWebSettings.userAgentMetadataForOrNull("Test"))
        assertNull(KcefWebSettings.userAgentMetadataForOrNull(null))
    }
}
