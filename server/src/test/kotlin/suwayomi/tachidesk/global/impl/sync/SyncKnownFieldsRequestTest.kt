package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.protobuf.ProtoBuf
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
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.server.settings.value
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncKnownFieldsRequestTest : ApplicationTest() {
    private class Merge(
        val knownFields: String?,
        val upload: Backup,
    )

    private val preferences by lazy { Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE) }
    private val merges = mutableListOf<Merge>()
    private val synced = BackupManga(url = "/synced", title = "synced", dateAdded = 1_650_000_000_000)
    private var capabilities = "{}"
    private var capabilitiesStatus = 200
    private var userId = 0

    private fun syncYomi() =
        FakeSyncServer.routing { request ->
            val respond =
                when (request.url.encodedPath) {
                    "/api/sync/v2/capabilities" -> {
                        reply(capabilitiesStatus, capabilities)
                    }

                    "/api/sync/v2/merge" -> {
                        val sent = Buffer().also { request.body?.writeTo(it) }
                        val upload = ProtoBuf.decodeFromByteArray(Backup.serializer(), GZIPInputStream(sent.inputStream()).readBytes())
                        merges += Merge(request.headers[KNOWN_FIELDS_HEADER], upload)
                        reply(200, ProtoBuf.encodeToByteArray(Backup.serializer(), Backup()), mapOf("X-Sync-Cursor" to "1"))
                    }

                    else -> {
                        reply(200, "{}")
                    }
                }
            respond(request)
        }

    @BeforeEach
    fun setUp() {
        merges.clear()
        capabilities = """{"features":["known-fields"],"knownFields":{"kinds":["manga","chapter","history"]}}"""
        capabilitiesStatus = 200
        SyncYomiSyncService.useHttp(RetryingHttp(syncYomi().client, listOf(5.seconds, 20.seconds)) {})
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = "sync_known_fields"
                        it[UserAccountTable.password] = "password"
                    }.value
            }
        userSettings.set(userId, userConfig.syncYomiHost, "http://sync.example")
        userSettings.set(userId, userConfig.syncYomiApiKey, "key")
        preferences.edit().putLong("last_pushed_at_$userId", 1_700_000_000).apply()
    }

    @AfterEach
    fun tearDown() {
        SyncYomiSyncService.resetHttp()
        userSettings.resetAll(userId)
        preferences
            .edit()
            .apply {
                preferences.all.keys
                    .filter { it.endsWith("_$userId") }
                    .forEach { remove(it) }
            }.apply()
        transaction { UserAccountTable.deleteWhere { UserAccountTable.id eq userId } }
    }

    private fun merge(): Merge {
        runBlocking {
            SyncYomiSyncService.doSync(
                userId,
                SyncData(Backup(backupManga = listOf(synced))),
                full = false,
                startDate = Clock.System.now(),
            ) {}
        }
        return merges.single()
    }

    @Test
    fun `a server that keeps unlisted fields gets the header and no date this server holds in seconds`() {
        val merge = merge()

        assertEquals(
            knownFieldsHeader(setOf("manga", "chapter", "history"), userConfig.syncDataCategories.value(userId)),
            merge.knownFields,
        )
        assertEquals(
            0,
            merge.upload.backupManga
                .single()
                .dateAdded,
        )
    }

    @Test
    fun `a server without the feature gets no header and the upload as before`() {
        capabilities = """{"features":["parts"]}"""

        val merge = merge()

        assertNull(merge.knownFields)
        assertEquals(
            synced.dateAdded,
            merge.upload.backupManga
                .single()
                .dateAdded,
        )
    }

    @Test
    fun `a server whose capabilities cannot be read is treated as one without the feature`() {
        preferences
            .edit()
            .putString("v2_probed_host_$userId", userConfig.syncYomiHost.value(userId))
            .putBoolean("server_supports_v2_$userId", true)
            .apply()
        capabilitiesStatus = 500

        val merge = merge()

        assertNull(merge.knownFields)
        assertEquals(
            synced.dateAdded,
            merge.upload.backupManga
                .single()
                .dateAdded,
        )
    }
}
