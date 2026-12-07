package suwayomi.tachidesk.manga.impl.backup.proto.handlers

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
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
import suwayomi.tachidesk.manga.impl.backup.proto.SyncRestoreMode
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupTracking
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.test.ApplicationTest
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncTrackingRestoreTest : ApplicationTest() {
    private val flags =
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
    private val users = mutableListOf<Int>()
    private var userId = 0

    @BeforeEach
    fun setUp() {
        userId = user("sync_tracking_a")
    }

    @AfterEach
    fun tearDown() {
        transaction {
            MangaTable.deleteWhere { MangaTable.url like "/sync-tracking/%" }
            UserAccountTable.deleteWhere { UserAccountTable.id inList users }
        }
        users.clear()
    }

    private fun user(name: String): Int =
        transaction {
            UserAccountTable
                .insertAndGetId {
                    it[username] = name
                    it[password] = "password"
                }.value
        }.also { users += it }

    private fun entry(
        tracker: Int,
        score: Float = 7f,
    ) = BackupTracking(
        syncId = tracker,
        libraryId = 11,
        mediaId = 111,
        trackingUrl = "http://127.0.0.1/t/$tracker",
        title = "tracked",
        lastChapterRead = 4f,
        totalChapters = 10,
        score = score,
        status = 1,
        startedReadingDate = 1_600_000_000_000,
        finishedReadingDate = 1_650_000_000_000,
    )

    private fun serverManga(
        version: Long,
        vararg tracking: BackupTracking,
    ) = BackupManga(
        source = 0,
        url = "/sync-tracking/manga",
        title = "tracked",
        dateAdded = 1_650_000_000_000,
        lastModifiedAt = 1_700_000_100,
        version = version,
        tracking = tracking.toList(),
    )

    private fun restore(
        manga: BackupManga,
        mode: SyncRestoreMode = SyncRestoreMode.ADOPT,
        user: Int = userId,
    ) {
        val errors = mutableListOf<Pair<Date, String>>()
        BackupMangaHandler.restore(user, manga, emptyMap(), emptyMap(), errors, flags, mode)
        assertEquals(emptyList(), errors)
        transaction { MangaUserTable.update({ MangaUserTable.user eq user }) { it[isSyncing] = false } }
    }

    private fun mangaId() =
        transaction { MangaTable.selectAll().where { MangaTable.url eq "/sync-tracking/manga" }.single()[MangaTable.id] }

    private fun held(user: Int = userId) = BackupMangaHandler.backup(user, flags).single()

    @Test
    fun `a newer server copy replaces every field of a tracker entry held here and is not uploaded again`() {
        restore(serverManga(5, entry(1)))
        val syncedAt = Clock.System.now().epochSeconds - 1
        val changed =
            entry(
                1,
                score = 9f,
            ).copy(status = 2, lastChapterRead = 3f, totalChapters = 12, finishedReadingDate = 0, title = "renamed")

        restore(serverManga(6, changed))

        assertEquals(listOf(changed), held().tracking)
        assertEquals(6, held().version)
        assertEquals(emptyList(), BackupMangaHandler.backup(userId, flags, since = syncedAt))
    }

    @Test
    fun `a copy changed here after the last sync keeps its own tracker entry`() {
        restore(serverManga(5, entry(1)))
        transaction { TrackRecordTable.update({ TrackRecordTable.user eq userId }) { it[score] = 3.0 } }

        restore(serverManga(5, entry(1, score = 9f)))

        assertEquals(listOf(3f), held().tracking.map { it.score })
        assertEquals(6, held().version)
    }

    @Test
    fun `an entry of a tracker this server does not support is not kept`() {
        restore(serverManga(5, entry(1), entry(9)))

        assertEquals(listOf(1), held().tracking.map { it.syncId })
    }

    @Test
    fun `an upload carries only the trackers of its own user`() {
        val other = user("sync_tracking_b")
        restore(serverManga(5, entry(1), entry(2)))
        transaction {
            MangaUserTable.insert {
                it[manga] = mangaId()
                it[user] = other
                it[inLibrary] = true
            }
            TrackRecordTable.insert {
                it[mangaId] = mangaId()
                it[user] = other
                it[trackerId] = 3
                it[remoteId] = 333
                it[title] = "tracked"
                it[lastChapterRead] = 0.0
                it[totalChapters] = 0
                it[status] = 1
                it[score] = 0.0
                it[remoteUrl] = ""
                it[startDate] = 0
                it[finishDate] = 0
            }
        }

        assertEquals(listOf(1, 2), held().tracking.map { it.syncId })
        assertEquals(listOf(3), held(other).tracking.map { it.syncId })
    }

    @Test
    fun `a tracker unlinked here leaves the next upload, which then wins by version`() {
        restore(serverManga(5, entry(1), entry(2)))
        val syncedAt = Clock.System.now().epochSeconds - 1
        transaction {
            TrackRecordTable.deleteWhere { (TrackRecordTable.user eq userId) and (TrackRecordTable.trackerId eq 1) }
        }

        val upload = BackupMangaHandler.backup(userId, flags, since = syncedAt).single()

        assertEquals(listOf(2), upload.tracking.map { it.syncId })
        assertEquals(6, upload.version)
    }
}
