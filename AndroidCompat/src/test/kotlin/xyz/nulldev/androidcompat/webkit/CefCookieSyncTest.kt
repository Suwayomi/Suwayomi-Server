package xyz.nulldev.androidcompat.webkit

import org.cef.network.CefCookie
import xyz.nulldev.androidcompat.webkit.CefCookieSync.toCefCookie
import xyz.nulldev.androidcompat.webkit.CefCookieSync.toHttpCookie
import java.net.HttpCookie
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CefCookieSyncTest {
    @Test
    fun cefCookieToHttpCookiePreservesAttributesAndDomainScope() {
        val expiresAt = System.currentTimeMillis() + 60_000L
        val domainCookie =
            CefCookie(
                "session",
                "abc",
                ".example.com",
                "api/v1",
                true,
                true,
                Date(),
                null,
                true,
                Date(expiresAt),
            ).toHttpCookie()

        assertEquals("session", domainCookie.name)
        assertEquals("abc", domainCookie.value)
        assertEquals(".example.com", domainCookie.domain)
        assertEquals("/api/v1", domainCookie.path)
        assertTrue(domainCookie.secure)
        assertTrue(domainCookie.isHttpOnly)
        assertTrue(domainCookie.maxAge > 0L)

        val hostOnlyCookie =
            CefCookie(
                "host_cookie",
                "xyz",
                "example.com",
                "/",
                false,
                false,
                Date(),
                null,
                false,
                Date(expiresAt),
            ).toHttpCookie()

        assertEquals("example.com", hostOnlyCookie.domain)
        assertFalse(hostOnlyCookie.secure)
        assertFalse(hostOnlyCookie.isHttpOnly)
        assertEquals(-1L, hostOnlyCookie.maxAge)
    }

    @Test
    fun expiredCefCookieMapsToZeroMaxAge() {
        val expiredCookie =
            CefCookie(
                "expired",
                "old",
                ".example.com",
                "/",
                false,
                false,
                Date(),
                null,
                true,
                Date(System.currentTimeMillis() - 10_000L),
            ).toHttpCookie()

        assertEquals(0L, expiredCookie.maxAge)
    }

    @Test
    fun httpCookieToCefCookieHandlesDomainFallbackAndExpiry() {
        val noDomainAndNoFallback = HttpCookie("a", "1")
        assertNull(noDomainAndNoFallback.toCefCookie(null))

        val fallbackSession =
            HttpCookie("sid", "tok").apply {
                path = "/app"
                secure = true
                isHttpOnly = true
                maxAge = -1L
            }
        val cefSession = assertNotNull(fallbackSession.toCefCookie("example.com"))
        assertEquals("example.com", cefSession.domain)
        assertEquals("/app", cefSession.path)
        assertTrue(cefSession.secure)
        assertTrue(cefSession.httponly)
        assertFalse(cefSession.hasExpires)
        assertEquals(253402300799999L, cefSession.expires.time)

        val domainPersistent =
            HttpCookie("pref", "dark").apply {
                domain = ".example.com"
                maxAge = 3600L
            }
        val cefPersistent = assertNotNull(domainPersistent.toCefCookie("ignored.example.org"))
        assertEquals(".example.com", cefPersistent.domain)
        assertEquals("/", cefPersistent.path)
        assertTrue(cefPersistent.hasExpires)
        val expectedMin = System.currentTimeMillis() + 3500_000L
        assertTrue(cefPersistent.expires.time >= expectedMin)
    }

    @Test
    fun hugeMaxAgeIsClampedWithoutOverflow() {
        val cookie =
            HttpCookie("forever", "1").apply {
                domain = "example.com"
                maxAge = Long.MAX_VALUE
            }
        val cefCookie = assertNotNull(cookie.toCefCookie(null))
        assertTrue(cefCookie.hasExpires)
        assertTrue(cefCookie.expires.time <= 253402300799999L)
        assertTrue(cefCookie.expires.time > System.currentTimeMillis())
    }
}
