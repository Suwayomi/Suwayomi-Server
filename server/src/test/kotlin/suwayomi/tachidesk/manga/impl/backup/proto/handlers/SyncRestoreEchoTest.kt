package suwayomi.tachidesk.manga.impl.backup.proto.handlers

import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.manga.impl.backup.BackupFlags
import suwayomi.tachidesk.manga.impl.backup.proto.SyncRestoreMode
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupHistory
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.model.table.MangaTable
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
    ) {
        val errors = mutableListOf<Pair<Date, String>>()
        BackupMangaHandler.restore(userId, manga, emptyMap(), emptyMap(), errors, flags, mode)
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
    fun `a restored backup file still counts a described manga as initialized`() {
        restore(serverManga("file").copy(description = "text"), SyncRestoreMode.NONE)

        assertEquals(true, held("file").initialized)
    }
}
