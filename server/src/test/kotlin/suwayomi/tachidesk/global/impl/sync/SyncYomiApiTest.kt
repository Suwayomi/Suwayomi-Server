package suwayomi.tachidesk.global.impl.sync

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import okio.Buffer
import okio.GzipSource
import okio.buffer
import suwayomi.tachidesk.global.impl.sync.FakeSyncServer.Companion.drop
import suwayomi.tachidesk.global.impl.sync.FakeSyncServer.Companion.reply
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupCategory
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class SyncYomiApiTest {
    private val paused = mutableListOf<Duration>()

    private fun api(
        server: FakeSyncServer,
        apiKey: String = "secret",
    ) = SyncYomiApi(
        http = RetryingHttp(server.client, listOf(5.seconds, 20.seconds)) { paused += it },
        host = "http://sync.example",
        apiKey = apiKey,
        deviceId = "device-1",
        deviceName = "Suwayomi Server",
        protoBuf = ProtoBuf,
        json = Json { ignoreUnknownKeys = true },
    )

    private fun backup(vararg urls: String) =
        Backup(
            backupManga = urls.map { BackupManga(source = 1, url = it, title = it) },
            backupCategories = listOf(BackupCategory(name = "Reading", order = 1)),
        )

    private fun encoded(backup: Backup) = ProtoBuf.encodeToByteArray(Backup.serializer(), backup)

    private fun uploaded(bytes: ByteArray): Backup {
        val plain = GzipSource(Buffer().write(bytes)).buffer().readByteArray()
        return ProtoBuf.decodeFromByteArray(Backup.serializer(), plain)
    }

    private fun answerHeaders(
        cursor: Long = 10,
        vararg extra: Pair<String, String>,
    ) = mapOf("X-Sync-Cursor" to cursor.toString()) + extra

    private suspend fun SyncYomiApi.deltaMerge() = merge(MergeRequest(backup(), cursor = 1, full = false))

    @Test
    fun `a delta merge sends the cursor`() =
        runTest {
            val server = FakeSyncServer(reply(200, encoded(backup()), answerHeaders()))

            api(server).merge(MergeRequest(backup("/a"), cursor = 7, full = false))

            val request = server.requests.single()
            assertEquals("7", request.headers["X-Sync-Cursor"])
            assertEquals("false", request.headers["X-Sync-Full"])
            assertNull(request.headers["X-Sync-Deleted-Categories"])
            assertEquals("gzip", request.headers["Content-Encoding"])
            assertEquals("secret", request.headers["X-API-Token"])
            assertEquals("device-1", request.headers["X-Device-ID"])
            assertEquals("Suwayomi Server", request.headers["X-Device-Name"])
            assertEquals("http://sync.example/api/sync/v2/merge", request.url.toString())
        }

    @Test
    fun `a full merge declares the full upload and the deleted categories`() =
        runTest {
            val server = FakeSyncServer(reply(200, encoded(backup()), answerHeaders()))

            api(server).merge(
                MergeRequest(
                    backup = backup("/a", "/b"),
                    cursor = 77,
                    full = true,
                    deletedCategories = setOf("5", "9"),
                ),
            )

            val request = server.requests.single()
            assertEquals("true", request.headers["X-Sync-Full"])
            assertEquals("77", request.headers["X-Sync-Cursor"])
            assertEquals("5,9", request.headers["X-Sync-Deleted-Categories"])
            assertEquals(listOf("/a", "/b"), uploaded(server.bodies.single()).backupManga.map { it.url })
        }

    @Test
    fun `a merge names the known fields and trackers only when it is given them`() =
        runTest {
            val server =
                FakeSyncServer(
                    reply(200, encoded(backup()), answerHeaders()),
                    reply(200, encoded(backup()), answerHeaders()),
                )

            api(server).merge(
                MergeRequest(backup(), cursor = 1, full = false, knownFields = "manga=1-5;chapter=1-3", knownTrackers = "1-5,7"),
            )
            api(server).deltaMerge()

            assertEquals(listOf("manga=1-5;chapter=1-3", null), server.requests.map { it.headers[KNOWN_FIELDS_HEADER] })
            assertEquals(listOf("1-5,7", null), server.requests.map { it.headers[KNOWN_TRACKERS_HEADER] })
        }

    @Test
    fun `the features of a server are read from its capabilities`() =
        runTest {
            val server =
                FakeSyncServer(
                    reply(200, """{"features":["known-fields","known-trackers"],"knownFields":{"kinds":["manga","chapter"]}}"""),
                    reply(404),
                )

            val read = api(server).features()
            val absent = api(server).features()

            assertEquals(setOf("manga", "chapter"), read?.keptKinds)
            assertEquals(true, read?.mergesTrackers)
            assertEquals(emptySet(), absent?.keptKinds)
            assertEquals(false, absent?.mergesTrackers)
            assertEquals(
                listOf("http://sync.example/api/sync/v2/capabilities", "http://sync.example/api/sync/v2/capabilities"),
                server.requests.map { it.url.toString() },
            )
        }

    @Test
    fun `capabilities that cannot be read are not taken for a server without the feature`() =
        runTest {
            val known = """{"features":["known-fields"],"knownFields":{"kinds":["manga"]}}"""
            val server =
                FakeSyncServer(
                    reply(500),
                    reply(500),
                    reply(500),
                    reply(403),
                    reply(200, "not json"),
                    reply(200, known + " ".repeat(BODY_LIMIT_BYTES.toInt())),
                )

            assertNull(api(server).features())
            assertNull(api(server).features())
            assertNull(api(server).features())
            assertNull(api(server).features())
            assertEquals(6, server.requests.size)
        }

    @Test
    fun `the answer carries the cursor and the flags`() =
        runTest {
            val server =
                FakeSyncServer(
                    reply(
                        200,
                        encoded(backup("/remote")),
                        answerHeaders(
                            cursor = 42,
                            "X-Sync-Changed" to "false",
                            "X-Sync-Full-Requested" to "true",
                        ),
                    ),
                )

            val answer = api(server).merge(MergeRequest(backup(), cursor = 1, full = true))

            assertEquals(42, answer.cursor)
            assertFalse(answer.changed)
            assertTrue(answer.fullRequested)
            assertEquals(listOf("/remote"), answer.backup.backupManga.map { it.url })
        }

    @Test
    fun `an answer without a cursor is rejected`() =
        runTest {
            val server = FakeSyncServer(reply(200, encoded(backup())))

            val failure = runCatching { api(server).deltaMerge() }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
        }

    @Test
    fun `a 413 names the server setting and is not retried`() =
        runTest {
            val server = FakeSyncServer(reply(413, "too big"))

            val failure = runCatching { api(server).deltaMerge() }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
            assertEquals(413, failure.code)
            assertEquals(PAYLOAD_TOO_LARGE_MESSAGE, failure.message)
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `a 400 fails with the code and the body and is not retried`() =
        runTest {
            val server = FakeSyncServer(reply(400, "bad request"))

            val failure = runCatching { api(server).deltaMerge() }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
            assertEquals(400, failure.code)
            assertTrue(failure.message.orEmpty().contains("bad request"))
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `a merge that keeps failing with 500 is tried three times`() =
        runTest {
            val server = FakeSyncServer(reply(500), reply(500), reply(500, "broken"))

            val failure = runCatching { api(server).deltaMerge() }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
            assertEquals(500, failure.code)
            assertEquals(3, server.requests.size)
            assertEquals(listOf(5.seconds, 20.seconds), paused)
        }

    @Test
    fun `a merge that drops once is repeated with the same request`() =
        runTest {
            val server = FakeSyncServer(drop(), reply(200, encoded(backup()), answerHeaders(cursor = 5)))

            val answer = api(server).merge(MergeRequest(backup("/a"), cursor = 3, full = false))

            assertEquals(5, answer.cursor)
            assertEquals(2, server.requests.size)
            assertEquals(server.bodies[0].toList(), server.bodies[1].toList())
            assertEquals("3", server.requests[1].headers["X-Sync-Cursor"])
        }

    @Test
    fun `a server that answers the capabilities supports v2`() =
        runTest {
            val server = FakeSyncServer(reply(200, """{"version":2}"""))

            val capabilities = api(server).capabilities()

            assertTrue(capabilities.supportsV2)
            assertEquals(
                "http://sync.example/api/sync/v2/capabilities",
                server.requests
                    .single()
                    .url
                    .toString(),
            )
        }

    @Test
    fun `an old server answers 404 and has no v2`() =
        runTest {
            val server = FakeSyncServer(reply(404))

            val capabilities = api(server).capabilities()

            assertFalse(capabilities.supportsV2)
        }

    @Test
    fun `the capabilities are read again after a server error`() =
        runTest {
            val server = FakeSyncServer(reply(502), reply(200, """{"version":2}"""))

            val capabilities = api(server).capabilities()

            assertTrue(capabilities.supportsV2)
            assertEquals(2, server.requests.size)
        }

    @Test
    fun `capabilities that keep failing raise an error`() =
        runTest {
            val server = FakeSyncServer(reply(503), reply(503), reply(503))

            val failure = runCatching { api(server).capabilities() }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
            assertEquals(3, server.requests.size)
        }

    @Test
    fun `a merge redirected elsewhere fails without naming the target`() =
        runTest {
            val server = FakeSyncServer(reply(302, "", mapOf("Location" to "https://evil.example/steal")))

            val failure = runCatching { api(server).deltaMerge() }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
            assertEquals(302, failure.code)
            assertEquals(REDIRECT_MESSAGE, failure.message)
            assertFalse(failure.message.orEmpty().contains("evil.example"))
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `capabilities redirected elsewhere fail with the same message`() =
        runTest {
            val server = FakeSyncServer(reply(301, "", mapOf("Location" to "https://evil.example/")))

            val failure = runCatching { api(server).capabilities() }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
            assertEquals(REDIRECT_MESSAGE, failure.message)
        }

    @Test
    fun `an error shows its code and at most 200 characters of the body`() =
        runTest {
            val server = FakeSyncServer(reply(400, "e".repeat(5_000)))

            val failure = runCatching { api(server).deltaMerge() }.exceptionOrNull()

            assertEquals("Failed to sync: 400 " + "e".repeat(200), failure?.message)
        }

    @Test
    fun `an api key with a stray newline is trimmed before it is sent`() =
        runTest {
            val server = FakeSyncServer(reply(200, encoded(backup()), answerHeaders()))

            api(server, apiKey = "  secret\n").deltaMerge()

            assertEquals("secret", server.requests.single().headers["X-API-Token"])
        }

    @Test
    fun `an api key that cannot be a header fails without repeating the key`() =
        runTest {
            val server = FakeSyncServer(reply(200))

            val failure = runCatching { api(server, apiKey = "to\u0000ken").capabilities() }.exceptionOrNull()

            assertEquals(INVALID_HEADER_MESSAGE, failure?.message)
            assertFalse(failure?.message.orEmpty().contains("to\u0000ken"))
            assertTrue(server.requests.isEmpty())
        }

    @Test
    fun `only the fixed size calls carry a call timeout`() =
        runTest {
            val server =
                FakeSyncServer(
                    reply(200, encoded(backup()), answerHeaders()),
                    reply(200, "{}"),
                    reply(200, "{}"),
                    reply(200),
                    reply(200, encoded(backup()), mapOf("ETag" to "e")),
                    reply(200, "", mapOf("ETag" to "e")),
                )
            val api = api(server)

            api.deltaMerge()
            api.capabilities()
            api.postDeletedChapters(listOf("1|/m\u001f/c"))
            api.postEvent("{}")
            api.pullContent(ifNoneMatch = "")
            api.pushContent(BackupRequestBody(backup(), ProtoBuf, gzip = true), ifMatch = "")

            assertEquals(
                listOf(Duration.ZERO, 60.seconds, Duration.ZERO, 10.seconds, Duration.ZERO, Duration.ZERO),
                server.callTimeouts,
            )
        }

    @Test
    fun `a v1 pull sends the etag it holds and hands back the answer`() =
        runTest {
            val server = FakeSyncServer(reply(304))

            val answer = api(server).pullContent(ifNoneMatch = "etag-1")

            assertEquals(304, answer.code)
            val request = server.requests.single()
            assertEquals("etag-1", request.headers["If-None-Match"])
            assertEquals("http://sync.example/api/sync/content", request.url.toString())
            assertEquals("secret", request.headers["X-API-Token"])
        }

    @Test
    fun `a v1 pull without an etag sends no condition`() =
        runTest {
            val server = FakeSyncServer(reply(404))

            val answer = api(server).pullContent(ifNoneMatch = "")

            assertEquals(404, answer.code)
            assertNull(server.requests.single().headers["If-None-Match"])
        }

    @Test
    fun `a v1 push is conditional on the etag and carries the gzipped library`() =
        runTest {
            val server = FakeSyncServer(reply(412))

            val answer = api(server).pushContent(BackupRequestBody(backup("/a"), ProtoBuf, gzip = true), ifMatch = "etag-1")

            assertEquals(412, answer.code)
            val request = server.requests.single()
            assertEquals("PUT", request.method)
            assertEquals("etag-1", request.headers["If-Match"])
            assertEquals("gzip", request.headers["Content-Encoding"])
            assertEquals(listOf("/a"), uploaded(server.bodies.single()).backupManga.map { it.url })
        }

    @Test
    fun `a v1 call redirected elsewhere fails with the same fixed message`() =
        runTest {
            val server =
                FakeSyncServer(
                    reply(302, "<a href=evil>moved</a>", mapOf("Location" to "https://evil.example/")),
                    reply(307, "moved", mapOf("Location" to "https://evil.example/")),
                )
            val api = api(server)

            val pull = runCatching { api.pullContent(ifNoneMatch = "") }.exceptionOrNull()
            val push =
                runCatching { api.pushContent(BackupRequestBody(backup(), ProtoBuf, gzip = true), ifMatch = "") }
                    .exceptionOrNull()

            assertEquals(REDIRECT_MESSAGE, pull?.message)
            assertEquals(REDIRECT_MESSAGE, push?.message)
        }

    @Test
    fun `deleted chapters are posted as a list and acknowledged on success`() =
        runTest {
            val server = FakeSyncServer(reply(200, """{"acknowledged":1}"""))

            val answer = api(server).postDeletedChapters(listOf("1|/m\u001f/c"))

            assertTrue(answer.isSuccessful)
            val request = server.requests.single()
            assertEquals("http://sync.example/api/sync/v2/deletions", request.url.toString())
            assertEquals("""{"deletedChapters":["1|/m\u001f/c"]}""", server.bodies.single().decodeToString())
        }

    @Test
    fun `deleted chapters the server refused are not acknowledged and a client error is not retried`() =
        runTest {
            val server = FakeSyncServer(reply(404))

            assertEquals(404, api(server).postDeletedChapters(listOf("k")).code)
            assertEquals(1, server.requests.size)
        }

    @Test
    fun `deleted chapters are retried after a server error`() =
        runTest {
            val server = FakeSyncServer(reply(500), reply(200, "{}"))

            assertTrue(api(server).postDeletedChapters(listOf("k")).isSuccessful)
            assertEquals(2, server.requests.size)
        }
}
