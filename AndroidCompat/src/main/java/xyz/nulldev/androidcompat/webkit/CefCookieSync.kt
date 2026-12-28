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

internal object CefCookieSync {
    private const val TAG = "CefCookieSync"

    private fun isCefReady(): Boolean = CefHelper.cefApp.value.getOrNull() != null

    private fun defaultCookieStore(): CookieStore? = (CookieHandler.getDefault() as? java.net.CookieManager)?.cookieStore

    fun setOrDeleteInCef(
        url: String,
        cookie: HttpCookie,
    ) {
        if (!isCefReady()) return
        val normalizedUrl = normalizeUrl(url)
        runCatching {
            val manager = CefCookieManager.getGlobalManager() ?: return
            if (cookie.maxAge == 0L || cookie.maxAge < -1L) {
                manager.deleteCookies(normalizedUrl, cookie.name)
                return
            }
            val uri = URI(normalizedUrl)
            val domain = cookie.domain ?: uri.host ?: return
            val hasExpires = cookie.maxAge > 0L
            val expiresAt =
                if (hasExpires) {
                    Date(System.currentTimeMillis() + cookie.maxAge * 1000L)
                } else {
                    Date(Long.MAX_VALUE)
                }
            val cefCookie =
                CefCookie(
                    cookie.name,
                    cookie.value,
                    domain,
                    cookie.path ?: "/",
                    cookie.secure,
                    cookie.isHttpOnly,
                    Date(),
                    null,
                    hasExpires,
                    expiresAt,
                )
            manager.setCookie(normalizedUrl, cefCookie)
        }.onFailure {
            Log.w(TAG, "Failed to sync cookie ${cookie.name} to CEF", it)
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
