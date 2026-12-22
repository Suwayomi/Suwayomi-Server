package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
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
import suwayomi.tachidesk.manga.model.table.CategoryMangaTable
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
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncCategoriesTest : ApplicationTest() {
    private var userId = 0

    @BeforeEach
    fun setUp() {
        userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = "sync_categories"
                        it[UserAccountTable.password] = "password"
                    }.value
            }
        userSettings.set(userId, userConfig.syncYomiEnabled, true)
    }

    @AfterEach
    fun tearDown() {
        userSettings.resetAll(userId)
        Injekt
            .get<Application>()
            .getSharedPreferences("sync", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
        clearTables(MangaTable)
        transaction { UserAccountTable.deleteWhere { UserAccountTable.id eq userId } }
    }

    private fun category(
        name: String,
        uid: Long,
        order: Int,
    ) = transaction {
        CategoryTable
            .insertAndGetId {
                it[CategoryTable.name] = name
                it[CategoryTable.uid] = uid
                it[CategoryTable.order] = order
                it[CategoryTable.version] = 5
                it[CategoryTable.user] = userId
            }.value
    }

    private fun categoryRow(id: Int) = transaction { CategoryTable.selectAll().where { CategoryTable.id eq id }.single() }

    private fun mangaIsSyncing(mangaId: Int) =
        transaction {
            MangaUserTable
                .selectAll()
                .where { (MangaUserTable.manga eq mangaId) and (MangaUserTable.user eq userId) }
                .single()[MangaUserTable.isSyncing]
        }

    private fun assign(
        mangaId: Int,
        categoryId: Int,
    ) = transaction {
        CategoryMangaTable.insert {
            it[CategoryMangaTable.category] = categoryId
            it[CategoryMangaTable.manga] = mangaId
            it[CategoryMangaTable.user] = userId
        }
    }

    private fun versionOf(mangaId: Int) =
        transaction {
            MangaUserTable
                .selectAll()
                .where { (MangaUserTable.manga eq mangaId) and (MangaUserTable.user eq userId) }
                .single()[MangaUserTable.version]
        }

    private fun categoryExists(id: Int) = transaction { CategoryTable.selectAll().where { CategoryTable.id eq id }.any() }

    @Test
    fun `a category the server already deleted leaves no deletion to send back and keeps manga versions`() {
        val mangaId = createLibraryManga("sync-categories-a", userId)
        val doomed = category("Doomed", uid = 8801, order = 1)
        assign(mangaId, doomed)
        val before = versionOf(mangaId)

        removeCategories(userId, listOf(doomed), CategoryDeletion.KNOWN_TO_SERVER)

        assertFalse(categoryExists(doomed))
        assertEquals(before, versionOf(mangaId))
        assertEquals(emptySet(), SyncYomiSyncService.pendingDeletedCategories(userId))
        assertFalse(mangaIsSyncing(mangaId))
    }

    @Test
    fun `a category missing from the answer is remembered for the server and keeps manga versions`() {
        val mangaId = createLibraryManga("sync-categories-b", userId)
        val doomed = category("Doomed", uid = 8802, order = 1)
        val kept = category("Kept", uid = 8803, order = 2)
        assign(mangaId, doomed)
        val before = versionOf(mangaId)

        removeCategories(userId, listOf(doomed), CategoryDeletion.REMEMBER_FOR_SERVER)

        assertFalse(categoryExists(doomed))
        assertTrue(categoryExists(kept))
        assertEquals(before, versionOf(mangaId))
        assertEquals(setOf("8802"), SyncYomiSyncService.pendingDeletedCategories(userId))
        val survivor = categoryRow(kept)
        assertEquals(0, survivor[CategoryTable.order])
        assertEquals(5, survivor[CategoryTable.version])
        assertFalse(survivor[CategoryTable.isSyncing])
        assertFalse(mangaIsSyncing(mangaId))
    }
}
