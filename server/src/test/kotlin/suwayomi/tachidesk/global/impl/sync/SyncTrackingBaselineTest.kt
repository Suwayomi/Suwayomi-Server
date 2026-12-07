package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.manga.impl.backup.BackupFlags
import suwayomi.tachidesk.manga.impl.backup.proto.ProtoBackupImport
import suwayomi.tachidesk.manga.impl.backup.proto.handlers.BackupMangaHandler
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupTracking
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.server.settings.value
import suwayomi.tachidesk.test.ApplicationTest
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Date
import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncTrackingBaselineTest : ApplicationTest() {
    private class FakeSyncYomi : AutoCloseable {
        private class Stored(
            val manga: BackupManga,
            val seq: Long,
            val writer: String,
        )

        class Merge(
            val full: Boolean,
            val knownTrackers: String?,
        )

        val merges = mutableListOf<Merge>()
        var keepsUnstatedLists = true
        private val stores = mutableMapOf<String, LinkedHashMap<String, Stored>>()
        private var seq = 10L
        private val server =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                createContext("/") { answer(it) }
                start()
            }
        val host = "http://127.0.0.1:${server.address.port}"

        fun hold(
            manga: BackupManga,
            key: String = "key",
        ) {
            stores.getOrPut(key) { linkedMapOf() }[manga.url] = Stored(manga, ++seq, "phone")
        }

        fun tracking(
            url: String,
            key: String = "key",
        ): List<BackupTracking> =
            stores[key]
                ?.get(url)
                ?.manga
                ?.tracking
                .orEmpty()

        fun trackers(
            url: String,
            key: String = "key",
        ) = tracking(url, key).map { it.syncId }.sorted()

        fun manga(url: String) = stores.getValue("key").getValue(url).manga

        private fun capabilities(): String {
            val features = listOfNotNull("known-fields", "known-trackers", "keeps-unstated-lists".takeIf { keepsUnstatedLists })
            return """{"features":[${features.joinToString(",") { "\"$it\"" }}],"knownFields":{"kinds":["manga","chapter","history"]}}"""
        }

        private fun answer(exchange: HttpExchange) {
            when (exchange.requestURI.path) {
                "/api/sync/v2/capabilities" -> {
                    respond(exchange, capabilities().toByteArray())
                }

                "/api/sync/v2/merge" -> {
                    merge(exchange)
                }

                else -> {
                    respond(exchange, "{}".toByteArray())
                }
            }
        }

        private fun numbers(list: String): Set<Int> =
            list
                .split(",")
                .flatMap { it.trim().substringBefore("-").toInt()..it.trim().substringAfter("-").toInt() }
                .toSet()

        private fun merge(exchange: HttpExchange) {
            val headers = exchange.requestHeaders
            val store = stores.getOrPut(headers.getFirst("X-API-Token")) { linkedMapOf() }
            val device = headers.getFirst("X-Device-ID")
            val cursor = headers.getFirst("X-Sync-Cursor").toLong()
            val full = headers.getFirst("X-Sync-Full").toBoolean()
            val knownTrackers = headers.getFirst(KNOWN_TRACKERS_HEADER)
            val mangaFields =
                headers
                    .getFirst(KNOWN_FIELDS_HEADER)
                    ?.split(";")
                    ?.firstOrNull { it.startsWith("manga=") }
                    ?.substringAfter("=")
                    ?.let(::numbers)
            val upload = ProtoBuf.decodeFromByteArray(Backup.serializer(), GZIPInputStream(exchange.requestBody).readBytes())
            merges += Merge(full, knownTrackers)
            upload.backupManga.forEach { uploaded ->
                val stored = store[uploaded.url]?.manga
                val wins =
                    stored == null ||
                        uploaded.version > stored.version ||
                        (uploaded.version == stored.version && uploaded.lastModifiedAt > stored.lastModifiedAt)
                if (!wins) return@forEach
                val carried = uploaded.tracking.map { it.syncId }.toSet()
                val perTracker = knownTrackers != null && (carried.isNotEmpty() || mangaFields == null || 18 in mangaFields)
                val tracking =
                    when {
                        stored == null -> {
                            uploaded.tracking
                        }

                        perTracker -> {
                            val listed = numbers(knownTrackers.orEmpty())
                            uploaded.tracking + stored.tracking.filter { it.syncId !in listed && it.syncId !in carried }
                        }

                        mangaFields != null && 18 !in mangaFields && carried.isEmpty() -> {
                            stored.tracking
                        }

                        else -> {
                            uploaded.tracking
                        }
                    }
                store[uploaded.url] = Stored(uploaded.copy(tracking = tracking), ++seq, device)
            }
            val everything = full || cursor == 0L || cursor > seq
            val returned = store.values.filter { everything || (it.seq > cursor && it.writer != device) }.map { it.manga }
            exchange.responseHeaders.add("X-Sync-Cursor", seq.toString())
            exchange.responseHeaders.add("X-Sync-Changed", (everything || returned.isNotEmpty()).toString())
            exchange.responseHeaders.add("X-Sync-Full-Requested", (cursor > seq).toString())
            respond(exchange, ProtoBuf.encodeToByteArray(Backup.serializer(), Backup(backupManga = returned)))
        }

        private fun respond(
            exchange: HttpExchange,
            body: ByteArray,
        ) {
            exchange.sendResponseHeaders(200, if (body.isEmpty()) -1 else body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        override fun close() = server.stop(0)
    }

    private val preferences by lazy { Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE) }
    private val url = "/sync-tracking-baseline/manga"
    private var userId = 0
    private lateinit var server: FakeSyncYomi

    @BeforeEach
    fun setUp() {
        server = FakeSyncYomi()
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[username] = "sync_tracking_baseline"
                        it[password] = "password"
                    }.value
            }
        userSettings.set(userId, userConfig.syncYomiEnabled, true)
        userSettings.set(userId, userConfig.syncYomiHost, server.host)
        userSettings.set(userId, userConfig.syncYomiApiKey, "key")
        preferences.edit().putInt("sync_schema_$userId", 1).apply()
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        server.close()
        userSettings.resetAll(userId)
        preferences
            .edit()
            .apply {
                preferences.all.keys
                    .filter { it.endsWith("_$userId") }
                    .forEach { remove(it) }
            }.apply()
        transaction {
            MangaTable.deleteWhere { MangaTable.url like "/sync-tracking-baseline/%" }
            UserAccountTable.deleteWhere { UserAccountTable.id eq userId }
        }
    }

    private fun entry(
        tracker: Int,
        score: Float = 7f,
    ) = BackupTracking(syncId = tracker, libraryId = 10L + tracker, mediaId = 100L + tracker, title = "tracked", score = score, status = 1)

    private fun serverManga(
        version: Long,
        vararg tracking: BackupTracking,
        favorite: Boolean = true,
        url: String = this.url,
    ) = BackupManga(
        source = 0,
        url = url,
        title = "tracked",
        dateAdded = 1_650_000_000_000,
        lastModifiedAt = 1_700_000_000 + version,
        version = version,
        favorite = favorite,
        tracking = tracking.toList(),
    )

    private fun sync(): SyncManager.SyncState? {
        SyncManager.syncStates.remove(userId)
        SyncManager.startSync(userId)
        val deadline = System.currentTimeMillis() + 30_000
        while (
            SyncManager.lastSyncState(userId).value !is SyncManager.SyncState.Error &&
            SyncManager.lastSyncState(userId).value !is SyncManager.SyncState.Success &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(50)
        }
        Thread.sleep(100)
        return SyncManager.lastSyncState(userId).value
    }

    private fun settled() = assertIs<SyncManager.SyncState.Success>(sync())

    private fun mangaId(url: String = this.url) =
        transaction { MangaTable.selectAll().where { MangaTable.url eq url }.single()[MangaTable.id] }

    private fun localVersion() =
        transaction {
            MangaUserTable
                .selectAll()
                .where { (MangaUserTable.user eq userId) and (MangaUserTable.manga eq mangaId()) }
                .single()[MangaUserTable.version]
        }

    private fun editHere() {
        val before = localVersion()
        transaction {
            MangaUserTable.update({ (MangaUserTable.user eq userId) and (MangaUserTable.manga eq mangaId()) }) {
                it[inLibrary] = true
                it[inLibraryAt] = 1_650_000_000 + before + 1
            }
        }
        assertTrue(localVersion() > before, "an edit here raises the version")
    }

    private fun localScores(url: String = this.url): Map<Int, Double> =
        transaction {
            val held = MangaTable.selectAll().where { MangaTable.url eq url }.firstOrNull() ?: return@transaction emptyMap()
            TrackRecordTable
                .selectAll()
                .where { (TrackRecordTable.user eq userId) and (TrackRecordTable.mangaId eq held[MangaTable.id]) }
                .associate { it[TrackRecordTable.trackerId] to it[TrackRecordTable.score] }
        }

    private fun holdHere(
        version: Long,
        vararg scores: Pair<Int, Double>,
        url: String = this.url,
        addedAt: Long = 1_650_000_000,
    ) {
        transaction {
            val id =
                MangaTable.insertAndGetId {
                    it[title] = "tracked"
                    it[MangaTable.url] = url
                    it[sourceReference] = 0
                }
            MangaUserTable.insert {
                it[manga] = id
                it[user] = userId
                it[inLibrary] = true
                it[inLibraryAt] = addedAt
                it[isSyncing] = true
            }
            scores.forEach { (tracker, trackerScore) ->
                TrackRecordTable.insert {
                    it[mangaId] = id
                    it[user] = userId
                    it[trackerId] = tracker
                    it[remoteId] = 100L + tracker
                    it[libraryId] = 10L + tracker
                    it[title] = "tracked"
                    it[lastChapterRead] = 0.0
                    it[totalChapters] = 0
                    it[status] = 1
                    it[score] = trackerScore
                    it[remoteUrl] = ""
                    it[startDate] = 0
                    it[finishDate] = 0
                }
            }
            MangaUserTable.update({ (MangaUserTable.user eq userId) and (MangaUserTable.manga eq id) }) {
                it[MangaUserTable.version] = version
                it[lastModifiedAt] = System.currentTimeMillis() / 1000
                it[isSyncing] = false
            }
        }
    }

    private fun joined(vararg tracking: BackupTracking) {
        server.hold(serverManga(5, *tracking))
        settled()
        settled()
        assertEquals(tracking.map { it.syncId }.sorted(), localScores().keys.sorted())
    }

    @Test
    fun `the baseline is held after a complete pull and not when a manga in it failed to restore`() {
        server.hold(serverManga(5, entry(1)))
        mockkObject(BackupMangaHandler)
        every { BackupMangaHandler.restore(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            arg<MutableList<Pair<Date, String>>>(4).add(Date() to "failed")
        }

        settled()

        assertEquals(false, preferences.contains("tracking_baseline_$userId"))
        unmockkAll()
        preferences.edit().remove("tracking_baseline_asked_$userId").apply()
        settled()
        assertEquals(trackingBaselineId(server.host, "key"), preferences.getString("tracking_baseline_$userId", null))
        assertEquals(listOf(true, true), server.merges.map { it.full })
        assertEquals(listOf<String?>(null, null), server.merges.map { it.knownTrackers })
        editHere()
        settled()
        assertEquals("1-5,7,11", server.merges.last().knownTrackers)
    }

    @Test
    fun `a tracker linked elsewhere while tracking sync was off is not unlinked once it is back on`() {
        joined(entry(1))
        userSettings.set(userId, userConfig.syncDataTracking, false)
        server.hold(serverManga(6, entry(1), entry(3)))
        settled()
        userSettings.set(userId, userConfig.syncDataTracking, true)

        editHere()
        settled()
        editHere()
        settled()

        assertEquals(listOf(1, 3), server.trackers(url))
        assertEquals(listOf(1, 3), localScores().keys.sorted())
    }

    @Test
    fun `a tracker this server newly supports is not unlinked before its entries were pulled`() {
        joined(entry(1), entry(3))
        transaction {
            MangaUserTable.update({ MangaUserTable.user eq userId }) { it[isSyncing] = true }
            TrackRecordTable.deleteWhere { (TrackRecordTable.user eq userId) and (TrackRecordTable.trackerId eq 3) }
            MangaUserTable.update({ MangaUserTable.user eq userId }) { it[isSyncing] = false }
        }
        val before = TrackerManager.services.map { it.id } - 3
        preferences.edit().putString("tracking_baseline_$userId", trackingBaselineId(server.host, "key", before)).apply()

        editHere()
        settled()
        editHere()
        settled()

        assertEquals(listOf(1, 3), server.trackers(url))
    }

    @Test
    fun `an answer that was not restored does not let the next upload unlink its trackers`() {
        holdHere(9)
        server.hold(serverManga(5, entry(1), entry(3)))
        mockkObject(ProtoBackupImport)
        every { ProtoBackupImport.restore(any(), any<Backup>(), any(), any(), any()) } throws IllegalStateException("boom")
        sync()
        unmockkAll()

        editHere()
        settled()
        editHere()
        settled()

        assertEquals(listOf(1, 3), server.trackers(url))
        assertEquals(listOf(1, 3), localScores().keys.sorted())
    }

    @Test
    fun `a new api key whose first answer is only a delta does not unlink that key's trackers`() {
        server.hold(serverManga(5, entry(1), entry(3)), key = "other key")
        joined(entry(1))
        userSettings.set(userId, userConfig.syncYomiApiKey, "other key")

        editHere()
        settled()
        editHere()
        settled()

        assertEquals(listOf(1, 3), server.trackers(url, key = "other key"))
    }

    @Test
    fun `tracking switched on while the upload is built does not unlink what the upload left out`() {
        joined(entry(1))
        editHere()
        userSettings.set(userId, userConfig.syncDataTracking, false)
        mockkObject(BackupMangaHandler)
        every { BackupMangaHandler.backup(any(), any(), any(), any()) } answers {
            callOriginal().also { userSettings.set(userId, userConfig.syncDataTracking, true) }
        }

        settled()

        assertEquals(listOf(1), server.trackers(url))
    }

    @Test
    fun `a manga removed elsewhere and added again here keeps the tracker it got in between`() {
        joined()
        server.hold(serverManga(6, entry(1), favorite = false))
        settled()

        editHere()
        settled()
        editHere()
        settled()

        assertEquals(listOf(1), server.trackers(url))
    }

    @Test
    fun `a tracker unlinked elsewhere is unlinked here and stays unlinked`() {
        joined(entry(1), entry(2))
        server.hold(serverManga(6, entry(2)))
        settled()
        assertEquals(listOf(2), localScores().keys.sorted())

        editHere()
        settled()

        assertEquals(listOf(2), server.trackers(url))
    }

    @Test
    fun `a score held here before the first sync does not replace the server's`() {
        preferences.edit().remove("sync_schema_$userId").apply()
        holdHere(2, 1 to 3.0)
        server.hold(serverManga(5, entry(1, score = 9f)))

        settled()
        settled()
        editHere()
        settled()

        assertEquals(listOf(9f), server.tracking(url).map { it.score })
        assertEquals(mapOf(1 to 9.0), localScores())
    }

    @Test
    fun `a tracker linked only here survives the baseline pull, reaches the server and is not mirrored away`() {
        holdHere(5, 2 to 7.0)
        server.hold(serverManga(5, entry(1)))

        settled()
        settled()

        assertEquals(listOf(1, 2), server.trackers(url))
        val chapter = BackupChapter(url = "/c/1", name = "1", version = 1, lastModifiedAt = 1_700_000_500)
        server.hold(server.manga(url).copy(chapters = listOf(chapter)))
        settled()
        assertEquals(listOf(1, 2), localScores().keys.sorted())
        editHere()
        settled()
        assertEquals(listOf(1, 2), server.trackers(url))
    }

    @Test
    fun `a delta that was not restored gives up the baseline before an edit here can unlink its tracker`() {
        joined(entry(1))
        server.hold(serverManga(6, entry(1), entry(3)))
        mockkObject(ProtoBackupImport)
        every { ProtoBackupImport.restore(any(), any<Backup>(), any(), any(), any()) } throws IllegalStateException("boom")
        sync()
        unmockkAll()
        assertEquals(false, preferences.contains("tracking_baseline_$userId"))

        editHere()
        settled()
        editHere()
        settled()

        assertEquals(listOf(1, 3), server.trackers(url))
    }

    @Test
    fun `a tracker linked elsewhere without a higher version is still stored here`() {
        joined(entry(1))
        server.hold(serverManga(5, entry(1), entry(3)).copy(lastModifiedAt = 1_700_000_900))

        settled()

        assertEquals(listOf(1, 3), localScores().keys.sorted())
        editHere()
        settled()
        assertEquals(listOf(1, 3), server.trackers(url))
    }

    @Test
    fun `a manga removed on both sides takes the tracker it got elsewhere before it is added again here`() {
        joined()
        server.hold(serverManga(6, favorite = false))
        settled()
        server.hold(serverManga(7, entry(1), favorite = false))
        settled()

        editHere()
        settled()

        assertEquals(listOf(1), server.trackers(url))
    }

    @Test
    fun `no baseline is held while manga are not synced`() {
        userSettings.set(userId, userConfig.syncDataManga, false)
        server.hold(serverManga(5, entry(1)))

        settled()
        settled()

        assertEquals(false, preferences.contains("tracking_baseline_$userId"))
        assertEquals(listOf<String?>(null, null), server.merges.map { it.knownTrackers })
    }

    @Test
    fun `a tracker missing from a winning copy stays here when the server may have stored an unstated list as empty`() {
        server.keepsUnstatedLists = false
        joined(entry(1), entry(2))
        server.hold(serverManga(6, entry(2)))

        settled()

        assertEquals(listOf(1, 2), localScores().keys.sorted())
    }

    @Test
    fun `a manga added here that the server already tracks is pulled before its upload can decide its trackers`() {
        val added = "/sync-tracking-baseline/added"
        joined(entry(1))
        server.hold(serverManga(1, entry(3), url = added))
        server.merges.clear()
        holdHere(1, url = added, addedAt = System.currentTimeMillis() / 1000)
        preferences.edit().putLong("last_pushed_at_$userId", System.currentTimeMillis() / 1000 - 5).apply()

        settled()
        settled()

        assertEquals(listOf(3), server.trackers(added))
        assertEquals(listOf(3), localScores(added).keys.sorted())
        assertEquals(null, server.merges[0].knownTrackers)
        assertEquals(true, server.merges[1].full)
    }

    @Test
    fun `a backup file restored here is pulled against the server before its manga can decide their trackers`() {
        val restored = "/sync-tracking-baseline/restored"
        joined(entry(1))
        server.hold(serverManga(1, entry(3), url = restored))
        val flags =
            BackupFlags(
                includeManga = true,
                includeCategories = false,
                includeChapters = false,
                includeTracking = true,
                includeHistory = false,
                includeClientData = false,
                includeServerSettings = false,
                includeUserSettings = false,
            )
        val file = Backup(backupManga = listOf(serverManga(9, entry(2), url = restored)))
        val restoreId = ProtoBackupImport.restore(userId, file, flags)
        val deadline = System.currentTimeMillis() + 20_000
        while (localScores(restored).isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(50)
        Thread.sleep(300)
        assertEquals(listOf(2), localScores(restored).keys.sorted(), "restore $restoreId")

        settled()
        settled()
        settled()

        assertEquals(listOf(2, 3), server.trackers(restored))
    }
}
