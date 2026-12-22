package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.or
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
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupDeletedItem
import suwayomi.tachidesk.manga.model.table.CategoryTable
import suwayomi.tachidesk.manga.model.table.ChapterMetaTable
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyncDeletionsTest : ApplicationTest() {
    private var userId = 0
    private var otherUserId = 0
    private val chapterKeySeparator = '\u001f'

    @BeforeEach
    fun setUp() {
        userId = createUser("deletions_a")
        otherUserId = createUser("deletions_b")
        userSettings.set(userId, userConfig.syncYomiEnabled, true)
    }

    @AfterEach
    fun tearDown() {
        userSettings.resetAll(userId)
        userSettings.resetAll(otherUserId)
        Injekt
            .get<Application>()
            .getSharedPreferences("sync", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
        clearTables(MangaTable)
        transaction {
            UserAccountTable.deleteWhere { (UserAccountTable.id eq userId) or (UserAccountTable.id eq otherUserId) }
        }
    }

    private fun createUser(username: String): Int =
        transaction {
            UserAccountTable
                .insertAndGetId {
                    it[UserAccountTable.username] = username
                    it[UserAccountTable.password] = "password"
                }.value
        }

    private fun insertManga(
        url: String,
        user: Int = userId,
        inLibrary: Boolean = true,
        modifiedAt: Long = 100,
        version: Long = 3,
    ): Int =
        transaction {
            val mangaId =
                MangaTable
                    .insertAndGetId {
                        it[title] = url
                        it[MangaTable.url] = url
                        it[sourceReference] = SOURCE
                    }.value
            MangaUserTable.insert {
                it[MangaUserTable.manga] = mangaId
                it[MangaUserTable.user] = user
                it[MangaUserTable.inLibrary] = inLibrary
                it[MangaUserTable.inLibraryAt] = 5
                it[MangaUserTable.version] = version
                it[MangaUserTable.lastModifiedAt] = modifiedAt
                it[MangaUserTable.isSyncing] = true
            }
            MangaUserTable.update({ MangaUserTable.manga eq mangaId }) { it[isSyncing] = false }
            mangaId
        }

    private fun joinLibrary(
        mangaId: Int,
        user: Int,
        inLibrary: Boolean = true,
    ) = transaction {
        MangaUserTable.insert {
            it[MangaUserTable.manga] = mangaId
            it[MangaUserTable.user] = user
            it[MangaUserTable.inLibrary] = inLibrary
        }
    }

    private fun addChapterState(
        chapterId: Int,
        user: Int,
        downloadRequested: Boolean = false,
    ) = transaction {
        ChapterUserTable.insert {
            it[ChapterUserTable.chapter] = chapterId
            it[ChapterUserTable.user] = user
            it[ChapterUserTable.isDownloadRequested] = downloadRequested
        }
    }

    private fun chapterUserRowOf(
        chapterId: Int,
        user: Int,
    ) = transaction {
        ChapterUserTable
            .selectAll()
            .where { (ChapterUserTable.chapter eq chapterId) and (ChapterUserTable.user eq user) }
            .singleOrNull()
    }

    private fun insertChapter(
        mangaId: Int,
        url: String,
        user: Int = userId,
        modifiedAt: Long = 100,
        lastReadAt: Long = 0,
        read: Boolean = true,
        lastPageRead: Int = 4,
    ): Int =
        transaction {
            val chapterId =
                ChapterTable
                    .insertAndGetId {
                        it[ChapterTable.url] = url
                        it[name] = url
                        it[sourceOrder] = 1
                        it[manga] = mangaId
                        it[memo] = kotlinx.serialization.json.JsonObject(emptyMap())
                    }.value
            ChapterUserTable.insert {
                it[ChapterUserTable.chapter] = chapterId
                it[ChapterUserTable.user] = user
                it[ChapterUserTable.isRead] = read
                it[ChapterUserTable.lastPageRead] = lastPageRead
                it[ChapterUserTable.lastReadAt] = lastReadAt
                it[ChapterUserTable.lastModifiedAt] = modifiedAt
                it[ChapterUserTable.isSyncing] = true
            }
            ChapterUserTable.update({ ChapterUserTable.chapter eq chapterId }) { it[isSyncing] = false }
            chapterId
        }

    private fun insertCategory(
        name: String,
        uid: Long,
        user: Int = userId,
        modifiedAt: Long = 100,
    ): Int =
        transaction {
            CategoryTable
                .insertAndGetId {
                    it[CategoryTable.name] = name
                    it[CategoryTable.uid] = uid
                    it[CategoryTable.user] = user
                    it[CategoryTable.lastModifiedAt] = modifiedAt
                }.value
        }

    private fun apply(
        vararg items: BackupDeletedItem,
        flags: BackupFlags = BackupFlags.DEFAULT,
        user: Int = userId,
    ) = runBlocking { applyDeletions(user, deletionPlan(items.toList()), flags) }

    private fun tombstone(
        kind: String,
        key: String,
        at: Long = 0,
    ) = BackupDeletedItem(kind, key, seq = 1, at = at)

    private fun mangaKey(url: String) = "$SOURCE|$url"

    private fun chapterKey(
        mangaUrl: String,
        chapterUrl: String,
    ) = "${mangaKey(mangaUrl)}$chapterKeySeparator$chapterUrl"

    private fun mangaRow(mangaId: Int) =
        transaction {
            MangaUserTable
                .selectAll()
                .where { (MangaUserTable.manga eq mangaId) and (MangaUserTable.user eq userId) }
                .single()
        }

    private fun chapterUserRow(chapterId: Int) =
        transaction {
            ChapterUserTable
                .selectAll()
                .where { (ChapterUserTable.chapter eq chapterId) and (ChapterUserTable.user eq userId) }
                .singleOrNull()
        }

    private fun chapterExists(chapterId: Int) = transaction { ChapterTable.selectAll().where { ChapterTable.id eq chapterId }.any() }

    private fun categoryExists(categoryId: Int) = transaction { CategoryTable.selectAll().where { CategoryTable.id eq categoryId }.any() }

    @Test
    fun `a manga tombstone takes the manga out of the library and keeps the row and its version`() {
        val mangaId = insertManga("/m")

        apply(tombstone(TombstoneKind.MANGA.wire, mangaKey("/m")))

        val row = mangaRow(mangaId)
        assertFalse(row[MangaUserTable.inLibrary])
        assertEquals(3, row[MangaUserTable.version])
        assertEquals(100, row[MangaUserTable.lastModifiedAt])
        assertFalse(row[MangaUserTable.isSyncing])
        assertTrue(transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.any() })
    }

    @Test
    fun `a manga tombstone only touches the user it is applied for`() {
        val mangaId = insertManga("/m")
        transaction {
            MangaUserTable.insert {
                it[MangaUserTable.manga] = mangaId
                it[MangaUserTable.user] = otherUserId
                it[MangaUserTable.inLibrary] = true
            }
        }

        apply(tombstone(TombstoneKind.MANGA.wire, mangaKey("/m")))

        val other =
            transaction {
                MangaUserTable
                    .selectAll()
                    .where { (MangaUserTable.manga eq mangaId) and (MangaUserTable.user eq otherUserId) }
                    .single()[MangaUserTable.inLibrary]
            }
        assertTrue(other)
    }

    @Test
    fun `a chapter tombstone deletes the local chapter and keeps its siblings`() {
        val mangaId = insertManga("/m")
        val gone = insertChapter(mangaId, "/m/1")
        val kept = insertChapter(mangaId, "/m/2")

        apply(tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1")))

        assertFalse(chapterExists(gone))
        assertTrue(chapterExists(kept))
    }

    @Test
    fun `a chapter tombstone leaves the chapter another user keeps in the library, with their state and download`() {
        val mangaId = insertManga("/m")
        joinLibrary(mangaId, otherUserId)
        val chapterId = insertChapter(mangaId, "/m/1")
        addChapterState(chapterId, otherUserId, downloadRequested = true)

        apply(tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1"), at = 0))

        assertTrue(chapterExists(chapterId))
        assertNull(chapterUserRowOf(chapterId, userId))
        val others = assertNotNull(chapterUserRowOf(chapterId, otherUserId))
        assertTrue(others[ChapterUserTable.isDownloadRequested])
    }

    @Test
    fun `a chapter tombstone keeps the chapter when another user holds state for it without the manga in their library`() {
        val mangaId = insertManga("/m")
        joinLibrary(mangaId, otherUserId, inLibrary = false)
        val chapterId = insertChapter(mangaId, "/m/1")
        addChapterState(chapterId, otherUserId)

        apply(tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1")))

        assertTrue(chapterExists(chapterId))
        assertNotNull(chapterUserRowOf(chapterId, otherUserId))
    }

    @Test
    fun `a chapter tombstone keeps the chapter when another user holds only a chapter meta for it`() {
        val mangaId = insertManga("/m")
        val chapterId = insertChapter(mangaId, "/m/1")
        transaction {
            ChapterMetaTable.insert {
                it[ChapterMetaTable.ref] = chapterId
                it[ChapterMetaTable.user] = otherUserId
                it[ChapterMetaTable.key] = "reader"
                it[ChapterMetaTable.value] = "webtoon"
            }
        }

        apply(tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1")))

        assertTrue(chapterExists(chapterId))
        assertTrue(transaction { ChapterMetaTable.selectAll().where { ChapterMetaTable.ref eq chapterId }.any() })
    }

    @Test
    fun `a chapter tombstone deletes only the chapters of the batch that nobody else holds state for`() {
        val mangaId = insertManga("/m")
        val held = insertChapter(mangaId, "/m/1")
        val sibling = insertChapter(mangaId, "/m/2")
        addChapterState(held, otherUserId)

        apply(
            tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1")),
            tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/2")),
        )

        assertTrue(chapterExists(held))
        assertFalse(chapterExists(sibling))
    }

    @Test
    fun `a chapter tombstone deletes only the chapters of the batch that nobody else holds a meta for`() {
        val mangaId = insertManga("/m")
        val held = insertChapter(mangaId, "/m/1")
        val sibling = insertChapter(mangaId, "/m/2")
        transaction {
            ChapterMetaTable.insert {
                it[ChapterMetaTable.ref] = held
                it[ChapterMetaTable.user] = otherUserId
                it[ChapterMetaTable.key] = "reader"
                it[ChapterMetaTable.value] = "webtoon"
            }
        }

        apply(
            tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1")),
            tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/2")),
        )

        assertTrue(chapterExists(held))
        assertFalse(chapterExists(sibling))
    }

    @Test
    fun `a chapter tombstone deletes the chapter of a lone user together with a pending download request`() {
        val mangaId = insertManga("/m")
        val chapterId = insertChapter(mangaId, "/m/1")
        transaction {
            ChapterUserTable.update({ ChapterUserTable.chapter eq chapterId }) { it[isDownloadRequested] = true }
        }

        apply(tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1")))

        assertFalse(chapterExists(chapterId))
        assertNull(chapterUserRowOf(chapterId, userId))
    }

    @Test
    fun `a chapter tombstone ignores a manga outside the library of the user`() {
        val mangaId = insertManga("/m", inLibrary = false)
        val chapterId = insertChapter(mangaId, "/m/1")

        apply(tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1")))

        assertTrue(chapterExists(chapterId))
        assertNotNull(chapterUserRowOf(chapterId, userId))
    }

    @Test
    fun `a history tombstone clears the last read and keeps the read state`() {
        val mangaId = insertManga("/m")
        val chapterId = insertChapter(mangaId, "/m/1", lastReadAt = 50)

        apply(tombstone(TombstoneKind.HISTORY.wire, chapterKey("/m", "/m/1"), at = 60))

        val row = assertNotNull(chapterUserRow(chapterId))
        assertEquals(0, row[ChapterUserTable.lastReadAt])
        assertTrue(row[ChapterUserTable.isRead])
        assertEquals(4, row[ChapterUserTable.lastPageRead])
        assertEquals(0, row[ChapterUserTable.version])
        assertEquals(100, row[ChapterUserTable.lastModifiedAt])
    }

    @Test
    fun `a category tombstone deletes the category of the user by uid`() {
        val gone = insertCategory("Reading", uid = 4242)
        val kept = insertCategory("Later", uid = 4243)
        val others = insertCategory("Reading", uid = 4242, user = otherUserId)

        apply(tombstone(TombstoneKind.CATEGORY.wire, "uid:4242"))

        assertFalse(categoryExists(gone))
        assertTrue(categoryExists(kept))
        assertTrue(categoryExists(others))
    }

    @Test
    fun `a category tombstone with a name key deletes the category of that name`() {
        val gone = insertCategory("Reading", uid = 4242)

        apply(tombstone(TombstoneKind.CATEGORY.wire, "name:Reading"))

        assertFalse(categoryExists(gone))
    }

    @Test
    fun `a tombstone older than the local row leaves it alone`() {
        val mangaId = insertManga("/m", modifiedAt = 500)
        val chapterId = insertChapter(mangaId, "/m/1", modifiedAt = 500, lastReadAt = 500)
        val categoryId = insertCategory("Reading", uid = 4242, modifiedAt = 500)

        apply(
            tombstone(TombstoneKind.MANGA.wire, mangaKey("/m"), at = 400),
            tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1"), at = 400),
            tombstone(TombstoneKind.HISTORY.wire, chapterKey("/m", "/m/1"), at = 400),
            tombstone(TombstoneKind.CATEGORY.wire, "uid:4242", at = 400),
        )

        assertTrue(mangaRow(mangaId)[MangaUserTable.inLibrary])
        assertTrue(chapterExists(chapterId))
        assertEquals(500, assertNotNull(chapterUserRow(chapterId))[ChapterUserTable.lastReadAt])
        assertTrue(categoryExists(categoryId))
    }

    @Test
    fun `a tombstone of unknown time applies whatever the local row says`() {
        val mangaId = insertManga("/m", modifiedAt = 500)
        val chapterId = insertChapter(mangaId, "/m/1", modifiedAt = 500, lastReadAt = 500)

        apply(
            tombstone(TombstoneKind.MANGA.wire, mangaKey("/m"), at = 0),
            tombstone(TombstoneKind.HISTORY.wire, chapterKey("/m", "/m/1"), at = 0),
        )

        assertFalse(mangaRow(mangaId)[MangaUserTable.inLibrary])
        assertEquals(0, assertNotNull(chapterUserRow(chapterId))[ChapterUserTable.lastReadAt])
    }

    @Test
    fun `a tombstone newer than the local row applies`() {
        val mangaId = insertManga("/m", modifiedAt = 300)

        apply(tombstone(TombstoneKind.MANGA.wire, mangaKey("/m"), at = 400))

        assertFalse(mangaRow(mangaId)[MangaUserTable.inLibrary])
    }

    @Test
    fun `a tombstone of something this device never had is a no op`() {
        val mangaId = insertManga("/m")

        apply(
            tombstone(TombstoneKind.MANGA.wire, mangaKey("/never")),
            tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/missing")),
            tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/never", "/never/1")),
            tombstone(TombstoneKind.HISTORY.wire, chapterKey("/never", "/never/1")),
            tombstone(TombstoneKind.CATEGORY.wire, "uid:9999"),
        )

        assertTrue(mangaRow(mangaId)[MangaUserTable.inLibrary])
    }

    @Test
    fun `a manga already out of the library stays untouched`() {
        val mangaId = insertManga("/m", inLibrary = false, modifiedAt = 100)

        apply(tombstone(TombstoneKind.MANGA.wire, mangaKey("/m")))

        assertEquals(100, mangaRow(mangaId)[MangaUserTable.lastModifiedAt])
    }

    @Test
    fun `applying tombstones queues no deletion to send back`() {
        val mangaId = insertManga("/m")
        insertChapter(mangaId, "/m/1")
        insertCategory("Reading", uid = 4242)

        apply(
            tombstone(TombstoneKind.MANGA.wire, mangaKey("/m")),
            tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1")),
            tombstone(TombstoneKind.CATEGORY.wire, "uid:4242"),
        )

        assertEquals(emptySet(), SyncYomiSyncService.pendingDeletedChapters(userId))
        assertEquals(emptySet(), SyncYomiSyncService.pendingDeletedCategories(userId))
    }

    @Test
    fun `a section the user does not sync is not deleted on the server's word`() {
        val mangaId = insertManga("/m")
        val chapterId = insertChapter(mangaId, "/m/1", lastReadAt = 50)
        val categoryId = insertCategory("Reading", uid = 4242)
        val nothing =
            BackupFlags.DEFAULT.copy(
                includeManga = false,
                includeChapters = false,
                includeHistory = false,
                includeCategories = false,
            )

        apply(
            tombstone(TombstoneKind.MANGA.wire, mangaKey("/m")),
            tombstone(TombstoneKind.CHAPTER.wire, chapterKey("/m", "/m/1")),
            tombstone(TombstoneKind.HISTORY.wire, chapterKey("/m", "/m/1")),
            tombstone(TombstoneKind.CATEGORY.wire, "uid:4242"),
            flags = nothing,
        )

        assertTrue(mangaRow(mangaId)[MangaUserTable.inLibrary])
        assertTrue(chapterExists(chapterId))
        assertEquals(50, assertNotNull(chapterUserRow(chapterId))[ChapterUserTable.lastReadAt])
        assertTrue(categoryExists(categoryId))
    }

    @Test
    fun `the plan reads every key shape and reports what it ignores`() {
        val plan =
            deletionPlan(
                listOf(
                    tombstone(TombstoneKind.MANGA.wire, "12|/a|b", at = 7),
                    tombstone(TombstoneKind.CHAPTER.wire, "12|/a$chapterKeySeparator/a/1"),
                    tombstone(TombstoneKind.HISTORY.wire, "12|/a$chapterKeySeparator/a/1", at = 9),
                    tombstone(TombstoneKind.CATEGORY.wire, "uid:5"),
                    tombstone(TombstoneKind.CATEGORY.wire, "name:Reading"),
                    tombstone("app_pref", "theme"),
                    tombstone("saved_search", "x"),
                    tombstone("mystery", "x"),
                ),
            )

        assertEquals(listOf(MangaTombstone(12, "/a|b", 7)), plan.manga)
        assertEquals(listOf(ChapterTombstone(12, "/a", "/a/1", 0)), plan.chapters)
        assertEquals(listOf(ChapterTombstone(12, "/a", "/a/1", 9)), plan.history)
        assertEquals(
            listOf(CategoryTombstone(CategoryIdentity.Uid(5), 0), CategoryTombstone(CategoryIdentity.Name("Reading"), 0)),
            plan.categories,
        )
        assertEquals(setOf("app_pref", "saved_search", "mystery"), plan.ignoredKinds)
    }

    @Test
    fun `the plan reads the keys the client builds`() {
        val chapterKey = chapterTombstoneKey(sourceId = 77, mangaUrl = "/a|b", chapterUrl = "/a|b/1")

        val plan =
            deletionPlan(
                listOf(
                    tombstone(TombstoneKind.CHAPTER.wire, chapterKey),
                    tombstone(TombstoneKind.MANGA.wire, mangaTombstoneKey(77, "/a|b")),
                ),
            )

        assertEquals(listOf(ChapterTombstone(77, "/a|b", "/a|b/1", 0)), plan.chapters)
        assertEquals(listOf(MangaTombstone(77, "/a|b", 0)), plan.manga)
    }

    @Test
    fun `the plan drops keys it cannot read`() {
        val plan =
            deletionPlan(
                listOf(
                    tombstone(TombstoneKind.MANGA.wire, "no-separator"),
                    tombstone(TombstoneKind.MANGA.wire, "x|/a"),
                    tombstone(TombstoneKind.CHAPTER.wire, "12|/a"),
                    tombstone(TombstoneKind.CATEGORY.wire, "uid:abc"),
                    tombstone(TombstoneKind.CATEGORY.wire, "5"),
                ),
            )

        assertTrue(plan.manga.isEmpty() && plan.chapters.isEmpty() && plan.history.isEmpty() && plan.categories.isEmpty())
        assertNull(plan.ignoredKinds.firstOrNull())
    }

    private companion object {
        const val SOURCE = 1234L
    }
}
