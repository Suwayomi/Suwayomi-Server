package xyz.nulldev.androidcompat.webkit

import android.util.Log
import org.cef.network.CefCookie
import org.cef.network.CefCookieManager
import java.net.CookieHandler
import java.net.CookieStore
import java.net.HttpCookie
import java.net.URI
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

object CefCookieSync {
    private const val TAG = "CefCookieSync"
    private const val MAX_COOKIE_DATE = 253402300799999L // okhttp3.internal.http.MAX_DATE

    private fun isCefReady(): Boolean = CefHelper.cefApp.value.getOrNull() != null

    private fun defaultCookieStore(): CookieStore? = (CookieHandler.getDefault() as? java.net.CookieManager)?.cookieStore

    fun setOrDeleteInCef(
        url: String,
        cookie: HttpCookie,
    ) {
        if (!isCefReady()) return
        runCatching {
            val manager = CefCookieManager.getGlobalManager() ?: return
            setOrDeleteInCef(url, cookie, manager)
        }.onFailure {
            Log.w(TAG, "Failed to sync cookie ${cookie.name} to CEF", it)
        }
    }

    private fun setOrDeleteInCef(
        url: String,
        cookie: HttpCookie,
        manager: CefCookieManager,
    ) {
        val normalizedUrl = normalizeUrl(url)
        if (cookie.maxAge == 0L || cookie.maxAge < -1L) {
            manager.deleteCookies(normalizedUrl, cookie.name)
            return
        }
        val cefCookie = cookie.toCefCookie(URI(normalizedUrl).host) ?: return
        manager.setCookie(normalizedUrl, cefCookie)
    }

    fun loadAllToCef(cookieStore: CookieStore? = defaultCookieStore()) {
        if (!isCefReady() || cookieStore == null) return
        val manager =
            runCatching { CefCookieManager.getGlobalManager() }
                .onFailure { Log.w(TAG, "Failed to access CEF cookie manager", it) }
                .getOrNull() ?: return
        for (cookie in cookieStore.cookies) {
            runCatching {
                val host = cookie.domain?.removePrefix(".")
                if (host.isNullOrBlank()) return@runCatching
                setOrDeleteInCef("https://$host", cookie, manager)
            }.onFailure {
                Log.w(TAG, "Failed to load cookie ${cookie.name} into CEF", it)
            }
        }
    }

    fun deleteAllFromCef() {
        if (!isCefReady()) return
        runCatching {
            CefCookieManager.getGlobalManager()?.deleteCookies("", "")
        }.onFailure {
            Log.w(TAG, "Failed to clear CEF cookies", it)
        }
    }

    fun flushAllFromCefAsync(cookieStore: CookieStore? = defaultCookieStore()) {
        if (!isCefReady() || cookieStore == null) return
        runCatching {
            CefCookieManager.getGlobalManager()?.visitAllCookies { cookie, _, _, _ ->
                storeCefCookie(cookieStore, cookie)
                true
            }
        }.onFailure {
            Log.w(TAG, "Failed to flush cookies from CEF", it)
        }
    }

    fun flushAllFromCef(
        cookieStore: CookieStore? = defaultCookieStore(),
        timeoutMs: Long = 200L,
    ) {
        if (!isCefReady() || cookieStore == null) return
        val done = CompletableFuture<Unit>()
        runCatching {
            val queued =
                CefCookieManager.getGlobalManager()?.visitAllCookies { cookie, count, total, _ ->
                    storeCefCookie(cookieStore, cookie)
                    if (count + 1 >= total) {
                        done.complete(Unit)
                    }
                    true
                } ?: false
            if (queued) {
                runCatching { done.get(timeoutMs, TimeUnit.MILLISECONDS) }
            }
        }.onFailure {
            Log.w(TAG, "Failed to flush cookies from CEF", it)
        }
    }

    fun syncUrlFromCef(
        url: String,
        cookieStore: CookieStore? = defaultCookieStore(),
        timeoutMs: Long = 100L,
    ) {
        if (!isCefReady() || cookieStore == null) return
        val normalizedUrl = normalizeUrl(url)
        val done = CompletableFuture<Unit>()
        runCatching {
            val queued =
                CefCookieManager.getGlobalManager()?.visitUrlCookies(normalizedUrl, true) { cookie, count, total, _ ->
                    storeCefCookie(cookieStore, cookie)
                    if (count + 1 >= total) {
                        done.complete(Unit)
                    }
                    true
                } ?: false
            if (queued) {
                runCatching { done.get(timeoutMs, TimeUnit.MILLISECONDS) }
            }
        }.onFailure {
            Log.w(TAG, "Failed to sync URL cookies from CEF for $normalizedUrl", it)
        }
    }

    private fun storeCefCookie(
        cookieStore: CookieStore,
        cookie: CefCookie,
    ) {
        runCatching {
            val host = cookie.domain.removePrefix(".")
            if (host.isBlank()) return
            val httpCookie = cookie.toHttpCookie()
            cookieStore.add(URI("https://$host"), httpCookie)
        }.onFailure {
            Log.w(TAG, "Failed to store CEF cookie ${cookie.name}", it)
        }
    }

    private fun normalizeUrl(url: String): String =
        if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
            url
        } else {
            "https://$url"
        }

    internal fun HttpCookie.toCefCookie(fallbackHost: String?): CefCookie? {
        val resolvedDomain = domain ?: fallbackHost ?: return null
        val now = System.currentTimeMillis()
        val hasExpires = maxAge > 0L
        val expiresAt =
            if (hasExpires) {
                val maxRemainingSec = ((MAX_COOKIE_DATE - now) / 1000L).coerceAtLeast(0L)
                Date(now + maxAge.coerceAtMost(maxRemainingSec) * 1000L)
            } else {
                Date(MAX_COOKIE_DATE)
            }
        return CefCookie(
            name,
            value,
            resolvedDomain,
            path ?: "/",
            secure,
            isHttpOnly,
            Date(now),
            null,
            hasExpires,
            expiresAt,
        )
    }

    internal fun CefCookie.toHttpCookie(): HttpCookie =
        HttpCookie(name, value).apply {
            domain = this@toHttpCookie.domain
            path = if (this@toHttpCookie.path.startsWith('/')) this@toHttpCookie.path else "/${this@toHttpCookie.path}"
            secure = this@toHttpCookie.secure
            isHttpOnly = this@toHttpCookie.httponly
            maxAge =
                if (this@toHttpCookie.hasExpires && this@toHttpCookie.expires != null) {
                    val remainingSec = (this@toHttpCookie.expires.time - System.currentTimeMillis()) / 1000L
                    if (remainingSec <= 0L) 0L else remainingSec
                } else {
                    -1L
                }
        }
}
