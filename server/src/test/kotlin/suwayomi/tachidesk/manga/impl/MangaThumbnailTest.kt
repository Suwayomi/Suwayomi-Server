package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.local.LocalSource
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.graphql.mutations.ImageMutation
import suwayomi.tachidesk.manga.impl.util.network.isHostUnreachable
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MangaThumbnailTest : ApplicationTest() {
    private val applicationDirs: ApplicationDirs by injectLazy()
    private val testSource = CoverTestHttpSource()
    private lateinit var clock: TestTimeSource

    @BeforeEach
    fun setUp() {
        clock = TestTimeSource()
        Manga.resetThumbnailFailureCache(clock)
        LocalSource.register()
        GetSource.registerSource(testSource.id to testSource)
    }

    @AfterEach
    fun tearDown() {
        Manga.resetThumbnailFailureCache()
        GetSource.unregisterSource(testSource.id)
        File(applicationDirs.tempThumbnailCacheRoot).deleteRecursively()
        File(applicationDirs.thumbnailDownloadsRoot).deleteRecursively()
        clearTables(MangaUserTable, MangaTable)
    }

    @Test
    fun concurrentInLibraryRequestsShareSingleUpstreamCoverFetch() =
        runBlocking {
            val coverHits = AtomicInteger(0)
            val enteredFetch = CompletableDeferred<Unit>()
            val releaseFetch = CountDownLatch(1)
            val executor = Executors.newCachedThreadPool()
            val server =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    this.executor = executor
                    createContext("/cover.png") { exchange ->
                        coverHits.incrementAndGet()
                        enteredFetch.complete(Unit)
                        releaseFetch.await(5, TimeUnit.SECONDS)
                        exchange.responseHeaders.add("Content-Type", "image/png")
                        exchange.sendResponseHeaders(200, PNG_BYTES.size.toLong())
                        exchange.responseBody.use { it.write(PNG_BYTES) }
                    }
                    start()
                }

            try {
                val mangaId =
                    insertManga(
                        thumbnailUrl = "http://127.0.0.1:${server.address.port}/cover.png",
                        inLibrary = true,
                    )

                val tasks =
                    (1..8).map {
                        async(Dispatchers.IO) {
                            Manga.getMangaThumbnail(mangaId).first.use { it.readBytes() }
                        }
                    }

                enteredFetch.await()
                releaseFetch.countDown()
                val payloads = tasks.awaitAll()

                assertEquals(1, coverHits.get())
                payloads.forEach { assertContentEquals(PNG_BYTES, it) }
            } finally {
                releaseFetch.countDown()
                server.stop(0)
                executor.shutdownNow()
            }
        }

    @Test
    fun concurrentHttpErrorHerdHitsUpstreamOnceAndReplayDoesNotRollTtl() =
        runBlocking {
            val coverHits = AtomicInteger(0)
            val failMode = AtomicInteger(1)
            val enteredFetch = CompletableDeferred<Unit>()
            val releaseFetch = CountDownLatch(1)
            val executor = Executors.newCachedThreadPool()
            val server =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    this.executor = executor
                    createContext("/cover.png") { exchange ->
                        coverHits.incrementAndGet()
                        enteredFetch.complete(Unit)
                        releaseFetch.await(5, TimeUnit.SECONDS)
                        if (failMode.get() == 1) {
                            exchange.sendResponseHeaders(500, -1)
                            exchange.close()
                        } else {
                            exchange.responseHeaders.add("Content-Type", "image/png")
                            exchange.sendResponseHeaders(200, PNG_BYTES.size.toLong())
                            exchange.responseBody.use { it.write(PNG_BYTES) }
                        }
                    }
                    start()
                }

            try {
                val mangaId =
                    insertManga(
                        thumbnailUrl = "http://127.0.0.1:${server.address.port}/cover.png",
                        inLibrary = false,
                    )

                val tasks =
                    (1..8).map {
                        async(Dispatchers.IO) {
                            runCatching { Manga.getMangaThumbnail(mangaId) }.exceptionOrNull()
                        }
                    }

                enteredFetch.await()
                releaseFetch.countDown()
                val failures = tasks.awaitAll()

                assertEquals(1, coverHits.get())
                failures.forEach { error ->
                    assertTrue(error is HttpException && error.code == 500)
                }

                failMode.set(0)
                clock += 60.seconds
                val replayed = assertFailsWith<HttpException> { Manga.getMangaThumbnail(mangaId) }
                assertEquals(500, replayed.code)
                assertEquals(1, coverHits.get())

                clock += 31.seconds
                val (stream, mime) = Manga.getMangaThumbnail(mangaId)
                assertContentEquals(PNG_BYTES, stream.use { it.readBytes() })
                assertEquals("image/png", mime)
                assertEquals(2, coverHits.get())
            } finally {
                releaseFetch.countDown()
                server.stop(0)
                executor.shutdownNow()
            }
        }

    @Test
    fun unreachableHostFailurePreservesCauseClassificationOnReplayAndBypassesOnUrlChange() =
        runBlocking {
            val deadPort = ServerSocket(0).use { it.localPort }
            val detailsCalls = AtomicInteger(0)
            val deadUrl = "http://127.0.0.1:$deadPort/dead.png"
            testSource.onGetMangaDetails = {
                detailsCalls.incrementAndGet()
                SManga.create().apply {
                    title = "COVER_DEAD"
                    url = "/manga/dead"
                    thumbnail_url = deadUrl
                    initialized = true
                }
            }

            val mangaId = insertManga(thumbnailUrl = deadUrl, inLibrary = false)

            val initialError = assertFailsWith<IOException> { Manga.getMangaThumbnail(mangaId) }
            assertTrue(initialError.isHostUnreachable())
            assertEquals(1, detailsCalls.get())

            val replayedError = assertFailsWith<IOException> { Manga.getMangaThumbnail(mangaId) }
            assertTrue(replayedError.isHostUnreachable())
            assertEquals(1, detailsCalls.get())

            val liveHits = AtomicInteger(0)
            val server =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    createContext("/live.png") { exchange ->
                        liveHits.incrementAndGet()
                        exchange.responseHeaders.add("Content-Type", "image/png")
                        exchange.sendResponseHeaders(200, PNG_BYTES.size.toLong())
                        exchange.responseBody.use { it.write(PNG_BYTES) }
                    }
                    start()
                }

            try {
                val liveUrl = "http://127.0.0.1:${server.address.port}/live.png"
                transaction {
                    MangaTable.update({ MangaTable.id eq mangaId }) {
                        it[thumbnail_url] = liveUrl
                    }
                }

                val (stream, _) = Manga.getMangaThumbnail(mangaId)
                assertContentEquals(PNG_BYTES, stream.use { it.readBytes() })
                assertEquals(1, liveHits.get())
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun clearThumbnailUpdateDatabaseAndClearCachedImagesInvalidateNegativeCache() =
        runBlocking {
            val hits = AtomicInteger(0)
            val shouldFail = AtomicInteger(1)
            val server =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    createContext("/cover.png") { exchange ->
                        hits.incrementAndGet()
                        if (shouldFail.get() == 1) {
                            exchange.sendResponseHeaders(503, -1)
                            exchange.close()
                        } else {
                            exchange.responseHeaders.add("Content-Type", "image/png")
                            exchange.sendResponseHeaders(200, PNG_BYTES.size.toLong())
                            exchange.responseBody.use { it.write(PNG_BYTES) }
                        }
                    }
                    start()
                }

            try {
                val coverUrl = "http://127.0.0.1:${server.address.port}/cover.png"
                val mangaId = insertManga(thumbnailUrl = coverUrl, inLibrary = false)

                assertFailsWith<HttpException> { Manga.getMangaThumbnail(mangaId) }
                assertEquals(1, hits.get())

                Manga.clearThumbnail(mangaId)
                assertFailsWith<HttpException> { Manga.getMangaThumbnail(mangaId) }
                assertEquals(2, hits.get())

                val entry = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
                Manga.updateMangaDatabase(
                    entry,
                    testSource,
                    SManga.create().apply {
                        title = "COVER_TEST"
                        url = "/manga/1"
                        thumbnail_url = coverUrl
                    },
                )
                assertFailsWith<HttpException> { Manga.getMangaThumbnail(mangaId) }
                assertEquals(3, hits.get())

                shouldFail.set(0)
                ImageMutation().clearCachedImages(
                    ImageMutation.ClearCachedImagesInput(cachedThumbnails = true),
                )
                val (stream, _) = Manga.getMangaThumbnail(mangaId)
                assertContentEquals(PNG_BYTES, stream.use { it.readBytes() })
                assertEquals(4, hits.get())
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun staleCachedCoverIsServedWithoutRepeatedSourceHitsDuringFailureWindow() =
        runBlocking {
            val hits = AtomicInteger(0)
            val server =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    createContext("/cover.png") { exchange ->
                        hits.incrementAndGet()
                        exchange.sendResponseHeaders(500, -1)
                        exchange.close()
                    }
                    start()
                }

            try {
                val coverUrl = "http://127.0.0.1:${server.address.port}/cover.png"
                val mangaId =
                    insertManga(
                        thumbnailUrl = coverUrl,
                        inLibrary = false,
                        thumbnailUrlLastFetched = 10L,
                    )
                File(applicationDirs.tempThumbnailCacheRoot).mkdirs()
                val oldBytes = "preserved-old-cover".toByteArray()
                File(applicationDirs.tempThumbnailCacheRoot, "$mangaId.jpg").apply {
                    writeBytes(oldBytes)
                    setLastModified(1_000L)
                }

                val firstBytes = Manga.getMangaThumbnail(mangaId).first.use { it.readBytes() }
                val secondBytes = Manga.getMangaThumbnail(mangaId).first.use { it.readBytes() }

                assertContentEquals(oldBytes, firstBytes)
                assertContentEquals(oldBytes, secondBytes)
                assertEquals(1, hits.get())
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun localSourceMissingFileIsNotStoredInRemoteFailureCache() =
        runBlocking {
            val localFile = File(applicationDirs.tempThumbnailCacheRoot, "local-source-cover.png")
            localFile.delete()
            val mangaId =
                transaction {
                    MangaTable
                        .insertAndGetId {
                            it[title] = "LOCAL_COVER_TEST"
                            it[url] = "/local/1"
                            it[thumbnail_url] = localFile.absolutePath
                            it[sourceReference] = LocalSource.ID
                            it[initialized] = true
                        }.value
                }

            assertFailsWith<IOException> { Manga.getMangaThumbnail(mangaId) }

            localFile.parentFile.mkdirs()
            localFile.writeBytes(PNG_BYTES)

            val (stream, mime) = Manga.getMangaThumbnail(mangaId)
            assertContentEquals(PNG_BYTES, stream.use { it.readBytes() })
            assertEquals("image/png", mime)
        }

    @Test
    fun concurrentUrlUpdateDuringFailingFetchDoesNotPoisonNewUrlAndHealsLeftoverTmpFile() =
        runBlocking {
            val enteredOldFetch = CompletableDeferred<Unit>()
            val releaseOldFetch = CountDownLatch(1)
            val newHits = AtomicInteger(0)
            val noContentHits = AtomicInteger(0)
            val executor = Executors.newCachedThreadPool()
            val server =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    this.executor = executor
                    createContext("/old.png") { exchange ->
                        enteredOldFetch.complete(Unit)
                        releaseOldFetch.await(5, TimeUnit.SECONDS)
                        exchange.sendResponseHeaders(503, -1)
                        exchange.close()
                    }
                    createContext("/new.png") { exchange ->
                        newHits.incrementAndGet()
                        exchange.responseHeaders.add("Content-Type", "image/png")
                        exchange.sendResponseHeaders(200, PNG_BYTES.size.toLong())
                        exchange.responseBody.use { it.write(PNG_BYTES) }
                    }
                    createContext("/empty.png") { exchange ->
                        noContentHits.incrementAndGet()
                        exchange.sendResponseHeaders(204, -1)
                        exchange.close()
                    }
                    start()
                }

            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val mangaId = insertManga(thumbnailUrl = "$baseUrl/old.png", inLibrary = false)

                val inFlightOld =
                    async(Dispatchers.IO) {
                        assertFailsWith<HttpException> { Manga.getMangaThumbnail(mangaId) }
                    }
                enteredOldFetch.await()

                val entry = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
                Manga.updateMangaDatabase(
                    entry,
                    testSource,
                    SManga.create().apply {
                        title = "COVER_TEST"
                        url = "/manga/1"
                        thumbnail_url = "$baseUrl/new.png"
                    },
                )

                releaseOldFetch.countDown()
                assertEquals(503, inFlightOld.await().code)

                val (newStream, newMime) = Manga.getMangaThumbnail(mangaId)
                assertContentEquals(PNG_BYTES, newStream.use { it.readBytes() })
                assertEquals("image/png", newMime)
                assertEquals(1, newHits.get())

                val inLibraryId = insertManga(thumbnailUrl = "$baseUrl/new.png", inLibrary = true)
                File(applicationDirs.thumbnailDownloadsRoot).mkdirs()
                File(applicationDirs.thumbnailDownloadsRoot, "$inLibraryId.tmp").writeBytes("corrupt".toByteArray())

                val (healedStream, healedMime) = Manga.getMangaThumbnail(inLibraryId)
                assertContentEquals(PNG_BYTES, healedStream.use { it.readBytes() })
                assertEquals("image/png", healedMime)

                val noContentId = insertManga(thumbnailUrl = "$baseUrl/empty.png", inLibrary = false)
                assertEquals(204, assertFailsWith<HttpException> { Manga.getMangaThumbnail(noContentId) }.code)
                assertEquals(204, assertFailsWith<HttpException> { Manga.getMangaThumbnail(noContentId) }.code)
                assertEquals(1, noContentHits.get())
            } finally {
                releaseOldFetch.countDown()
                server.stop(0)
                executor.shutdownNow()
            }
        }

    private fun insertManga(
        thumbnailUrl: String,
        inLibrary: Boolean,
        thumbnailUrlLastFetched: Long = 0L,
    ): Int {
        val mangaId =
            transaction {
                MangaTable
                    .insertAndGetId {
                        it[title] = "COVER_TEST"
                        it[url] = "/manga/$thumbnailUrl"
                        it[thumbnail_url] = thumbnailUrl
                        it[this.thumbnailUrlLastFetched] = thumbnailUrlLastFetched
                        it[sourceReference] = testSource.id
                        it[initialized] = true
                    }.value
            }
        if (inLibrary) {
            transaction {
                MangaUserTable.insert {
                    it[user] = 1
                    it[manga] = mangaId
                    it[this.inLibrary] = true
                }
            }
        }
        return mangaId
    }

    private class CoverTestHttpSource : HttpSource() {
        override val id: Long = 77_002_002L
        override val name: String = "CoverTestHttpSource"
        override val baseUrl: String = "http://127.0.0.1"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false
        var onGetMangaDetails: (SManga) -> SManga = { it }

        override suspend fun getMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate = SMangaUpdate(onGetMangaDetails(manga), chapters)
    }
}

private val PNG_BYTES: ByteArray =
    Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAACklEQVR4nGMAAQAABQABDQottAAAAABJRU5ErkJggg==",
    )
