package eu.kanade.tachiyomi.network

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PersistentCookieStoreHttpCookieTest {
    private fun createInMemoryContext(): Context {
        val backingMap = mutableMapOf<String, MutableSet<String>>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putStringSet(any(), any()) } answers {
            val key = firstArg<String>()
            val values = secondArg<Set<String>?>()
            if (values == null) {
                backingMap.remove(key)
            } else {
                backingMap[key] = values.toMutableSet()
            }
            editor
        }
        every { editor.remove(any()) } answers {
            backingMap.remove(firstArg())
            editor
        }
        every { editor.clear() } answers {
            backingMap.clear()
            editor
        }
        every { editor.apply() } returns Unit

        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.all } answers { backingMap.toMap() }
        every { prefs.getStringSet(any(), any()) } answers {
            backingMap[firstArg()] ?: secondArg()
        }
        every { prefs.edit() } returns editor

        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any<String>(), any<Int>()) } returns prefs
        return context
    }

    @Test
    fun getCookiesPreservesExpiryAndDomainScope() {
        val store = PersistentCookieStore(createInMemoryContext())
        val url = "https://example.com/".toHttpUrl()
        val now = System.currentTimeMillis()

        val persistentCookie =
            Cookie
                .Builder()
                .name("persistent")
                .value("p1")
                .domain("example.com")
                .path("/")
                .expiresAt(now + 3_600_000L)
                .build()
        val sessionCookie =
            Cookie
                .Builder()
                .name("session")
                .value("s1")
                .hostOnlyDomain("example.com")
                .path("/")
                .build()
        val maxDateCookie =
            Cookie
                .Builder()
                .name("max_date")
                .value("m1")
                .domain("example.com")
                .path("/")
                .expiresAt(Long.MAX_VALUE)
                .build()
        val expiredCookie =
            Cookie
                .Builder()
                .name("expired")
                .value("e1")
                .domain("example.com")
                .path("/")
                .expiresAt(now - 10_000L)
                .build()

        store.addAll(url, listOf(persistentCookie, sessionCookie, maxDateCookie, expiredCookie))

        val cookiesByName = store.cookies.associateBy { it.name }

        val persistent = cookiesByName.getValue("persistent")
        assertEquals(".example.com", persistent.domain)
        assertTrue(persistent.maxAge > 0L)

        val session = cookiesByName.getValue("session")
        assertEquals("example.com", session.domain)
        assertEquals(-1L, session.maxAge)

        val maxDate = cookiesByName.getValue("max_date")
        assertEquals(".example.com", maxDate.domain)
        assertEquals(-1L, maxDate.maxAge)

        val expired = cookiesByName.getValue("expired")
        assertEquals(0L, expired.maxAge)
    }
}
