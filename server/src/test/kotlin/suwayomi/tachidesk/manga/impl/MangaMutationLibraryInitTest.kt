package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.graphql.mutations.MangaMutation
import suwayomi.tachidesk.manga.impl.update.IUpdater
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaMetaTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MangaMutationLibraryInitTest : ApplicationTest() {
    companion object {
        private const val TEST_USER_ID = 1
        private const val TEST_SOURCE_ID = 9876543210123L
        private const val BROKEN_COVER_URL = "https://example.test/uploads/posts/hd/28272.webp"
        private const val REAL_COVER_URL = "https://example.test/uploads/posts/real/28272.png"

        // Valid 1x1 transparent PNG
        private val PNG_BYTES: ByteArray =
            Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=",
            )
    }

    private val applicationDirs: ApplicationDirs by injectLazy()

    private class FakeHttpSource(
        private val chaptersToReturn: List<SChapter> = emptyList(),
    ) : HttpSource() {
        val updateCallCount = AtomicInteger(0)

        override val id: Long = TEST_SOURCE_ID
        override val name: String = "FakeSource"
        override val baseUrl: String = "https://example.test"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false

        override val client: OkHttpClient =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val url = request.url.toString()
                    when (url) {
                        BROKEN_COVER_URL -> {
                            Response
                                .Builder()
                                .request(request)
                                .protocol(Protocol.HTTP_1_1)
                                .code(404)
                                .message("Not Found")
                                .body("Not Found".toResponseBody("text/plain".toMediaType()))
                                .build()
                        }

                        REAL_COVER_URL -> {
                            Response
                                .Builder()
                                .request(request)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(PNG_BYTES.toResponseBody("image/png".toMediaType()))
                                .build()
                        }

                        else -> {
                            Response
                                .Builder()
                                .request(request)
                                .protocol(Protocol.HTTP_1_1)
                                .code(404)
                                .message("Not Found")
                                .body("".toResponseBody("text/plain".toMediaType()))
                                .build()
                        }
                    }
                }.build()

        override suspend fun getMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate {
            updateCallCount.incrementAndGet()
            val updatedManga =
                SManga.create().apply {
                    url = manga.url
                    title = manga.title
                    thumbnail_url = REAL_COVER_URL
                    status = SManga.COMPLETED
                    description = "Fetched details"
                }
            return SMangaUpdate(updatedManga, chaptersToReturn)
        }

        override fun popularMangaRequest(page: Int): Request = throw UnsupportedOperationException()

        override fun popularMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()

        override fun latestUpdatesRequest(page: Int): Request = throw UnsupportedOperationException()

        override fun latestUpdatesParse(response: Response): MangasPage = throw UnsupportedOperationException()

        override fun searchMangaRequest(
            page: Int,
            query: String,
            filters: eu.kanade.tachiyomi.source.model.FilterList,
        ): Request = throw UnsupportedOperationException()

        override fun searchMangaParse(response: Response): MangasPage = throw UnsupportedOperationException()

        override fun mangaDetailsParse(response: Response): SManga = throw UnsupportedOperationException()

        override fun chapterListParse(response: Response): List<SChapter> = throw UnsupportedOperationException()

        override fun pageListParse(response: Response): List<Page> = throw UnsupportedOperationException()

        override fun imageUrlParse(response: Response): String = throw UnsupportedOperationException()
    }

    private fun createChaptersForSource(): List<SChapter> =
        listOf(
            SChapter.create().apply {
                url = "/reader/28272/2"
                name = "Issue #2"
                chapter_number = 2f
            },
            SChapter.create().apply {
                url = "/reader/28272/1"
                name = "Issue #1"
                chapter_number = 1f
            },
        )

    private fun insertTestManga(
        title: String,
        thumbnailUrl: String?,
        initialized: Boolean = false,
        inLibrary: Boolean = false,
        status: Int = SManga.UNKNOWN,
        chaptersLastFetchedAt: Long = 0L,
    ): Int =
        transaction {
            val mangaId =
                MangaTable
                    .insertAndGetId {
                        it[MangaTable.title] = title
                        it[MangaTable.url] = "/28272-$title.html"
                        it[MangaTable.sourceReference] = TEST_SOURCE_ID
                        it[MangaTable.thumbnail_url] = thumbnailUrl
                        it[MangaTable.initialized] = initialized
                        it[MangaTable.status] = status
                        it[MangaTable.chaptersLastFetchedAt] = chaptersLastFetchedAt
                    }.value
            if (inLibrary) {
                MangaUserTable.insert {
                    it[MangaUserTable.manga] = mangaId
                    it[MangaUserTable.user] = TEST_USER_ID
                    it[MangaUserTable.inLibrary] = true
                }
            }
            mangaId
        }

    @Test
    fun `adding already-initialized manga with unfetched chapters to library queues chapter fetch`() =
        runBlocking {
            val source = FakeHttpSource(chaptersToReturn = createChaptersForSource())
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val mangaId =
                insertTestManga(
                    title = "casanova",
                    thumbnailUrl = REAL_COVER_URL,
                    initialized = true,
                    inLibrary = false,
                    status = SManga.COMPLETED,
                    chaptersLastFetchedAt = 0L,
                )

            MangaMutation()
                .updateMangas(
                    TEST_USER_ID,
                    MangaMutation.UpdateMangasInput(
                        ids = listOf(mangaId),
                        patch = MangaMutation.UpdateMangaPatch(inLibrary = true),
                    ),
                ).get()

            var chapterCount = 0L
            repeat(50) {
                chapterCount =
                    transaction {
                        ChapterTable.selectAll().where { ChapterTable.manga eq mangaId }.count()
                    }
                if (chapterCount == 2L) return@repeat
                delay(100)
            }

            assertEquals(2L, chapterCount, "Chapters should be fetched when adding an initialized manga with chaptersLastFetchedAt == 0")
            val row = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
            assertTrue(row[MangaTable.chaptersLastFetchedAt] > 0L)
        }

    @Test
    fun `adding manga initialized by thumbnail 404 recovery still fetches chapters`() =
        runBlocking {
            val source = FakeHttpSource(chaptersToReturn = createChaptersForSource())
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val mangaId = insertTestManga(title = "hulk", thumbnailUrl = BROKEN_COVER_URL)

            // Thumbnail 404 recovery initializes manga details (leaving chaptersLastFetchedAt == 0)
            Manga.fetchMangaThumbnail(mangaId).first.use { it.readBytes() }
            val afterThumb = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
            assertTrue(afterThumb[MangaTable.initialized])
            assertEquals(0L, afterThumb[MangaTable.chaptersLastFetchedAt])

            MangaMutation()
                .updateMangas(
                    TEST_USER_ID,
                    MangaMutation.UpdateMangasInput(
                        ids = listOf(mangaId),
                        patch = MangaMutation.UpdateMangaPatch(inLibrary = true),
                    ),
                ).get()

            var chapterCount = 0L
            repeat(50) {
                chapterCount =
                    transaction {
                        ChapterTable.selectAll().where { ChapterTable.manga eq mangaId }.count()
                    }
                if (chapterCount == 2L) return@repeat
                delay(100)
            }

            assertEquals(2L, chapterCount, "Chapters should be fetched after thumbnail-only initialization")
        }

    @Test
    fun `adding initialized manga with chapters already fetched does not re-queue updater`() =
        runBlocking {
            val source = FakeHttpSource(chaptersToReturn = createChaptersForSource())
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val mangaId =
                insertTestManga(
                    title = "already-fetched",
                    thumbnailUrl = REAL_COVER_URL,
                    initialized = true,
                    inLibrary = false,
                    status = SManga.COMPLETED,
                    chaptersLastFetchedAt = 1_700_000_000L,
                )

            MangaMutation()
                .updateMangas(
                    TEST_USER_ID,
                    MangaMutation.UpdateMangasInput(
                        ids = listOf(mangaId),
                        patch = MangaMutation.UpdateMangaPatch(inLibrary = true),
                    ),
                ).get()

            delay(300)

            assertEquals(0, source.updateCallCount.get(), "Initialized manga with fetched chapters should not be re-queued")
        }

    @Test
    fun `removing uninitialized manga from library does not queue updater`() =
        runBlocking {
            val source = FakeHttpSource(chaptersToReturn = createChaptersForSource())
            GetSource.registerSource(TEST_SOURCE_ID to source)

            val mangaId =
                insertTestManga(
                    title = "removed",
                    thumbnailUrl = REAL_COVER_URL,
                    initialized = false,
                    inLibrary = true,
                    chaptersLastFetchedAt = 0L,
                )

            MangaMutation()
                .updateMangas(
                    TEST_USER_ID,
                    MangaMutation.UpdateMangasInput(
                        ids = listOf(mangaId),
                        patch = MangaMutation.UpdateMangaPatch(inLibrary = false),
                    ),
                ).get()

            delay(300)

            assertEquals(0, source.updateCallCount.get(), "Removing from library should not trigger updater")
            val chapterCount = transaction { ChapterTable.selectAll().where { ChapterTable.manga eq mangaId }.count() }
            assertEquals(0L, chapterCount)
        }

    @AfterEach
    internal fun tearDown() {
        Injekt.get<IUpdater>().reset()
        GetSource.unregisterSource(TEST_SOURCE_ID)
        File(applicationDirs.tempThumbnailCacheRoot).deleteRecursively()
        File(applicationDirs.thumbnailDownloadsRoot).deleteRecursively()
        clearTables(
            ChapterUserTable,
            ChapterTable,
            MangaMetaTable,
            MangaUserTable,
            MangaTable,
        )
    }
}
