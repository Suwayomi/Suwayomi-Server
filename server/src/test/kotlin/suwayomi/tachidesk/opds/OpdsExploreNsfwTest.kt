package suwayomi.tachidesk.opds

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import suwayomi.tachidesk.global.impl.util.Bcrypt
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.global.model.table.UserPermissionsTable
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.impl.util.source.StubSource
import suwayomi.tachidesk.manga.model.dataclass.ContentWarning
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.opds.repository.MangaRepository
import suwayomi.tachidesk.opds.repository.NavigationRepository
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.grantNsfwAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OpdsExploreNsfwTest : ApplicationTest() {
    companion object {
        private const val SAFE_SOURCE_ID = 424342L
        private const val NSFW_SOURCE_ID = 424343L
        private const val SAFE_EXT_NAME = "Opds Safe Test Extension"
        private const val NSFW_EXT_NAME = "Opds Nsfw Test Extension"
    }

    private class TestSource(
        sourceId: Long,
    ) : StubSource(sourceId) {
        override suspend fun getPopularManga(page: Int): MangasPage = MangasPage(emptyList(), false)

        override suspend fun getSearchManga(
            page: Int,
            query: String,
            filters: FilterList,
        ): MangasPage = MangasPage(emptyList(), false)

        override suspend fun getLatestUpdates(page: Int): MangasPage = MangasPage(emptyList(), false)
    }

    private val userIdsToClean = mutableListOf<Int>()

    @AfterEach
    internal fun tearDown() {
        GetSource.unregisterSource(SAFE_SOURCE_ID)
        GetSource.unregisterSource(NSFW_SOURCE_ID)

        transaction {
            SourceTable.deleteWhere { SourceTable.id inList listOf(SAFE_SOURCE_ID, NSFW_SOURCE_ID) }
            ExtensionTable.deleteWhere { ExtensionTable.name inList listOf(SAFE_EXT_NAME, NSFW_EXT_NAME) }
            UserPermissionsTable.deleteWhere { UserPermissionsTable.user inList userIdsToClean }
            UserAccountTable.deleteWhere { UserAccountTable.id inList userIdsToClean }
        }
    }

    private fun createUser(
        username: String,
        nsfw: Boolean = false,
    ): Int {
        val userId =
            transaction {
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = username
                        it[UserAccountTable.password] = Bcrypt.encryptPassword("password")
                    }.value
            }
        userIdsToClean += userId
        if (nsfw) grantNsfwAccess(userId)
        return userId
    }

    private fun insertExtension(
        name: String,
        contentWarning: ContentWarning,
    ): EntityID<Int> =
        transaction {
            ExtensionTable.insertAndGetId {
                it[ExtensionTable.apkName] = "$name.apk"
                it[ExtensionTable.name] = name
                it[ExtensionTable.pkgName] = name
                it[ExtensionTable.versionName] = "1.0"
                it[ExtensionTable.versionCode] = 1
                it[ExtensionTable.lang] = "en"
                it[ExtensionTable.extensionLib] = "1.0"
                it[ExtensionTable.contentWarning] = contentWarning.ordinal
                it[ExtensionTable.isInstalled] = true
            }
        }

    private fun insertSource(
        id: Long,
        name: String,
        contentWarning: ContentWarning,
        extension: EntityID<Int>,
    ) {
        transaction {
            SourceTable.insert {
                it[SourceTable.id] = EntityID(id, SourceTable)
                it[SourceTable.name] = name
                it[SourceTable.lang] = "en"
                it[SourceTable.extension] = extension
                it[SourceTable.contentWarning] = contentWarning.ordinal
            }
        }
    }

    private fun createNsfwAndSafeSources() {
        insertSource(SAFE_SOURCE_ID, SAFE_EXT_NAME, ContentWarning.SAFE, insertExtension(SAFE_EXT_NAME, ContentWarning.SAFE))
        insertSource(NSFW_SOURCE_ID, NSFW_EXT_NAME, ContentWarning.NSFW, insertExtension(NSFW_EXT_NAME, ContentWarning.NSFW))
        GetSource.registerSource(SAFE_SOURCE_ID to TestSource(SAFE_SOURCE_ID))
        GetSource.registerSource(NSFW_SOURCE_ID to TestSource(NSFW_SOURCE_ID))
    }

    @Test
    fun exploreSourcesHidesNsfwSourcesWithoutPermission() {
        createNsfwAndSafeSources()

        val restricted = createUser("opds explore restricted")
        val (entries, total) = NavigationRepository.getExploreSources(restricted, 1)
        val names = entries.map { it.name }.toSet()

        assertTrue("$SAFE_EXT_NAME (EN)" in names, "safe sources should be visible")
        assertTrue("$NSFW_EXT_NAME (EN)" !in names, "NSFW sources should be hidden from users without the NSFW permission")
        // the always-installed local source is the only other entry
        assertEquals(2, entries.size)
        assertEquals(2L, total)
    }

    @Test
    fun exploreSourcesShowsNsfwSourcesWithPermission() {
        createNsfwAndSafeSources()

        val granted = createUser("opds explore granted", nsfw = true)
        val (entries, total) = NavigationRepository.getExploreSources(granted, 1)
        val names = entries.map { it.name }.toSet()

        assertTrue("$SAFE_EXT_NAME (EN)" in names, "safe sources should be visible")
        assertTrue("$NSFW_EXT_NAME (EN)" in names, "NSFW sources should be visible to users with the NSFW permission")
        assertEquals(3, entries.size)
        assertEquals(3L, total)
    }

    @Test
    fun mangaBySourceNotInstalledForNsfwSourceWithoutPermission() {
        createNsfwAndSafeSources()

        val restricted = createUser("opds source restricted")
        assertFailsWith<StubSource.SourceNotInstalledException> {
            runBlocking { MangaRepository.getMangaBySource(restricted, NSFW_SOURCE_ID, 1, "popular") }
        }
    }

    @Test
    fun mangaBySourceAllowedForSafeSourceWithoutPermission() {
        createNsfwAndSafeSources()

        val restricted = createUser("opds safe source restricted")
        val (entries, hasNextPage) =
            runBlocking { MangaRepository.getMangaBySource(restricted, SAFE_SOURCE_ID, 1, "popular") }

        assertTrue(entries.isEmpty())
        assertEquals(false, hasNextPage)
    }

    @Test
    fun mangaBySourceAllowedForNsfwSourceWithPermission() {
        createNsfwAndSafeSources()

        val granted = createUser("opds source granted", nsfw = true)
        val (entries, hasNextPage) =
            runBlocking { MangaRepository.getMangaBySource(granted, NSFW_SOURCE_ID, 1, "popular") }

        assertTrue(entries.isEmpty())
        assertEquals(false, hasNextPage)
    }
}
