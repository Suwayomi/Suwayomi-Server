package suwayomi.tachidesk.manga.impl.backup.proto.handlers

import kotlinx.serialization.json.JsonObject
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
import suwayomi.tachidesk.manga.impl.Category
import suwayomi.tachidesk.manga.impl.backup.BackupFlags
import suwayomi.tachidesk.manga.impl.backup.proto.SyncRestoreMode
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupHistory
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupTracking
import suwayomi.tachidesk.manga.impl.util.lang.EMPTY
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.test.ApplicationTest
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Clock

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncRestoreEchoTest : ApplicationTest() {
    private val flags =
        BackupFlags(
            includeManga = true,
            includeCategories = true,
            includeChapters = true,
            includeTracking = true,
            includeHistory = true,
            includeClientData = false,
            includeServerSettings = false,
            includeUserSettings = false,
        )
    private val serverModifiedAt = 1_700_000_100L
    private var userId = 0

    @BeforeEach
    fun setUp() {
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[username] = "sync_restore_echo"
                        it[password] = "password"
                    }.value
            }
    }

    @AfterEach
    fun tearDown() {
        transaction {
            MangaTable.deleteWhere { MangaTable.url like "/sync-restore-echo/%" }
            UserAccountTable.deleteWhere { UserAccountTable.id eq userId }
        }
    }

    private fun serverManga(
        name: String,
        version: Long = 5,
    ) = BackupManga(
        source = 0,
        url = "/sync-restore-echo/$name",
        title = name,
        dateAdded = 1_650_000_000_000,
        lastModifiedAt = serverModifiedAt,
        version = version,
        chapters =
            listOf(
                BackupChapter(
                    url = "/c/1",
                    name = "1",
                    read = true,
                    dateFetch = 1_690_000_000_000,
                    lastModifiedAt = serverModifiedAt,
                    version = 2,
                ),
            ),
        history = listOf(BackupHistory(url = "/c/1", lastRead = 1_700_000_050_000)),
    )

    private fun restore(
        manga: BackupManga,
        mode: SyncRestoreMode,
        categoryMapping: Map<Int, Int> = emptyMap(),
    ) {
        val errors = mutableListOf<Pair<Date, String>>()
        BackupMangaHandler.restore(userId, manga, categoryMapping, emptyMap(), errors, flags, mode)
        assertEquals(emptyList(), errors)
    }

    private fun held(name: String) = BackupMangaHandler.backup(userId, flags).single { it.title == name }

    @Test
    fun `a manga first received in a converging sync keeps the server's version and is not uploaded again`() {
        val joinedAt = Clock.System.now().epochSeconds - 1

        restore(serverManga("new"), SyncRestoreMode.CONVERGE)

        assertEquals(5, held("new").version)
        assertEquals(serverModifiedAt, held("new").lastModifiedAt)
        assertEquals(2, held("new").chapters.single().version)
        assertEquals(emptyList(), BackupMangaHandler.backup(userId, flags, since = joinedAt))
    }

    @Test
    fun `a manga already held here still wins the upload after a converging sync`() {
        restore(serverManga("held", version = 3), SyncRestoreMode.NONE)

        restore(serverManga("held"), SyncRestoreMode.CONVERGE)

        assertEquals(6, held("held").version)
        assertEquals(3, held("held").chapters.single().version)
    }

    @Test
    fun `a manga with categories and tracking first received in a converging sync is not uploaded again`() {
        val joinedAt = Clock.System.now().epochSeconds - 1
        val categoryId = Category.createCategory(userId, "sync restore echo")
        val tracked =
            serverManga("tracked").copy(
                categories = listOf(0),
                tracking = listOf(BackupTracking(syncId = 1, libraryId = 11, mediaId = 111, title = "tracked")),
            )

        restore(tracked, SyncRestoreMode.CONVERGE, mapOf(0 to categoryId))

        assertEquals(1, held("tracked").categories.size)
        assertEquals(1, held("tracked").tracking.size)
        assertEquals(5, held("tracked").version)
        assertEquals(emptyList(), BackupMangaHandler.backup(userId, flags, since = joinedAt))
    }

    @Test
    fun `a manga removed from the library here takes the server's version in a converging sync`() {
        restore(serverManga("removed", version = 3), SyncRestoreMode.NONE)
        transaction {
            val mangaId = MangaTable.selectAll().where { MangaTable.url eq "/sync-restore-echo/removed" }.single()[MangaTable.id]
            MangaUserTable.update({ MangaUserTable.manga eq mangaId }) {
                it[inLibrary] = false
                it[isSyncing] = true
            }
        }

        restore(serverManga("removed"), SyncRestoreMode.CONVERGE)

        assertEquals(5, held("removed").version)
        assertEquals(serverModifiedAt, held("removed").lastModifiedAt)
    }

    @Test
    fun `a manga and chapter no user holds take the server's versions in a converging sync`() {
        val joinedAt = Clock.System.now().epochSeconds - 1
        transaction {
            val mangaId =
                MangaTable.insertAndGetId {
                    it[title] = "browsed"
                    it[url] = "/sync-restore-echo/browsed"
                    it[sourceReference] = 0
                }
            ChapterTable.insert {
                it[url] = "/c/1"
                it[name] = "1"
                it[sourceOrder] = 1
                it[manga] = mangaId
                it[memo] = JsonObject.EMPTY
            }
        }

        restore(serverManga("browsed"), SyncRestoreMode.CONVERGE)

        assertEquals(5, held("browsed").version)
        assertEquals(2, held("browsed").chapters.single().version)
        assertEquals(serverModifiedAt, held("browsed").chapters.single().lastModifiedAt)
        assertEquals(emptyList(), BackupMangaHandler.backup(userId, flags, since = joinedAt))
    }

    @Test
    fun `a manga received without genres is held without any`() {
        restore(serverManga("genreless"), SyncRestoreMode.ADOPT)

        assertEquals(emptyList(), held("genreless").genre)
    }

    @Test
    fun `a synced manga keeps the initialized flag of the server whatever its description`() {
        restore(serverManga("initialized").copy(initialized = true), SyncRestoreMode.ADOPT)
        restore(serverManga("described").copy(description = "text"), SyncRestoreMode.ADOPT)

        assertEquals(true, held("initialized").initialized)
        assertEquals(false, held("described").initialized)
    }

    @Test
    fun `a manga row no user holds adopts the server's copy in an ordinary sync`() {
        transaction {
            MangaTable.insert {
                it[title] = "unheld"
                it[url] = "/sync-restore-echo/unheld"
                it[sourceReference] = 0
            }
        }

        restore(serverManga("unheld"), SyncRestoreMode.ADOPT)

        assertEquals(5, held("unheld").version)
    }

    @Test
    fun `a manga initialized here stays initialized when the server's copy is not`() {
        restore(serverManga("opened").copy(initialized = true), SyncRestoreMode.ADOPT)

        restore(serverManga("opened", version = 6), SyncRestoreMode.ADOPT)

        assertEquals(6, held("opened").version)
        assertEquals(true, held("opened").initialized)
    }

    @Test
    fun `a restored backup file still counts a described manga as initialized`() {
        restore(serverManga("file").copy(description = "text"), SyncRestoreMode.NONE)

        assertEquals(true, held("file").initialized)
    }
}
