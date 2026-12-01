package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import io.mockk.coEvery
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupDeletedItem
import suwayomi.tachidesk.manga.model.table.CategoryTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createLibraryManga
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncManagerDeletionsTest : ApplicationTest() {
    private var userId = 0
    private val preferences by lazy { Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE) }

    @BeforeEach
    fun setUp() {
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = "sync_deletions_manager"
                        it[UserAccountTable.password] = "password"
                    }.value
            }
        userSettings.set(userId, userConfig.syncYomiEnabled, true)
        preferences
            .edit()
            .putInt("sync_schema_$userId", 1)
            .putLong("last_sync_timestamp_$userId", 1L)
            .apply()
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        userSettings.resetAll(userId)
        preferences.edit().clear().apply()
        clearTables(MangaTable)
        transaction { UserAccountTable.deleteWhere { UserAccountTable.id eq userId } }
    }

    private fun awaitTerminalSyncState(): SyncManager.SyncState? {
        val deadline = System.currentTimeMillis() + 10_000
        while (
            SyncManager.lastSyncState(userId).value !is SyncManager.SyncState.Error &&
            SyncManager.lastSyncState(userId).value !is SyncManager.SyncState.Success &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(50)
        }
        return SyncManager.lastSyncState(userId).value
    }

    @Test
    fun `an answer that only lists a deletion is applied although it reports no change`() {
        val mangaId = createLibraryManga("deleted-elsewhere", userId)
        mockkObject(SyncYomiSyncService)
        coEvery { SyncYomiSyncService.needsFullSync(any()) } returns false
        val deletion = BackupDeletedItem(kind = "manga", key = "1|deleted-elsewhere", seq = 3, at = 0)
        coEvery { SyncYomiSyncService.doSync(any(), any(), any(), any(), any()) } returns
            SyncYomiSyncService.SyncResult(Backup(deletions = listOf(deletion)), changed = false, protocolV2 = true)

        SyncManager.startSync(userId)
        val state = awaitTerminalSyncState()

        assertIs<SyncManager.SyncState.Success>(state)
        val inLibrary =
            transaction {
                MangaUserTable
                    .selectAll()
                    .where { (MangaUserTable.manga eq mangaId) and (MangaUserTable.user eq userId) }
                    .single()[MangaUserTable.inLibrary]
            }
        assertFalse(inLibrary)
        assertEquals(emptySet(), SyncYomiSyncService.pendingDeletedChapters(userId))
        assertEquals(emptySet(), SyncYomiSyncService.pendingDeletedCategories(userId))
    }

    @Test
    fun `a category tombstone is applied before the categories missing from the answer are removed`() {
        transaction {
            CategoryTable.insert {
                it[CategoryTable.name] = "Gone"
                it[CategoryTable.uid] = 777
                it[CategoryTable.order] = 1
                it[CategoryTable.user] = userId
            }
        }
        mockkObject(SyncYomiSyncService)
        coEvery { SyncYomiSyncService.needsFullSync(any()) } returns false
        val deletion = BackupDeletedItem(kind = "category", key = "uid:777", seq = 4, at = 0)
        coEvery { SyncYomiSyncService.doSync(any(), any(), any(), any(), any()) } returns
            SyncYomiSyncService.SyncResult(Backup(deletions = listOf(deletion)), changed = true, protocolV2 = true)

        SyncManager.startSync(userId)
        val state = awaitTerminalSyncState()

        assertIs<SyncManager.SyncState.Success>(state)
        assertEquals(emptySet(), SyncYomiSyncService.pendingDeletedCategories(userId))
    }
}
