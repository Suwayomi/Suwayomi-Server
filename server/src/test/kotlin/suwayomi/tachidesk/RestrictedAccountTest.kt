package suwayomi.tachidesk

import com.expediagroup.graphql.server.types.GraphQLResponse
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import io.javalin.Javalin
import io.javalin.apibuilder.ApiBuilder.path
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.global.model.table.UserPermissionsTable
import suwayomi.tachidesk.graphql.types.LibraryUpdateStatus
import suwayomi.tachidesk.graphql.types.mangaIds
import suwayomi.tachidesk.manga.MangaAPI
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.manga.impl.extension.Extension
import suwayomi.tachidesk.manga.impl.extension.ExtensionVisibility
import suwayomi.tachidesk.manga.impl.update.UpdateJob
import suwayomi.tachidesk.manga.impl.update.UpdateUpdates
import suwayomi.tachidesk.manga.impl.util.AndroidManifestParser
import suwayomi.tachidesk.manga.impl.util.PackageTools.EXTENSION_FEATURE
import suwayomi.tachidesk.manga.impl.util.PackageTools.METADATA_CONTENT_WARNING
import suwayomi.tachidesk.manga.impl.util.PackageTools.METADATA_NSFW
import suwayomi.tachidesk.manga.impl.util.PackageTools.METADATA_SOURCE_CLASS
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.impl.util.source.StubSource
import suwayomi.tachidesk.manga.model.dataclass.ContentWarning
import suwayomi.tachidesk.manga.model.dataclass.MangaDataClass
import suwayomi.tachidesk.manga.model.table.ChapterMetaTable
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.ExtensionUserTable
import suwayomi.tachidesk.manga.model.table.MangaMetaTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.opds.dto.OpdsMangaFilter
import suwayomi.tachidesk.opds.dto.OpdsSearchCriteria
import suwayomi.tachidesk.opds.impl.OpdsFeedBuilder
import suwayomi.tachidesk.opds.repository.MangaRepository
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.JavalinSetup
import suwayomi.tachidesk.server.JavalinSetup.defineExceptionHandlers
import suwayomi.tachidesk.server.user.ForbiddenException
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.UserType
import suwayomi.tachidesk.test.GraphQLTest
import suwayomi.tachidesk.test.createChapters
import suwayomi.tachidesk.test.grantNsfwAccess
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale
import kotlin.io.path.Path
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.outputStream
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RestrictedAccountTest : GraphQLTest() {
    companion object {
        private const val SAFE_SOURCE_ID = 525101L
        private const val MIXED_SOURCE_ID = 525102L
        private const val ADULT_SOURCE_ID = 525103L
        private const val MISSING_SOURCE_ID = 525104L
        private const val SAFE_EXT = "restricted.account.safe"
        private const val MIXED_EXT = "restricted.account.mixed"
        private const val ADULT_EXT = "restricted.account.adult"
        private const val UPLOAD_PKG = "restricted.account.upload"
        private const val UPDATE_PKG = "restricted.account.update"
    }

    private class TestSource(
        sourceId: Long,
    ) : StubSource(sourceId) {
        override suspend fun getSearchManga(
            page: Int,
            query: String,
            filters: FilterList,
        ): MangasPage = MangasPage(emptyList(), false)
    }

    private data class Series(
        val mangaId: Int,
        val chapterId: Int,
        val recordId: Int,
        val grantedRecordId: Int,
        val sourceId: Long,
        val title: String,
    )

    private data class Lookup(
        val field: String,
        val query: String,
        val value: (Series) -> Any,
        val grantedValue: (Series) -> Any = value,
    )

    private val trackedUserIds = mutableListOf<Int>()
    private lateinit var restricted: UserType.User
    private lateinit var granted: UserType.User
    private lateinit var safe: Series
    private lateinit var mixed: Series
    private lateinit var adult: Series
    private lateinit var missing: Series
    private lateinit var app: Javalin
    private var currentUser: UserType = UserType.Admin(1)

    private val blocked: List<Series> get() = listOf(mixed, adult, missing)
    private val all: List<Series> get() = listOf(safe) + blocked

    @BeforeAll
    internal fun setUpFixtures() {
        val restrictedId = createTestUser("restricted-account-blocked").also { trackedUserIds += it }
        restricted =
            UserType.User(
                id = restrictedId,
                permissions = UserPermission.entries - UserPermission.ACCESS_NSFW,
            )
        val grantedId = createTestUser("restricted-account-granted").also { trackedUserIds += it }
        grantNsfwAccess(grantedId)
        granted =
            UserType.User(
                id = grantedId,
                permissions = UserPermission.entries,
            )
        insertSource(SAFE_SOURCE_ID, SAFE_EXT, ContentWarning.SAFE)
        insertSource(MIXED_SOURCE_ID, MIXED_EXT, ContentWarning.MIXED)
        insertSource(ADULT_SOURCE_ID, ADULT_EXT, ContentWarning.NSFW)
        safe = createSeries("RA safe", SAFE_SOURCE_ID)
        mixed = createSeries("RA mixed", MIXED_SOURCE_ID)
        adult = createSeries("RA adult", ADULT_SOURCE_ID)
        missing = createSeries("RA missing", MISSING_SOURCE_ID)
        app =
            Javalin
                .create { config ->
                    config.routes.defineExceptionHandlers()
                    config.routes.beforeMatched { ctx -> ctx.attribute(JavalinSetup.Attribute.TachideskUser.name, currentUser) }
                    config.routes.apiBuilder {
                        path("api/v1/") { MangaAPI.defineEndpoints() }
                    }
                }.start("127.0.0.1", 0)
    }

    @AfterAll
    internal fun cleanUp() {
        app.stop()
        runBlocking { DownloadManager.clear() }
        val mangaIds = all.map { it.mangaId }
        val chapterIds = all.map { it.chapterId }
        transaction {
            ChapterMetaTable.deleteWhere { ChapterMetaTable.ref inList chapterIds }
            ChapterUserTable.deleteWhere { ChapterUserTable.chapter inList chapterIds }
            MangaMetaTable.deleteWhere { MangaMetaTable.ref inList mangaIds }
            TrackRecordTable.deleteWhere { TrackRecordTable.mangaId inList mangaIds }
            ChapterTable.deleteWhere { ChapterTable.id inList chapterIds }
            MangaUserTable.deleteWhere { MangaUserTable.manga inList mangaIds }
            MangaTable.deleteWhere { MangaTable.id inList mangaIds }
            SourceTable.deleteWhere { SourceTable.id inList listOf(SAFE_SOURCE_ID, MIXED_SOURCE_ID, ADULT_SOURCE_ID) }
            ExtensionUserTable.deleteWhere { ExtensionUserTable.user inList trackedUserIds }
            ExtensionTable.deleteWhere { ExtensionTable.pkgName inList listOf(SAFE_EXT, MIXED_EXT, ADULT_EXT, UPLOAD_PKG, UPDATE_PKG) }
            UserPermissionsTable.deleteWhere { UserPermissionsTable.user inList trackedUserIds }
            UserAccountTable.deleteWhere { UserAccountTable.id inList trackedUserIds }
        }
        listOf(SAFE_SOURCE_ID, MIXED_SOURCE_ID, ADULT_SOURCE_ID).forEach { GetSource.unregisterSource(it) }
        listOf(SAFE_EXT, MIXED_EXT, ADULT_EXT).forEach { (Path(ApplicationDirs().extensionsRoot) / "icon" / "$it.png").deleteIfExists() }
        val root = Path(Injekt.get<ApplicationDirs>().extensionsRoot)
        if (root.exists()) root.listDirectoryEntries("restricted.account.*").forEach { it.deleteIfExists() }
    }

    @Test
    fun listsHideBlockedSourcesExtensionsAndItems() {
        val sourcesQuery = "query { sources { totalCount nodes { id } } }"
        val sourcesAdmin = graphql(sourcesQuery)
        val sourcesRestricted = graphql(sourcesQuery, user = restricted).noErrors()
        val blockedSourceIds = listOf(MIXED_SOURCE_ID, ADULT_SOURCE_ID).map { it.toString() }
        assertEquals(
            nodeValues(sourcesAdmin, "sources", "id") - blockedSourceIds,
            nodeValues(sourcesRestricted, "sources", "id"),
        )
        assertEquals(sourcesAdmin.total("sources") - blockedSourceIds.size, sourcesRestricted.total("sources"))

        val extensionsQuery = "query { extensions { totalCount nodes { pkgName } } }"
        val extensionsAdmin = graphql(extensionsQuery)
        val extensionsRestricted = graphql(extensionsQuery, user = restricted).noErrors()
        val blockedPkgNames = listOf(MIXED_EXT, ADULT_EXT)
        assertEquals(
            nodeValues(extensionsAdmin, "extensions", "pkgName") - blockedPkgNames,
            nodeValues(extensionsRestricted, "extensions", "pkgName"),
        )
        assertEquals(extensionsAdmin.total("extensions") - blockedPkgNames.size, extensionsRestricted.total("extensions"))

        assertOnlySafeListed("mangas", all.map { it.mangaId }, safe.mangaId)
        assertOnlySafeListed("chapters", all.map { it.chapterId }, safe.chapterId)
        assertOnlySafeListed("trackRecords", all.map { it.recordId }, safe.recordId)

        assertEquals(all.map { "${it.mangaId}" }.toSet(), idsOf("mangas", all.map { it.mangaId }, granted))
        assertEquals(all.map { "${it.chapterId}" }.toSet(), idsOf("chapters", all.map { it.chapterId }, granted))
        assertEquals(all.map { "${it.grantedRecordId}" }.toSet(), idsOf("trackRecords", all.map { it.grantedRecordId }, granted))
    }

    @Test
    fun singleLookupsHideBlockedItems() {
        val lookups =
            listOf(
                Lookup(
                    field = "manga",
                    query = "query(\$id: Int!) { manga(id: \$id) { id } }",
                    value = { it.mangaId },
                ),
                Lookup(
                    field = "chapter",
                    query = "query(\$id: Int!) { chapter(id: \$id) { id } }",
                    value = { it.chapterId },
                ),
                Lookup(
                    field = "trackRecord",
                    query = "query(\$id: Int!) { trackRecord(id: \$id) { id } }",
                    value = { it.recordId },
                    grantedValue = { it.grantedRecordId },
                ),
                Lookup(
                    field = "source",
                    query = "query(\$id: LongString!) { source(id: \$id) { id } }",
                    value = { it.sourceId.toString() },
                ),
            )
        lookups.forEach { lookup ->
            blocked.forEach { series ->
                val response = graphql(lookup.query, mapOf("id" to lookup.value(series)), user = restricted)
                assertTrue(
                    !response.errors.isNullOrEmpty() || response.dataPath(lookup.field) == null,
                    "restricted ${lookup.field} of ${series.title}",
                )
            }
            graphql(lookup.query, mapOf("id" to lookup.value(safe)), user = restricted).noErrors()
            graphql(lookup.query, mapOf("id" to lookup.grantedValue(adult)), user = granted).noErrors()
        }

        blocked.forEach { series ->
            val response =
                graphql(
                    "mutation { fetchSourceManga(input: {source: \"${series.sourceId}\", type: SEARCH, page: 1}) { hasNextPage } }",
                    user = restricted,
                )
            assertTrue(!response.errors.isNullOrEmpty(), "restricted fetchSourceManga of ${series.title}")
        }
        graphql(
            "mutation { fetchSourceManga(input: {source: \"${safe.sourceId}\", type: SEARCH, page: 1}) { hasNextPage } }",
            user = restricted,
        ).noErrors()
        graphql(
            "mutation { fetchSourceManga(input: {source: \"${adult.sourceId}\", type: SEARCH, page: 1}) { hasNextPage } }",
            user = granted,
        ).noErrors()

        val deleteAdultSourceMeta =
            "mutation { deleteSourceMeta(input: {sourceId: \"${adult.sourceId}\", key: \"k\"}) { source { id manga { totalCount } } } }"
        assertNull(graphql(deleteAdultSourceMeta, user = restricted).noErrors().dataPath("deleteSourceMeta", "source"))
        assertNotNull(graphql(deleteAdultSourceMeta, user = granted).noErrors().dataPath("deleteSourceMeta", "source"))

        val extensionQuery = "query(\$pkgName: String!) { extension(pkgName: \$pkgName) { pkgName } }"
        graphql(extensionQuery, mapOf("pkgName" to ADULT_EXT), user = restricted).let {
            assertTrue(!it.errors.isNullOrEmpty() || it.dataPath("extension") == null, "restricted extension of an Adult package")
        }
        graphql(extensionQuery, mapOf("pkgName" to SAFE_EXT), user = restricted).noErrors()
        graphql(extensionQuery, mapOf("pkgName" to ADULT_EXT), user = granted).noErrors()
    }

    @Test
    fun mutationsOnBlockedSeriesAreRefusedButSafeSeriesWorks() {
        val before = accountRows(restricted.id)

        blocked.forEach { series ->
            (mutationsAllowedOnSafeSeries(series) + mutationsNeedingNetworkTrackerOrQueue(series)).forEach {
                graphql(it, user = restricted).assertForbidden()
            }
        }
        listOf(
            "mutation { updateChapters(input: {ids: [${safe.chapterId}, ${mixed.chapterId}], patch: {isRead: true}}) { clientMutationId } }",
            "mutation { updateMangas(input: {ids: [${safe.mangaId}, ${adult.mangaId}], patch: {inLibrary: false}}) { clientMutationId } }",
            "mutation { bindTrackRecord(input: {mangaId: ${safe.mangaId}, trackRecordId: ${adult.recordId}}) { clientMutationId } }",
        ).forEach { graphql(it, user = restricted).assertForbidden() }
        assertEquals(before, accountRows(restricted.id), "refused changes should leave every row unchanged")

        mutationsAllowedOnSafeSeries(safe).forEach { graphql(it, user = restricted).noErrors() }
    }

    @Test
    fun revokingNsfwPermissionTakesEffectOnNextRequest() {
        val user = createNsfwUser("restricted-account-revoke")
        val query = "query(\$id: LongString!) { source(id: \$id) { id } }"
        val variables = mapOf("id" to ADULT_SOURCE_ID.toString())
        graphql(query, variables, user = user).noErrors()

        transaction {
            UserPermissionsTable.deleteWhere {
                (UserPermissionsTable.user eq user.id) and (UserPermissionsTable.permission eq UserPermission.ACCESS_NSFW.name)
            }
        }

        graphql(query, variables, user = user).let { assertTrue(!it.errors.isNullOrEmpty() || it.dataPath("source") == null) }
    }

    @Test
    fun downloadQueueAndUpdateStatusShowOnlySafeSeries() {
        runBlocking { DownloadManager.clear() }
        try {
            all.forEach { DownloadManager.enqueue(1, listOf(it.chapterId)) }
            val query = "query { downloadStatus { queue { manga { id } chapter { id } } } }"
            assertEquals(setOf(safe.mangaId.toString()), queueMangaIds(graphql(query, user = restricted).noErrors()))
            assertEquals(all.map { it.mangaId.toString() }.toSet(), queueMangaIds(graphql(query, user = granted).noErrors()))
        } finally {
            runBlocking { DownloadManager.clear() }
        }

        val mangas = all.map { MangaDataClass(it.mangaId, it.sourceId.toString(), it.title, it.title) }
        val updates = UpdateUpdates(true, emptyList(), mangas.map { UpdateJob(it) }, mangas.size, 0, 0, 0, null)
        listOf(restricted.id to setOf(safe.mangaId), granted.id to all.map { it.mangaId }.toSet()).forEach { (userId, expected) ->
            val visibleUpdates = ExtensionVisibility.visibleMangaIds(userId, updates.mangaIds())
            assertEquals(expected, LibraryUpdateStatus(updates, visibleUpdates).mangaUpdates.map { it.mangaId }.toSet())
        }
    }

    @Test
    fun extensionPackagesCannotBeUploadedRelabelledOrUpdatedToAdult() {
        insertExtension(UPDATE_PKG, ContentWarning.SAFE)
        val names = listOf(UPLOAD_PKG, MIXED_EXT, UPDATE_PKG)
        val rootBefore = extensionsRootEntries()
        val before = extensionStateOf(names)

        fun assertRefused(
            pkg: Extension.ExtensionPackage,
            isUpdate: Boolean,
        ) {
            assertFailsWith<ForbiddenException> {
                runBlocking { Extension.installExtension(isExternal = !isUpdate, isUpdate = isUpdate, userId = restricted.id) { pkg } }
            }
            assertFalse(pkg.file.exists(), "refused package file should be deleted")
            assertEquals(before, extensionStateOf(names), "refused install should leave the rows unchanged")
            assertEquals(rootBefore, extensionsRootEntries(), "refused install should leave no files behind")
        }

        assertRefused(
            adultPackage(UPLOAD_PKG, 1, listOf(AndroidManifestParser.MetaData(METADATA_CONTENT_WARNING, "1"))),
            isUpdate = false,
        )
        assertRefused(adultPackage(MIXED_EXT, 2), isUpdate = false)
        assertRefused(
            adultPackage(UPDATE_PKG, 2, listOf(AndroidManifestParser.MetaData(METADATA_NSFW, "1"))),
            isUpdate = true,
        )
    }

    @Test
    fun restServesSafeItemsAndRefusesBlockedOnes() {
        (Path(ApplicationDirs().extensionsRoot) / "icon" / "$SAFE_EXT.png").createParentDirectories().writeBytes(ByteArray(1))
        currentUser = restricted

        val blockedPaths =
            blocked.flatMap { series ->
                listOf(
                    "manga/${series.mangaId}/thumbnail",
                    "manga/${series.mangaId}/chapter/1/page/0",
                    "chapter/${series.chapterId}/download",
                )
            } + listOf("extension/icon/$MIXED_EXT", "extension/icon/$ADULT_EXT")
        blockedPaths.forEach { path -> assertEquals(403, status(path), "restricted GET $path") }

        val safePaths =
            listOf(
                "manga/${safe.mangaId}/thumbnail",
                "manga/${safe.mangaId}/chapter/1/page/0",
                "chapter/${safe.chapterId}/download",
            )
        safePaths.forEach { path -> assertNotEquals(403, status(path), "restricted GET $path") }

        assertEquals(200, status("extension/icon/$SAFE_EXT"), "icon of a Safe extension")
    }

    @Test
    fun opdsLeavesOutBlockedSeriesFromLibrarySearchAndChapters() {
        val library = MangaRepository.getLibraryManga(restricted.id, OpdsMangaFilter(), 1, null, null)
        assertEquals(1L, library.totalCount)
        assertEquals(listOf(safe.title), library.mangaEntries.map { it.title })
        assertEquals(3L, MangaRepository.getLibraryManga(granted.id, OpdsMangaFilter(), 1, null, null).totalCount)

        val (search, searchTotal) = MangaRepository.findMangaByCriteria(restricted.id, OpdsSearchCriteria(), 1)
        assertEquals(1L, searchTotal)
        assertEquals(listOf(safe.title), search.map { it.title })

        val chaptersFeed = { mangaId: Int ->
            runBlocking {
                OpdsFeedBuilder.getSeriesChaptersFeed(
                    restricted.id,
                    "http://localhost/opds/v1.2",
                    Locale.ENGLISH,
                    mangaId,
                    1,
                    null,
                    null,
                )
            }
        }
        blocked.forEach { series ->
            assertFalse(chaptersFeed(series.mangaId).contains(series.title), "blocked ${series.title} is in its chapters feed")
        }
        assertTrue(chaptersFeed(safe.mangaId).contains(safe.title), "safe series should appear in its chapters feed")
    }

    private fun mutationsAllowedOnSafeSeries(series: Series): List<String> =
        listOf(
            "mutation { updateManga(input: {id: ${series.mangaId}, patch: {inLibrary: true}}) { clientMutationId } }",
            "mutation { updateMangas(input: {ids: [${series.mangaId}], patch: {inLibrary: true}}) { clientMutationId } }",
            "mutation { updateMangaCategories(input: {id: ${series.mangaId}, patch: {addToCategories: []}}) { clientMutationId } }",
            "mutation { updateMangasCategories(input: {ids: [${series.mangaId}], patch: {addToCategories: []}}) { clientMutationId } }",
            "mutation { setMangaMeta(input: {meta: {mangaId: ${series.mangaId}, key: \"k\", value: \"v\"}}) { clientMutationId } }",
            "mutation { deleteMangaMeta(input: {mangaId: ${series.mangaId}, key: \"k\"}) { clientMutationId } }",
            "mutation { setMangaMetas(input: {items: [{mangaIds: [${series.mangaId}], metas: [{key: \"k\", value: \"v\"}]}]}) { clientMutationId } }",
            "mutation { deleteMangaMetas(input: {items: [{mangaIds: [${series.mangaId}], keys: [\"k\"]}]}) { clientMutationId } }",
            "mutation { updateChapter(input: {id: ${series.chapterId}, patch: {isRead: true}}) { clientMutationId } }",
            "mutation { updateChapters(input: {ids: [${series.chapterId}], patch: {isBookmarked: true}}) { clientMutationId } }",
            "mutation { setChapterMeta(input: {meta: {chapterId: ${series.chapterId}, key: \"k\", value: \"v\"}}) { clientMutationId } }",
            "mutation { deleteChapterMeta(input: {chapterId: ${series.chapterId}, key: \"k\"}) { clientMutationId } }",
            "mutation { setChapterMetas(input: {items: [{chapterIds: [${series.chapterId}], metas: [{key: \"k\", value: \"v\"}]}]}) { clientMutationId } }",
            "mutation { deleteChapterMetas(input: {items: [{chapterIds: [${series.chapterId}], keys: [\"k\"]}]}) { clientMutationId } }",
        )

    private fun mutationsNeedingNetworkTrackerOrQueue(series: Series): List<String> =
        listOf(
            "mutation { fetchManga(input: {id: ${series.mangaId}}) { clientMutationId } }",
            "mutation { fetchChapters(input: {mangaId: ${series.mangaId}}) { clientMutationId } }",
            "mutation { fetchChapterPages(input: {chapterId: ${series.chapterId}}) { clientMutationId } }",
            "mutation { enqueueChapterDownload(input: {id: ${series.chapterId}}) { downloadStatus { state } } }",
            "mutation { enqueueChapterDownloads(input: {ids: [${series.chapterId}]}) { downloadStatus { state } } }",
            "mutation { dequeueChapterDownload(input: {id: ${series.chapterId}}) { downloadStatus { state } } }",
            "mutation { dequeueChapterDownloads(input: {ids: [${series.chapterId}]}) { downloadStatus { state } } }",
            "mutation { reorderChapterDownload(input: {chapterId: ${series.chapterId}, to: 0}) { downloadStatus { state } } }",
            "mutation { deleteDownloadedChapter(input: {id: ${series.chapterId}}) { clientMutationId } }",
            "mutation { deleteDownloadedChapters(input: {ids: [${series.chapterId}]}) { clientMutationId } }",
            "mutation { bindTrack(input: {mangaId: ${series.mangaId}, trackerId: 1, remoteId: \"300\"}) { clientMutationId } }",
            "mutation { bindTrackRecord(input: {mangaId: ${series.mangaId}, trackRecordId: ${series.recordId}}) { clientMutationId } }",
            "mutation { unbindTrack(input: {recordId: ${series.recordId}}) { clientMutationId } }",
            "mutation { updateTrack(input: {recordId: ${series.recordId}, status: 2}) { clientMutationId } }",
            "mutation { fetchTrack(input: {recordId: ${series.recordId}}) { clientMutationId } }",
            "mutation { trackProgress(input: {mangaId: ${series.mangaId}}) { clientMutationId } }",
            "mutation { pushKoSyncProgress(input: {chapterId: ${series.chapterId}}) { clientMutationId } }",
            "mutation { pullKoSyncProgress(input: {chapterId: ${series.chapterId}}) { clientMutationId } }",
        )

    private fun insertExtension(
        pkgName: String,
        contentWarning: ContentWarning,
    ): Int =
        transaction {
            ExtensionTable
                .insertAndGetId {
                    it[ExtensionTable.apkName] = "$pkgName.apk"
                    it[ExtensionTable.name] = pkgName
                    it[ExtensionTable.pkgName] = pkgName
                    it[ExtensionTable.versionName] = "1.0"
                    it[ExtensionTable.versionCode] = 1
                    it[ExtensionTable.lang] = "en"
                    it[ExtensionTable.extensionLib] = "1.0"
                    it[ExtensionTable.contentWarning] = contentWarning.ordinal
                    it[ExtensionTable.isInstalled] = true
                }.value
        }

    private fun insertSource(
        id: Long,
        pkgName: String,
        contentWarning: ContentWarning,
    ) {
        val extensionId = insertExtension(pkgName, contentWarning)
        transaction {
            SourceTable.insert {
                it[SourceTable.id] = EntityID(id, SourceTable)
                it[SourceTable.name] = pkgName
                it[SourceTable.lang] = "en"
                it[SourceTable.extension] = EntityID(extensionId, ExtensionTable)
                it[SourceTable.contentWarning] = contentWarning.ordinal
            }
        }
        GetSource.registerSource(id to TestSource(id))
    }

    private fun createSeries(
        title: String,
        sourceId: Long,
    ): Series {
        val mangaId =
            transaction {
                MangaTable
                    .insertAndGetId {
                        it[MangaTable.title] = title
                        it[MangaTable.url] = title
                        it[MangaTable.sourceReference] = sourceId
                    }.value
            }
        transaction {
            listOf(restricted.id, granted.id).forEach { userId ->
                MangaUserTable.insert {
                    it[MangaUserTable.manga] = mangaId
                    it[MangaUserTable.user] = userId
                    it[MangaUserTable.inLibrary] = true
                }
            }
        }
        createChapters(mangaId, 1, read = false)
        val chapterId =
            transaction {
                ChapterTable
                    .selectAll()
                    .where { ChapterTable.manga eq mangaId }
                    .first()[ChapterTable.id]
                    .value
            }
        return Series(
            mangaId = mangaId,
            chapterId = chapterId,
            recordId = createTrackRecord(mangaId, restricted.id),
            grantedRecordId = createTrackRecord(mangaId, granted.id),
            sourceId = sourceId,
            title = title,
        )
    }

    private fun createTrackRecord(
        mangaId: Int,
        userId: Int,
    ): Int =
        transaction {
            TrackRecordTable
                .insertAndGetId {
                    it[TrackRecordTable.mangaId] = mangaId
                    it[TrackRecordTable.trackerId] = 1
                    it[TrackRecordTable.remoteId] = 100L
                    it[TrackRecordTable.title] = "Tracked"
                    it[TrackRecordTable.lastChapterRead] = 5.0
                    it[TrackRecordTable.totalChapters] = 10
                    it[TrackRecordTable.status] = 1
                    it[TrackRecordTable.score] = 0.0
                    it[TrackRecordTable.remoteUrl] = "https://example.com/track"
                    it[TrackRecordTable.startDate] = 0L
                    it[TrackRecordTable.finishDate] = 0L
                    it[TrackRecordTable.user] = userId
                }.value
        }

    private fun accountRows(userId: Int): List<List<Any?>> =
        transaction {
            val mangaRows =
                MangaUserTable
                    .selectAll()
                    .where { MangaUserTable.user eq userId }
                    .map { listOf(it[MangaUserTable.manga].value, it[MangaUserTable.inLibrary]) }
            val chapterRows =
                ChapterUserTable
                    .selectAll()
                    .where { ChapterUserTable.user eq userId }
                    .map { listOf(it[ChapterUserTable.chapter].value, it[ChapterUserTable.isRead], it[ChapterUserTable.lastPageRead]) }
            val mangaMetaRows =
                MangaMetaTable
                    .selectAll()
                    .where { MangaMetaTable.user eq userId }
                    .map { listOf(it[MangaMetaTable.ref].value, it[MangaMetaTable.key], it[MangaMetaTable.value]) }
            val chapterMetaRows =
                ChapterMetaTable
                    .selectAll()
                    .where { ChapterMetaTable.user eq userId }
                    .map { listOf(it[ChapterMetaTable.ref].value, it[ChapterMetaTable.key], it[ChapterMetaTable.value]) }
            val recordRows =
                TrackRecordTable
                    .selectAll()
                    .where { TrackRecordTable.user eq userId }
                    .map { listOf(it[TrackRecordTable.id].value, it[TrackRecordTable.status], it[TrackRecordTable.lastChapterRead]) }
            mangaRows + chapterRows + mangaMetaRows + chapterMetaRows + recordRows
        }

    private fun filtered(
        field: String,
        ids: List<Int>,
        user: UserType,
    ): GraphQLResponse<*> {
        val query = "query(\$ids: [Int!]!) { $field(filter: { id: { in: \$ids } }) { totalCount nodes { id } } }"
        return graphql(query, mapOf("ids" to ids), user = user).noErrors()
    }

    private fun assertOnlySafeListed(
        field: String,
        ids: List<Int>,
        safeId: Int,
    ) {
        val response = filtered(field, ids, restricted)
        assertEquals(setOf("$safeId"), nodeValues(response, field, "id"), "restricted $field")
        assertEquals(1, response.total(field))
    }

    private fun idsOf(
        field: String,
        ids: List<Int>,
        user: UserType,
    ): Set<String> = nodeValues(filtered(field, ids, user), field, "id")

    private fun GraphQLResponse<*>.total(field: String): Int = dataPath(field, "totalCount") as Int

    private fun nodeValues(
        response: GraphQLResponse<*>,
        field: String,
        key: String,
    ): Set<String> = (response.dataPath(field, "nodes") as List<*>).map { (it as Map<*, *>)[key].toString() }.toSet()

    private fun queueMangaIds(response: GraphQLResponse<*>): Set<String> =
        (response.dataPath("downloadStatus", "queue") as List<*>)
            .map { ((it as Map<*, *>)["manga"] as Map<*, *>)["id"].toString() }
            .toSet()

    private fun GraphQLResponse<*>.noErrors(): GraphQLResponse<*> = also { it.assertNoErrors() }

    private fun GraphQLResponse<*>.assertForbidden() {
        assertTrue(errors?.any { it.message.contains("Forbidden") } == true, "Expected Forbidden but got: $errors")
    }

    private fun adultPackage(
        pkgName: String,
        versionCode: Int,
        metaData: List<AndroidManifestParser.MetaData> = emptyList(),
    ): Extension.ExtensionPackage {
        val file = Path(Injekt.get<ApplicationDirs>().extensionsRoot) / "$pkgName-$versionCode.jar"
        file.createParentDirectories()
        file.outputStream().close()
        val manifest =
            AndroidManifestParser.AndroidManifest(
                packageName = pkgName,
                versionCode = versionCode,
                versionName = "1.5.$versionCode",
                usesFeatures = listOf(AndroidManifestParser.UsesFeature(EXTENSION_FEATURE)),
                application =
                    AndroidManifestParser.Application(
                        metaData = listOf(AndroidManifestParser.MetaData(METADATA_SOURCE_CLASS, ".Source")) + metaData,
                    ),
            )
        return Extension.ExtensionPackage.Jar(file, manifest)
    }

    private fun extensionStateOf(pkgNames: List<String>): List<Any?> =
        transaction {
            ExtensionTable
                .selectAll()
                .where { ExtensionTable.pkgName inList pkgNames }
                .map {
                    listOf(
                        it[ExtensionTable.pkgName],
                        it[ExtensionTable.isInstalled],
                        it[ExtensionTable.versionCode],
                        it[ExtensionTable.contentWarning],
                    )
                }.sortedBy { it[0].toString() }
        }

    private fun extensionsRootEntries(): List<String> {
        val root = Path(Injekt.get<ApplicationDirs>().extensionsRoot)
        return if (root.exists()) root.listDirectoryEntries().map { it.fileName.toString() }.sorted() else emptyList()
    }

    private fun status(path: String): Int {
        val request =
            Request
                .Builder()
                .url("http://127.0.0.1:${app.port()}/api/v1/$path")
                .method("GET", null)
                .build()
        return OkHttpClient().newCall(request).execute().use { it.code }
    }
}
