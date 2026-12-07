package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.impl.sync.FakeSyncServer.Companion.reply
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupCategory
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncYomiSyncServiceTest : ApplicationTest() {
    private var userId = 0
    private val preferences by lazy { Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE) }

    @BeforeEach
    fun setUp() {
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = "service_a"
                        it[UserAccountTable.password] = "password"
                    }.value
            }
        userSettings.set(userId, userConfig.syncYomiEnabled, true)
        userSettings.set(userId, userConfig.syncYomiHost, HOST)
        userSettings.set(userId, userConfig.syncYomiApiKey, "secret")
    }

    @AfterEach
    fun tearDown() {
        SyncYomiSyncService.resetHttp()
        userSettings.resetAll(userId)
        preferences.edit().clear().apply()
        transaction { UserAccountTable.deleteWhere { UserAccountTable.id eq userId } }
    }

    private fun serving(server: FakeSyncServer) {
        SyncYomiSyncService.useHttp(RetryingHttp(server.client, listOf(5.seconds, 20.seconds)) {})
    }

    private suspend fun sync(
        full: Boolean = false,
        data: SyncData = SyncData(Backup()),
        states: MutableList<SyncManager.SyncState> = mutableListOf(),
    ) = SyncYomiSyncService.doSync(userId, data, full, Clock.System.now()) { states += it }

    private fun v1Data() = SyncData(Backup(backupCategories = listOf(BackupCategory(name = "Reading"))))

    private fun serve(vararg overrides: Pair<String, (Request) -> Response>): FakeSyncServer {
        val byPath = overrides.toMap()
        val server =
            FakeSyncServer.routing { request ->
                val path = request.url.encodedPath
                val respond =
                    byPath[path]
                        ?: when (path) {
                            "/api/sync/v2/merge" -> answer()
                            "/api/sync/content" -> if (request.method == "GET") reply(404) else reply(200, "", mapOf("ETag" to "etag-new"))
                            else -> reply(200, "{}")
                        }
                respond(request)
            }
        serving(server)
        return server
    }

    private fun mergeRequests(server: FakeSyncServer) = server.requests.filter { it.url.encodedPath == "/api/sync/v2/merge" }

    private fun answer(vararg headers: Pair<String, String>) =
        reply(200, ProtoBuf.encodeToByteArray(Backup.serializer(), Backup()), mapOf("X-Sync-Cursor" to "9") + headers)

    private fun eventMessages(server: FakeSyncServer) =
        server.requests
            .zip(server.bodies)
            .filter { (request, _) -> request.url.encodedPath == "/api/sync/event" }
            .map { (_, body) -> body.decodeToString() }

    @Test
    fun `a failing merge reports its code and a short body, to the caller and to the event log`() =
        runTest {
            val server =
                FakeSyncServer(
                    reply(200),
                    reply(200, "{}"),
                    reply(200, "{}"),
                    reply(500, "e".repeat(5_000)),
                    reply(500, "e".repeat(5_000)),
                    reply(500, "e".repeat(5_000)),
                    reply(200),
                    reply(200),
                )
            serving(server)

            val failure = runCatching { sync() }.exceptionOrNull()

            val expected = "Failed to sync: 500 " + "e".repeat(200)
            assertEquals(expected, failure?.message)
            assertTrue(eventMessages(server).last().contains(expected))
            assertEquals(3, server.requests.count { it.url.encodedPath == "/api/sync/v2/merge" })
        }

    @Test
    fun `an api key that cannot be sent never shows up in the error or the events`() =
        runTest {
            userSettings.set(userId, userConfig.syncYomiApiKey, "to\u0000ken")
            val server = FakeSyncServer()
            serving(server)

            val failure = runCatching { sync() }.exceptionOrNull()

            assertEquals(INVALID_HEADER_MESSAGE, failure?.message)
            assertTrue(server.requests.isEmpty())
        }

    @Test
    fun `the api key is trimmed when it is read`() =
        runTest {
            userSettings.set(userId, userConfig.syncYomiApiKey, "secret\n")
            val server = FakeSyncServer(reply(200), reply(200, "{}"), reply(200, "{}"), answer(), reply(200))
            serving(server)

            sync()

            assertEquals(setOf("secret"), server.requests.mapNotNull { it.headers["X-API-Token"] }.toSet())
        }

    @Test
    fun `a v1 server that redirects fails with the fixed message and never names the target`() =
        runTest {
            val server =
                FakeSyncServer(
                    reply(200),
                    reply(404),
                    reply(302, "", mapOf("Location" to "https://evil.example/")),
                    reply(200),
                )
            serving(server)

            val failure = runCatching { sync() }.exceptionOrNull()

            assertEquals(REDIRECT_MESSAGE, failure?.message)
            assertFalse(eventMessages(server).joinToString().contains("evil.example"))
        }

    @Test
    fun `a merge answer stores its cursor and the full sync request of the server`() =
        runTest {
            val server =
                FakeSyncServer(
                    reply(200),
                    reply(200, "{}"),
                    reply(200, "{}"),
                    answer("X-Sync-Full-Requested" to "true"),
                    reply(200),
                )
            serving(server)

            sync()

            assertEquals(9, SyncYomiSyncService.syncCursor(userId))
            assertTrue(preferences.getBoolean("full_sync_requested_$userId", false))
        }

    @Test
    fun `the capabilities are read once per host`() =
        runTest {
            val server = FakeSyncServer(reply(200, "{}"))
            serving(server)

            assertTrue(SyncYomiSyncService.supportsV2(userId))
            assertTrue(SyncYomiSyncService.supportsV2(userId))

            assertEquals(1, server.requests.size)
        }

    @Test
    fun `an unreachable capabilities probe is an error`() =
        runTest {
            val server = FakeSyncServer(reply(503), reply(503), reply(503))
            serving(server)

            val failure = runCatching { SyncYomiSyncService.supportsV2(userId) }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
        }

    @Test
    fun `a merge answered with something that is not a backup reports a failed sync event`() =
        runTest {
            val server = serve("/api/sync/v2/merge" to reply(200, "not a backup".toByteArray(), mapOf("X-Sync-Cursor" to "9")))

            val failure = runCatching { sync() }.exceptionOrNull()

            assertIs<SyncYomiException>(failure)
            assertTrue(eventMessages(server).any { it.contains("SYNC_FAILED") && it.contains("Bad content responded from server") })
        }

    @Test
    fun `an answer past the size limit reports a failed sync event`() =
        runTest {
            val server = serve("/api/sync/v2/merge" to reply(200, ByteArray(64), mapOf("X-Sync-Cursor" to "9")))
            SyncYomiSyncService.useHttp(RetryingHttp(server.client, listOf(5.seconds, 20.seconds), answerLimit = 16) {})

            val failure = runCatching { sync() }.exceptionOrNull()

            assertEquals(ANSWER_TOO_LARGE_MESSAGE, failure?.message)
            assertTrue(eventMessages(server).any { it.contains("SYNC_FAILED") && it.contains(ANSWER_TOO_LARGE_MESSAGE) })
        }

    @Test
    fun `cancelling a sync during the merge posts a cancelled event`() {
        val inMerge = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelledEventAnswered = AtomicBoolean(false)
        val server =
            serve(
                "/api/sync/v2/merge" to { request ->
                    inMerge.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    answer()(request)
                },
                "/api/sync/event" to { request ->
                    if (Buffer().also { request.body?.writeTo(it) }.readUtf8().contains("SYNC_CANCELLED")) {
                        Thread.sleep(300)
                        cancelledEventAnswered.set(true)
                    }
                    reply(200, "{}")(request)
                },
            )

        runBlocking {
            val job = launch(Dispatchers.Default) { sync() }
            assertTrue(inMerge.await(10, TimeUnit.SECONDS))
            job.cancelAndJoin()
            release.countDown()
        }

        assertTrue(cancelledEventAnswered.get())
        assertTrue(eventMessages(server).any { it.contains("SYNC_CANCELLED") })
    }

    @Test
    fun `the merge reports the downloading state once the answer starts`() =
        runTest {
            serve()
            val states = mutableListOf<SyncManager.SyncState>()

            sync(states = states)

            assertEquals(listOf("Uploading", "Downloading"), states.map { it::class.simpleName })
        }

    @Test
    fun `pending chapter deletions are sent with the merge and forgotten after a success`() =
        runTest {
            SyncYomiSyncService.recordChapterListChange(listOf("1|/m\u001f/c"), emptyList())
            val server = serve()

            sync()

            assertEquals(
                """{"deletedChapters":["1|/m\u001f/c"]}""",
                server.bodies[
                    server.requests.indexOfFirst {
                        it.url.encodedPath ==
                            "/api/sync/v2/deletions"
                    },
                ].decodeToString(),
            )
            assertEquals(emptySet(), SyncYomiSyncService.pendingDeletedChapters(userId))
        }

    @Test
    fun `pending chapter deletions stay queued after a refused submission`() =
        runTest {
            SyncYomiSyncService.recordChapterListChange(listOf("k"), emptyList())
            serve("/api/sync/v2/deletions" to reply(404))

            sync()

            assertEquals(setOf("k"), SyncYomiSyncService.pendingDeletedChapters(userId))
        }

    @Test
    fun `pending chapter deletions stay queued after a dropped connection`() =
        runTest {
            SyncYomiSyncService.recordChapterListChange(listOf("k"), emptyList())
            serve("/api/sync/v2/deletions" to { throw IOException("reset") })

            sync()

            assertEquals(setOf("k"), SyncYomiSyncService.pendingDeletedChapters(userId))
        }

    @Test
    fun `deleted categories travel with the merge and are forgotten after it`() =
        runTest {
            SyncYomiSyncService.rememberDeletedCategory(userId, 42)
            val server = serve()

            sync()

            assertEquals("42", mergeRequests(server).single().header("X-Sync-Deleted-Categories"))
            assertEquals(emptySet(), preferences.getStringSet("pending_deleted_category_uids_$userId", emptySet()))
        }

    @Test
    fun `deleted categories stay pending when the merge fails`() =
        runTest {
            SyncYomiSyncService.rememberDeletedCategory(userId, 42)
            serve("/api/sync/v2/merge" to reply(400, "bad request"))

            runCatching { sync() }

            assertEquals(setOf("42"), preferences.getStringSet("pending_deleted_category_uids_$userId", emptySet()))
        }

    @Test
    fun `a full sync stamps its time and a delta does not`() =
        runTest {
            serve()

            sync(full = false)
            assertEquals(0, preferences.getLong("last_full_sync_$userId", 0))

            sync(full = true)
            assertTrue(preferences.getLong("last_full_sync_$userId", 0) > 0)
        }

    @Test
    fun `a v1 server gets the stored etag as a condition and the new etag is kept after the upload`() =
        runTest {
            preferences.edit().putString("last_sync_etag_$userId", "etag-1").apply()
            val server =
                serve(
                    "/api/sync/v2/capabilities" to reply(404),
                    "/api/sync/content" to { request ->
                        if (request.method == "GET") reply(304)(request) else reply(200, "", mapOf("ETag" to "etag-2"))(request)
                    },
                )

            sync(data = v1Data())

            val get = server.requests.first { it.url.encodedPath == "/api/sync/content" && it.method == "GET" }
            val put = server.requests.first { it.url.encodedPath == "/api/sync/content" && it.method == "PUT" }
            assertEquals("etag-1", get.header("If-None-Match"))
            assertEquals("etag-1", put.header("If-Match"))
            assertEquals("etag-2", preferences.getString("last_sync_etag_$userId", null))
        }

    @Test
    fun `a v1 upload refused as stale reports a failed sync and keeps the etag`() =
        runTest {
            preferences.edit().putString("last_sync_etag_$userId", "etag-1").apply()
            val server =
                serve(
                    "/api/sync/v2/capabilities" to reply(404),
                    "/api/sync/content" to { request -> if (request.method == "GET") reply(304)(request) else reply(412)(request) },
                )

            sync(data = v1Data())

            assertTrue(eventMessages(server).any { it.contains("SYNC_FAILED") && it.contains("Failed to push sync data") })
            assertEquals("etag-1", preferences.getString("last_sync_etag_$userId", null))
        }

    private companion object {
        const val HOST = "http://sync.example"
    }
}
