package suwayomi.tachidesk.global.impl.sync

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException
import java.util.Collections
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

internal class FakeSyncServer private constructor(
    private val respond: (Request) -> Response,
) {
    constructor(vararg replies: (Request) -> Response) : this(queueing(replies.toList()))

    val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf())
    val bodies: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())
    val callTimeouts: MutableList<Duration> = Collections.synchronizedList(mutableListOf())

    val client: OkHttpClient =
        OkHttpClient
            .Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requests += request
                callTimeouts +=
                    chain
                        .call()
                        .timeout()
                        .timeoutNanos()
                        .nanoseconds
                bodies +=
                    request.body?.let { Buffer().also { buffer -> it.writeTo(buffer) }.readByteArray() }
                        ?: ByteArray(0)
                respond(request)
            }.build()

    companion object {
        fun routing(respond: (Request) -> Response) = FakeSyncServer(respond)

        private fun queueing(replies: List<(Request) -> Response>): (Request) -> Response {
            val queue = ArrayDeque(replies)
            return { request -> queue.removeFirst()(request) }
        }

        fun reply(
            code: Int,
            body: ByteArray = ByteArray(0),
            headers: Map<String, String> = emptyMap(),
        ): (Request) -> Response =
            { request ->
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("status $code")
                    .apply { headers.forEach { (name, value) -> addHeader(name, value) } }
                    .body(body.toResponseBody())
                    .build()
            }

        fun reply(
            code: Int,
            body: String,
            headers: Map<String, String> = emptyMap(),
        ) = reply(code, body.toByteArray(), headers)

        fun drop(): (Request) -> Response = { throw IOException("connection reset") }

        fun fail(cause: Throwable): (Request) -> Response = { throw IOException("failed", cause) }
    }
}
