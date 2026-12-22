package eu.kanade.tachiyomi.network

import kotlin.test.Test
import kotlin.test.assertEquals

class NetworkHelperTest {
    @Test
    fun defaultDesktopUserAgentMatchesJcefChromiumVersionAndOs() {
        val jcef = "144.0.15-g72717cf-chromium-144.0.7559.172-api-1.21-262-b37"

        assertEquals(
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36",
            NetworkHelper.defaultDesktopUserAgent(jcefVersion = jcef, osName = "Linux"),
        )
        assertEquals(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36",
            NetworkHelper.defaultDesktopUserAgent(jcefVersion = jcef, osName = "Windows 11"),
        )
        assertEquals(
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36",
            NetworkHelper.defaultDesktopUserAgent(jcefVersion = jcef, osName = "Mac OS X"),
        )
    }
}
