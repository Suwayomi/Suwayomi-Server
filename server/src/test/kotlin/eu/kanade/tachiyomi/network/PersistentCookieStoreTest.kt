package eu.kanade.tachiyomi.network

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.HttpCookie
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PersistentCookieStoreTest {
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
    fun maxAgeZeroDeletesExistingCookieAndIsNotReturned() {
        val store = PersistentCookieStore(createInMemoryContext())
        val uri = URI("https://batcave.biz/")
        val url = "https://batcave.biz/".toHttpUrl()

        HttpCookie.parse("__guard_trust=valid_token; Max-Age=3600; Path=/").forEach {
            store.add(uri, it)
        }
        assertEquals(listOf("__guard_trust=valid_token"), store.get(url).map { "${it.name}=${it.value}" })

        HttpCookie.parse("__guard_trust=; Max-Age=0; Path=/").forEach {
            store.add(uri, it)
        }
        assertTrue(store.get(url).isEmpty())
        assertTrue(store.get(uri).isEmpty())
        assertTrue(store.getStoredCookies().isEmpty())
    }

    @Test
    fun maxAgeZeroWithoutExistingCookieDoesNotInsertEmptyCookie() {
        val store = PersistentCookieStore(createInMemoryContext())
        val uri = URI("https://batcave.biz/")
        val url = "https://batcave.biz/".toHttpUrl()

        HttpCookie.parse("__guard_trust=; Max-Age=0; Path=/").forEach {
            store.add(uri, it)
        }

        assertTrue(store.get(url).isEmpty())
        assertTrue(store.get(uri).isEmpty())
        assertTrue(store.getCookies().isEmpty())
    }

    @Test
    fun expiredOkHttpCookiesAreRemovedAndFilteredOut() {
        val store = PersistentCookieStore(createInMemoryContext())
        val url = "https://batcave.biz/".toHttpUrl()

        val activeCookie =
            Cookie
                .Builder()
                .name("session")
                .value("abc")
                .domain("batcave.biz")
                .path("/")
                .expiresAt(System.currentTimeMillis() + 60_000L)
                .build()
        store.addAll(url, listOf(activeCookie))
        assertEquals(1, store.get(url).size)

        val expiredCookie =
            Cookie
                .Builder()
                .name("session")
                .value("")
                .domain("batcave.biz")
                .path("/")
                .expiresAt(System.currentTimeMillis() - 1_000L)
                .build()
        store.addAll(url, listOf(expiredCookie))
        assertTrue(store.get(url).isEmpty())
        assertTrue(store.getStoredCookies().isEmpty())
    }
}
