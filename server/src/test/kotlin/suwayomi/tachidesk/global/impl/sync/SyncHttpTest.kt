package suwayomi.tachidesk.global.impl.sync

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.GET
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import suwayomi.tachidesk.global.impl.sync.FakeSyncServer.Companion.drop
import suwayomi.tachidesk.global.impl.sync.FakeSyncServer.Companion.fail
import suwayomi.tachidesk.global.impl.sync.FakeSyncServer.Companion.reply
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class SyncHttpTest {
    private val request = GET("http://sync.example/api/sync/v2/capabilities")
    private val paused = mutableListOf<Duration>()

    private fun http(server: FakeSyncServer) =
        RetryingHttp(
            client = server.client,
            delays = listOf(5.seconds, 20.seconds),
            pause = { paused += it },
        )

    @Test
    fun `a dropped connection is retried once and succeeds`() =
        runTest {
            val server = FakeSyncServer(drop(), reply(200, "ok"))

            val answer = http(server).send(request)

            assertEquals(200, answer.code)
            assertEquals("ok", answer.text())
            assertEquals(2, server.requests.size)
            assertEquals(listOf(5.seconds), paused)
        }

    @Test
    fun `a server error is retried with growing delays and the last answer is returned`() =
        runTest {
            val server = FakeSyncServer(reply(500), reply(502), reply(503, "down"))

            val answer = http(server).send(request)

            assertEquals(503, answer.code)
            assertEquals("down", answer.text())
            assertEquals(3, server.requests.size)
            assertEquals(listOf(5.seconds, 20.seconds), paused)
        }

    @Test
    fun `a request that keeps dropping fails after three attempts`() =
        runTest {
            val server = FakeSyncServer(drop(), drop(), drop())

            val failure = runCatching { http(server).send(request) }.exceptionOrNull()

            assertIs<IOException>(failure)
            assertEquals(3, server.requests.size)
            assertEquals(listOf(5.seconds, 20.seconds), paused)
        }

    @Test
    fun `a client error is not retried`() =
        runTest {
            val server = FakeSyncServer(reply(400, "bad"))

            val answer = http(server).send(request)

            assertEquals(400, answer.code)
            assertEquals(1, server.requests.size)
            assertTrue(paused.isEmpty())
        }

    @Test
    fun `a payload too large answer is not retried`() =
        runTest {
            val server = FakeSyncServer(reply(413))

            val answer = http(server).send(request)

            assertEquals(413, answer.code)
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `cancelling during the delay stops the retries`() =
        runTest {
            val server = FakeSyncServer(drop(), reply(200))
            lateinit var job: Job
            val cancelling = RetryingHttp(server.client, listOf(5.seconds, 20.seconds)) { job.cancel() }

            job = launch { cancelling.send(request) }
            job.join()

            assertTrue(job.isCancelled)
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `an out of memory failure is not retried`() =
        runTest {
            val server = FakeSyncServer(fail(OutOfMemoryError()), reply(200))

            val failure = runCatching { http(server).send(request) }.exceptionOrNull()

            assertIs<IOException>(failure)
            assertEquals(1, server.requests.size)
            assertTrue(paused.isEmpty())
        }

    @Test
    fun `the call is limited to the timeout it is sent with`() =
        runTest {
            val server = FakeSyncServer(reply(200))

            http(server).send(request, callTimeout = 2.minutes)

            assertEquals(listOf(2.minutes), server.callTimeouts)
        }

    @Test
    fun `a call sent without a timeout is not limited as a whole`() =
        runTest {
            val server = FakeSyncServer(reply(200))

            http(server).send(request)

            assertEquals(listOf(Duration.ZERO), server.callTimeouts)
        }

    @Test
    fun `sending once does not retry a server error`() =
        runTest {
            val server = FakeSyncServer(reply(500), reply(200))

            val answer = http(server).sendOnce(request)

            assertEquals(500, answer.code)
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `an error body is read up to 64 KiB`() =
        runTest {
            val server = FakeSyncServer(reply(400, ByteArray(200_000) { 'x'.code.toByte() }))

            val answer = http(server).send(request)

            assertEquals(BODY_LIMIT_BYTES.toInt(), answer.body.size)
        }

    @Test
    fun `a capped success body is read up to its limit and an uncapped one in full`() =
        runTest {
            val big = ByteArray(200_000) { 'x'.code.toByte() }
            val server = FakeSyncServer(reply(200, big), reply(200, big))

            val capped = http(server).send(request, truncateAt = BODY_LIMIT_BYTES)
            val whole = http(server).send(request)

            assertEquals(BODY_LIMIT_BYTES.toInt(), capped.body.size)
            assertEquals(200_000, whole.body.size)
        }

    @Test
    fun `an answer bigger than the limit fails with a clear message and is not retried`() =
        runTest {
            val server = FakeSyncServer(reply(200, ByteArray(101)), reply(200))
            val limited = RetryingHttp(server.client, listOf(5.seconds, 20.seconds), answerLimit = 100) { paused += it }

            val failure = runCatching { limited.send(request) }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
            assertEquals(ANSWER_TOO_LARGE_MESSAGE, failure.message)
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `an answer exactly at the limit is read in full`() =
        runTest {
            val server = FakeSyncServer(reply(200, ByteArray(100)))
            val limited = RetryingHttp(server.client, listOf(5.seconds, 20.seconds), answerLimit = 100) { paused += it }

            assertEquals(100, limited.send(request).body.size)
        }

    @Test
    fun `the answer limit counts decompressed bytes`() =
        runTest {
            val compressed =
                ByteArrayOutputStream()
                    .also { out ->
                        GZIPOutputStream(out).use { it.write(ByteArray(100_000)) }
                    }.toByteArray()
            val requestsSeen = AtomicInteger()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.createContext("/") { exchange ->
                requestsSeen.incrementAndGet()
                exchange.responseHeaders.add("Content-Encoding", "gzip")
                exchange.sendResponseHeaders(200, compressed.size.toLong())
                exchange.responseBody.use { it.write(compressed) }
            }
            server.start()
            try {
                assertTrue(compressed.size < 1_000)
                val limited = RetryingHttp(OkHttpClient(), listOf(5.seconds, 20.seconds), answerLimit = 1_000) { paused += it }

                val failure =
                    runCatching { limited.send(GET("http://127.0.0.1:${server.address.port}/")) }.exceptionOrNull()

                assertIs<SyncYomiException>(failure)
                assertEquals(ANSWER_TOO_LARGE_MESSAGE, failure.message)
                assertEquals(1, requestsSeen.get())
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `the headers callback runs before the body is read`() =
        runTest {
            val events = mutableListOf<String>()
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("ok")
                            .body(
                                object : ResponseBody() {
                                    override fun contentType() = null

                                    override fun contentLength() = -1L

                                    override fun source(): BufferedSource {
                                        events += "body"
                                        return Buffer().writeUtf8("x")
                                    }
                                },
                            ).build()
                    }.build()

            RetryingHttp(client).send(request, onHeaders = { events += "headers" })

            assertEquals(listOf("headers", "body"), events.distinct())
        }

    @Test
    fun `the headers callback is not called for an error answer`() =
        runTest {
            val server = FakeSyncServer(reply(500), reply(500), reply(500))
            var calls = 0

            http(server).send(request, onHeaders = { calls++ })

            assertEquals(0, calls)
        }
}
