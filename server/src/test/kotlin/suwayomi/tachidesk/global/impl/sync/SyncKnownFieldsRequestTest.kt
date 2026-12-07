package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.manga.impl.backup.proto.SyncTracking
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupTracking
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.server.settings.value
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Clock

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncKnownFieldsRequestTest : ApplicationTest() {
    private class Merge(
        val knownFields: String?,
        val knownTrackers: String?,
        val upload: Backup,
    )

    private val preferences by lazy { Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE) }
    private val merges = mutableListOf<Merge>()
    private val synced =
        BackupManga(
            url = "/synced",
            title = "synced",
            dateAdded = 1_650_000_000_000,
            chapters = listOf(BackupChapter(url = "/c", name = "c", dateFetch = 1_600_000_000_000, dateUpload = 1_500_000_000_000)),
            tracking = listOf(BackupTracking(syncId = 1, mediaId = 2)),
        )
    private var capabilities = "{}"
    private var capabilitiesStatus = 200
    private var userId = 0
    private lateinit var server: HttpServer

    private fun syncYomi() =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                val (status, body) =
                    when (exchange.requestURI.path) {
                        "/api/sync/v2/capabilities" -> {
                            capabilitiesStatus to capabilities.toByteArray()
                        }

                        "/api/sync/v2/merge" -> {
                            val upload =
                                ProtoBuf.decodeFromByteArray(
                                    Backup.serializer(),
                                    GZIPInputStream(exchange.requestBody).readBytes(),
                                )
                            merges +=
                                Merge(
                                    exchange.requestHeaders.getFirst(KNOWN_FIELDS_HEADER),
                                    exchange.requestHeaders.getFirst(KNOWN_TRACKERS_HEADER),
                                    upload,
                                )
                            exchange.responseHeaders.add("X-Sync-Cursor", "1")
                            200 to ProtoBuf.encodeToByteArray(Backup.serializer(), Backup())
                        }

                        else -> {
                            200 to "{}".toByteArray()
                        }
                    }
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }

    @BeforeEach
    fun setUp() {
        merges.clear()
        capabilities = """{"features":["known-fields"],"knownFields":{"kinds":["manga","chapter","history"]}}"""
        capabilitiesStatus = 200
        server = syncYomi().apply { start() }
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = "sync_known_fields"
                        it[UserAccountTable.password] = "password"
                    }.value
            }
        userSettings.set(userId, userConfig.syncYomiHost, "http://127.0.0.1:${server.address.port}")
        userSettings.set(userId, userConfig.syncYomiApiKey, "key")
        preferences.edit().putLong("last_pushed_at_$userId", 1_700_000_000).apply()
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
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

    private fun merge(full: Boolean = false): Merge {
        runBlocking {
            SyncYomiSyncService.doSync(userId, SyncData(Backup(backupManga = listOf(synced))), full, startDate = Clock.System.now()) {}
        }
        return merges.last()
    }

    @Test
    fun `a manga added after its chapters were fetched and a sync ran goes up with all its dates`() {
        val merge = merge()

        assertEquals(
            knownFieldsHeader(setOf("manga", "chapter", "history"), userConfig.syncDataCategories.value(userId)),
            merge.knownFields,
        )
        assertEquals(listOf(synced.copy(tracking = emptyList())), merge.upload.backupManga)
    }

    @Test
    fun `a full sync to a server that holds nothing yet carries every date`() {
        val merge = merge(full = true)

        assertEquals(
            synced.dateAdded,
            merge.upload.backupManga
                .single()
                .dateAdded,
        )
        assertEquals(
            synced.chapters,
            merge.upload.backupManga
                .single()
                .chapters,
        )
    }

    @Test
    fun `a server without the feature gets no header and the upload as before`() {
        capabilities = """{"features":["parts"]}"""

        val merge = merge()

        assertNull(merge.knownFields)
        assertEquals(listOf(synced), merge.upload.backupManga)
    }

    @Test
    fun `a sync fails when the capabilities cannot be read and were never read for this server`() {
        knowsServerMerges()
        capabilitiesStatus = 500

        assertFailsWith<Exception> { merge() }

        assertEquals(0, merges.size)
    }

    @Test
    fun `the last answer of this server is used when its capabilities cannot be read`() {
        val read = merge().knownFields
        capabilitiesStatus = 503

        assertEquals(read, merge().knownFields)
        assertEquals(
            emptyList(),
            merges
                .last()
                .upload.backupManga
                .single()
                .tracking,
        )

        capabilitiesStatus = 200
        capabilities = "not json"
        assertEquals(read, merge().knownFields)
        assertEquals(3, merges.size)
    }

    @Test
    fun `the answer of another server is not used for this one`() {
        merge()
        server.stop(0)
        server = syncYomi().apply { start() }
        userSettings.set(userId, userConfig.syncYomiHost, "http://127.0.0.1:${server.address.port}")
        knowsServerMerges()
        capabilitiesStatus = 500

        assertFailsWith<Exception> { merge() }
        assertEquals(1, merges.size)
    }

    @Test
    fun `the stored answer of a deleted user is removed`() {
        merge()
        assertEquals(true, preferences.contains("known_field_kinds_host_$userId"))
        SyncManager.lastSyncState(userId)
        transaction { UserAccountTable.deleteWhere { UserAccountTable.id eq userId } }

        SyncManager.checkForNewUsers()

        assertEquals(false, preferences.contains("known_field_kinds_host_$userId"))
        assertEquals(false, preferences.contains("known_field_kinds_$userId"))
    }

    private fun serverMergesTrackers() {
        capabilities = """{"features":["known-fields","known-trackers"],"knownFields":{"kinds":["manga","chapter","history"]}}"""
    }

    private fun holdsBaseline(key: String = "key") {
        val baseline = trackingBaselineId(userConfig.syncYomiHost.value(userId), key)
        preferences.edit().putString("tracking_baseline_$userId", baseline).apply()
    }

    private fun result(
        full: Boolean = false,
        includesTracking: Boolean = true,
    ) = runBlocking {
        val data = SyncData(Backup(backupManga = listOf(synced)), includesTracking)
        SyncYomiSyncService.doSync(userId, data, full, startDate = Clock.System.now()) {}
    }

    @Test
    fun `the trackers are named and the whole tracking goes up only while the baseline of this server is held`() {
        serverMergesTrackers()
        val kinds = setOf("manga", "chapter", "history")
        val syncsCategories = userConfig.syncDataCategories.value(userId)

        val without = result()
        holdsBaseline()
        val with = result()

        assertNull(merges[0].knownTrackers)
        assertEquals(knownFieldsHeader(kinds, syncsCategories), merges[0].knownFields)
        assertEquals(
            emptyList(),
            merges[0]
                .upload.backupManga
                .single()
                .tracking,
        )
        assertEquals(false, without.namesTrackers)
        assertEquals("1-5,7,11", merges[1].knownTrackers)
        assertEquals(knownFieldsHeader(kinds, syncsCategories, namesTrackers = true), merges[1].knownFields)
        assertEquals(
            synced.tracking,
            merges[1]
                .upload.backupManga
                .single()
                .tracking,
        )
        assertEquals(true, with.namesTrackers)
        assertEquals(trackingBaselineId(userConfig.syncYomiHost.value(userId), "key"), with.trackingBaseline)
        assertEquals(SyncTracking.RECEIVE, with.tracking)
    }

    @Test
    fun `only a complete pull made with tracking on offers the baseline`() {
        serverMergesTrackers()
        val baseline = trackingBaselineId(userConfig.syncYomiHost.value(userId), "key")

        assertNull(result(full = false).trackingBaseline)
        assertEquals(baseline, result(full = true).trackingBaseline)
        assertNull(result(full = true, includesTracking = false).trackingBaseline)
    }

    @Test
    fun `an upload built without tracking names no tracker and gives up the baseline`() {
        serverMergesTrackers()
        holdsBaseline()

        result(includesTracking = false)

        assertNull(merges.single().knownTrackers)
        assertEquals(false, preferences.contains("tracking_baseline_$userId"))
    }

    @Test
    fun `the baseline of another api key or tracker list names no tracker`() {
        serverMergesTrackers()
        holdsBaseline(key = "another key")
        result()
        val fewer = trackingBaselineId(userConfig.syncYomiHost.value(userId), "key", listOf(1, 2))
        preferences.edit().putString("tracking_baseline_$userId", fewer).apply()
        result()

        assertEquals(listOf(null, null), merges.map { it.knownTrackers })
    }

    @Test
    fun `a full sync is owed until the baseline is held or was asked for once`() {
        serverMergesTrackers()
        knowsServerMerges()
        preferences
            .edit()
            .putLong("sync_cursor_$userId", 5)
            .putLong("last_full_sync_$userId", System.currentTimeMillis())
            .apply()
        assertEquals(false, runBlocking { SyncYomiSyncService.needsFullSync(userId) })
        result()
        val baseline = trackingBaselineId(userConfig.syncYomiHost.value(userId), "key")

        assertEquals(true, runBlocking { SyncYomiSyncService.needsFullSync(userId) })
        SyncYomiSyncService.settleTrackingBaseline(userId, baseline, held = false)
        assertEquals(false, runBlocking { SyncYomiSyncService.needsFullSync(userId) })
        preferences.edit().remove("tracking_baseline_asked_$userId").apply()
        SyncYomiSyncService.settleTrackingBaseline(userId, baseline, held = true)
        assertEquals(false, runBlocking { SyncYomiSyncService.needsFullSync(userId) })
    }

    @Test
    fun `a server that keeps fields but does not merge trackers gets no tracking`() {
        merge()

        val second = merge()

        assertNull(second.knownTrackers)
        assertEquals(
            emptyList(),
            second.upload.backupManga
                .single()
                .tracking,
        )
    }

    private fun knowsServerMerges() {
        preferences
            .edit()
            .putString("v2_probed_host_$userId", userConfig.syncYomiHost.value(userId))
            .putBoolean("server_supports_v2_$userId", true)
            .apply()
    }
}
