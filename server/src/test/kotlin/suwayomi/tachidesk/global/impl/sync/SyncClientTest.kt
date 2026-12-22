package suwayomi.tachidesk.global.impl.sync

import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import okhttp3.CookieJar
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SyncClientTest : ApplicationTest() {
    private val base = Injekt.get<NetworkHelper>().client
    private val client = buildSyncClient(base)

    @Test
    fun `the app client carries what the sync client has to drop`() {
        assertNotNull(base.cache)
        assertTrue(base.callTimeoutMillis > 0)
        assertTrue(base.interceptors.any { it is UserAgentInterceptor })
        assertTrue(base.interceptors.any { it is CloudflareInterceptor })
    }

    @Test
    fun `the sync client waits 30 seconds to connect, 60 to write and 5 minutes to read, with no call limit`() {
        assertEquals(30_000, client.connectTimeoutMillis)
        assertEquals(60_000, client.writeTimeoutMillis)
        assertEquals(300_000, client.readTimeoutMillis)
        assertEquals(0, client.callTimeoutMillis)
    }

    @Test
    fun `the sync client has no cache, no browser identity, no cloudflare solver and no cookies`() {
        assertNull(client.cache)
        assertFalse(client.interceptors.any { it is UserAgentInterceptor || it is CloudflareInterceptor })
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
    }

    @Test
    fun `the sync client never follows a redirect, so the token stays on the configured host`() {
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test
    fun `the sync client shares the connection pool and dispatcher of the app client`() {
        assertSame(base.connectionPool, client.connectionPool)
        assertSame(base.dispatcher, client.dispatcher)
    }
}
