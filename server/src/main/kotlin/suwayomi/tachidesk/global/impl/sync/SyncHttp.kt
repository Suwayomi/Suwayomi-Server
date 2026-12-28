package suwayomi.tachidesk.global.impl.sync

import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.network.interceptor.UserAgentInterceptor
import io.javalin.http.HttpStatus
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.net.ProxySelector
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val CONNECT_TIMEOUT = 30.seconds
private val WRITE_TIMEOUT = 60.seconds
private val READ_TIMEOUT = 5.minutes

private val SUCCESS_CODES = 200..299
private val REDIRECT_CODES = 300..399
private val SERVER_ERROR_CODES = 500..599

internal const val ERROR_PREVIEW_LENGTH = 200
internal const val BODY_LIMIT_BYTES = 64L * 1024
internal const val ANSWER_LIMIT_BYTES = 512L * 1024 * 1024
internal val RETRY_DELAYS = listOf(5.seconds, 20.seconds)

/** OkHttp strips only `Authorization` on a cross-host redirect, so redirects stay off to keep `X-API-Token` on the configured host. */
internal fun buildSyncClient(base: OkHttpClient): OkHttpClient =
    base
        .newBuilder()
        .apply { interceptors().removeAll { it is UserAgentInterceptor || it is CloudflareInterceptor } }
        .proxySelector(ProxySelector.getDefault())
        .cache(null)
        .cookieJar(CookieJar.NO_COOKIES)
        .callTimeout(Duration.ZERO)
        .connectTimeout(CONNECT_TIMEOUT)
        .writeTimeout(WRITE_TIMEOUT)
        .readTimeout(READ_TIMEOUT)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

internal object SyncHttpClient {
    val shared: OkHttpClient by lazy { buildSyncClient(Injekt.get<NetworkHelper>().client) }
}

internal class HttpAnswer(
    val code: Int,
    val headers: Headers,
    val body: ByteArray,
) {
    val isSuccessful: Boolean get() = code in SUCCESS_CODES
    val isServerError: Boolean get() = code in SERVER_ERROR_CODES
    val isRedirect: Boolean get() = code in REDIRECT_CODES && code != HttpStatus.NOT_MODIFIED.code

    fun text(): String = body.decodeToString()

    fun preview(): String = text().take(ERROR_PREVIEW_LENGTH)
}

internal fun Throwable.causedByOutOfMemory(): Boolean = generateSequence(this) { it.cause }.any { it is OutOfMemoryError }

internal class RetryingHttp(
    private val client: OkHttpClient,
    private val delays: List<Duration> = RETRY_DELAYS,
    private val answerLimit: Long = ANSWER_LIMIT_BYTES,
    private val pause: suspend (Duration) -> Unit = { delay(it) },
) {
    suspend fun send(
        request: Request,
        callTimeout: Duration? = null,
        truncateAt: Long? = null,
        onHeaders: (() -> Unit)? = null,
    ): HttpAnswer {
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val answer =
                try {
                    sendOnce(request, callTimeout, truncateAt, onHeaders)
                } catch (e: IOException) {
                    if (e.causedByOutOfMemory() || retries == delays.size) throw e
                    null
                }
            if (answer != null && (!answer.isServerError || retries == delays.size)) return answer
            pause(delays[retries++])
        }
    }

    suspend fun sendOnce(
        request: Request,
        callTimeout: Duration? = null,
        truncateAt: Long? = null,
        onHeaders: (() -> Unit)? = null,
    ): HttpAnswer {
        val call = client.newCall(request)
        callTimeout?.let { call.timeout().timeout(it.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
        return call.await().use { response ->
            if (response.isSuccessful) onHeaders?.invoke()
            val limit = if (response.isSuccessful) truncateAt else BODY_LIMIT_BYTES
            val body = if (limit == null) readWithinAnswerLimit(response) else response.peekBody(limit).bytes()
            HttpAnswer(response.code, response.headers, body)
        }
    }

    private fun readWithinAnswerLimit(response: Response): ByteArray {
        val source = response.body.source()
        source.request(answerLimit + 1)
        if (source.buffer.size > answerLimit) throw SyncYomiException(ANSWER_TOO_LARGE_MESSAGE)
        return source.readByteArray()
    }
}
