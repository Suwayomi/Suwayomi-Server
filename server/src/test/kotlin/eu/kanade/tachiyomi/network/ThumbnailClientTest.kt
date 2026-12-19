package eu.kanade.tachiyomi.network

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.sun.net.httpserver.HttpServer
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.TestInstance
import suwayomi.tachidesk.manga.impl.Manga
import suwayomi.tachidesk.manga.impl.Page
import suwayomi.tachidesk.manga.impl.util.getChapterCachePath
import suwayomi.tachidesk.manga.impl.util.lang.EMPTY
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.PageTable
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import xyz.nulldev.androidcompat.util.SafePath
import java.io.File
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ThumbnailClientTest : ApplicationTest() {
    private val network: NetworkHelper by lazy { Injekt.get() }
    private val applicationDirs: ApplicationDirs by injectLazy()
    private val customSource = TestImageSource()

    @AfterEach
    fun cleanUp() {
        GetSource.unregisterSource(customSource.id)
        File(applicationDirs.tempMangaCacheRoot, SafePath.buildValidFilename(customSource.toString())).deleteRecursively()
        File(applicationDirs.tempThumbnailCacheRoot).deleteRecursively()
        clearTables(PageTable, ChapterTable, MangaTable)
    }

    @Test
    fun defaultClientsReuseInstancesOnDedicatedDispatchers() {
        assertNotSame(network.client.dispatcher, network.imageDispatcher)
        assertNotSame(network.client.dispatcher, network.thumbnailDispatcher)
        assertNotSame(network.imageDispatcher, network.thumbnailDispatcher)

        assertSame(network.imageClient(), network.imageClient(network.client))
        assertSame(network.thumbnailClient(), network.thumbnailClient(network.client))
        assertSame(network.imageDispatcher, network.imageClient().dispatcher)
        assertSame(network.thumbnailDispatcher, network.thumbnailClient().dispatcher)

        val defaultOkHttp = OkHttpClient()
        assertEquals(defaultOkHttp.dispatcher.maxRequests, network.imageDispatcher.maxRequests)
        assertEquals(defaultOkHttp.dispatcher.maxRequestsPerHost, network.imageDispatcher.maxRequestsPerHost)
        assertEquals(defaultOkHttp.dispatcher.maxRequests, network.thumbnailDispatcher.maxRequests)
        assertEquals(defaultOkHttp.dispatcher.maxRequestsPerHost, network.thumbnailDispatcher.maxRequestsPerHost)
    }

    @Test
    fun imageClientKeepsBaseTimeoutsWhileThumbnailClientCapsTimeoutsWithoutLooseningStricterCustomOnes() {
        val imageClient = network.imageClient()
        assertEquals(network.client.connectTimeoutMillis, imageClient.connectTimeoutMillis)
        assertEquals(network.client.readTimeoutMillis, imageClient.readTimeoutMillis)
        assertEquals(network.client.callTimeoutMillis, imageClient.callTimeoutMillis)

        val thumbnailClient = network.thumbnailClient()
        assertEquals(10_000, thumbnailClient.connectTimeoutMillis)
        assertEquals(15_000, thumbnailClient.readTimeoutMillis)
        assertEquals(15_000, thumbnailClient.callTimeoutMillis)

        val stricterSourceClient =
            network.client
                .newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .callTimeout(8, TimeUnit.SECONDS)
                .build()
        val stricterThumbnailClient = network.thumbnailClient(stricterSourceClient)
        assertEquals(4_000, stricterThumbnailClient.connectTimeoutMillis)
        assertEquals(6_000, stricterThumbnailClient.readTimeoutMillis)
        assertEquals(8_000, stricterThumbnailClient.callTimeoutMillis)

        val unboundedSourceClient =
            network.client
                .newBuilder()
                .connectTimeout(0, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .build()
        val cappedThumbnailClient = network.thumbnailClient(unboundedSourceClient)
        assertEquals(10_000, cappedThumbnailClient.connectTimeoutMillis)
        assertEquals(15_000, cappedThumbnailClient.readTimeoutMillis)
        assertEquals(15_000, cappedThumbnailClient.callTimeoutMillis)
    }

    @Test
    fun customSourceClientKeepsInterceptorsCookieJarAndConnectionPool() {
        val markerTriggered = AtomicBoolean(false)
        val markerInterceptor =
            Interceptor { chain ->
                markerTriggered.set(true)
                chain.proceed(chain.request())
            }
        val customCookieJar =
            object : CookieJar {
                override fun saveFromResponse(
                    url: HttpUrl,
                    cookies: List<Cookie>,
                ) = Unit

                override fun loadForRequest(url: HttpUrl): List<Cookie> = emptyList()
            }
        val customBase =
            network.client
                .newBuilder()
                .cookieJar(customCookieJar)
                .addInterceptor(markerInterceptor)
                .build()

        val imageDerived = network.imageClient(customBase)
        val thumbnailDerived = network.thumbnailClient(customBase)

        assertTrue(markerInterceptor in imageDerived.interceptors)
        assertTrue(markerInterceptor in thumbnailDerived.interceptors)
        assertSame(customCookieJar, imageDerived.cookieJar)
        assertSame(customCookieJar, thumbnailDerived.cookieJar)
        assertSame(customBase.connectionPool, imageDerived.connectionPool)
        assertSame(customBase.connectionPool, thumbnailDerived.connectionPool)
        assertSame(network.imageDispatcher, imageDerived.dispatcher)
        assertSame(network.thumbnailDispatcher, thumbnailDerived.dispatcher)
    }

    @Test
    fun stalledThumbnailSlotsDoNotBlockMetadataOrPageCallsToSameHost() =
        runBlocking {
            val perHostLimit = network.thumbnailDispatcher.maxRequestsPerHost
            val enteredStall = CountDownLatch(perHostLimit)
            val releaseStall = CountDownLatch(1)
            val serverExecutor = Executors.newCachedThreadPool()
            val server =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    executor = serverExecutor
                    createContext("/stall") { exchange ->
                        enteredStall.countDown()
                        releaseStall.await(10, TimeUnit.SECONDS)
                        exchange.sendResponseHeaders(200, 0)
                        exchange.responseBody.close()
                    }
                    createContext("/fast") { exchange ->
                        val body = "ok".toByteArray()
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    }
                    start()
                }

            try {
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val stalledThumbnails =
                    (1..(perHostLimit + 2)).map {
                        async(Dispatchers.IO) {
                            runCatching {
                                network
                                    .thumbnailClient()
                                    .newCall(Request.Builder().url("$baseUrl/stall").build())
                                    .await()
                                    .close()
                            }
                        }
                    }

                assertTrue(enteredStall.await(5, TimeUnit.SECONDS))

                withTimeout(3_000) {
                    val metadataStatus =
                        network.client
                            .newCall(Request.Builder().url("$baseUrl/fast").build())
                            .await()
                            .use { it.code }
                    val pageStatus =
                        network
                            .imageClient()
                            .newCall(Request.Builder().url("$baseUrl/fast").build())
                            .await()
                            .use { it.code }

                    assertEquals(200, metadataStatus)
                    assertEquals(200, pageStatus)
                }

                releaseStall.countDown()
                stalledThumbnails.awaitAll()
            } finally {
                releaseStall.countDown()
                server.stop(0)
                serverExecutor.shutdownNow()
            }
        }

    @Test
    fun pageAndThumbnailPipelinesRunOnRespectiveDispatchersWithSourceCustomClient() =
        runBlocking {
            val pageHits = AtomicInteger()
            val coverHits = AtomicInteger()
            val server =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    createContext("/page.png") { exchange ->
                        pageHits.incrementAndGet()
                        val status = if (exchange.requestHeaders.getFirst("X-Source-Client") == "custom") 200 else 403
                        exchange.responseHeaders.add("Content-Type", "image/png")
                        exchange.sendResponseHeaders(status, PNG_BYTES.size.toLong())
                        exchange.responseBody.use { it.write(PNG_BYTES) }
                    }
                    createContext("/cover.png") { exchange ->
                        coverHits.incrementAndGet()
                        val status = if (exchange.requestHeaders.getFirst("X-Source-Client") == "custom") 200 else 403
                        exchange.responseHeaders.add("Content-Type", "image/png")
                        exchange.sendResponseHeaders(status, PNG_BYTES.size.toLong())
                        exchange.responseBody.use { it.write(PNG_BYTES) }
                    }
                    start()
                }

            try {
                customSource.resetDispatcherObservations()
                GetSource.registerSource(customSource.id to customSource)
                val baseUrl = "http://127.0.0.1:${server.address.port}"
                val (mangaId, chapterId) = insertMangaAndPageFixture(coverUrl = "$baseUrl/cover.png", pageUrl = "$baseUrl/page.png")

                val (pageStream, pageMime) = Page.getPageImage(mangaId = mangaId, chapterId = chapterId, index = 0)
                assertContentEquals(PNG_BYTES, pageStream.use { it.readBytes() })
                assertEquals("image/png", pageMime)
                assertEquals(1, pageHits.get())
                assertTrue(customSource.observedOnImageDispatcher.isCompleted)
                assertTrue(File(getChapterCachePath(mangaId, chapterId), "001.png").isFile)

                val (coverStream, coverMime) = Manga.getMangaThumbnail(mangaId)
                assertContentEquals(PNG_BYTES, coverStream.use { it.readBytes() })
                assertEquals("image/png", coverMime)
                assertEquals(1, coverHits.get())
                assertTrue(customSource.observedOnThumbnailDispatcher.isCompleted)
                assertEquals(15_000, customSource.observedThumbnailCallTimeoutMillis.get())
            } finally {
                server.stop(0)
            }
        }

    private fun insertMangaAndPageFixture(
        coverUrl: String,
        pageUrl: String,
    ): Pair<Int, Int> {
        val mangaId =
            transaction {
                MangaTable
                    .insertAndGetId {
                        it[title] = "IMAGE_CLIENT_TEST"
                        it[url] = "IMAGE_CLIENT_TEST/$pageUrl"
                        it[thumbnail_url] = coverUrl
                        it[sourceReference] = customSource.id
                        it[initialized] = true
                    }.value
            }
        val chapterId =
            transaction {
                ChapterTable
                    .insertAndGetId {
                        it[url] = "IMAGE_CLIENT_TEST/$mangaId"
                        it[name] = "Chapter 1"
                        it[sourceOrder] = 1
                        it[manga] = mangaId
                        it[pageCount] = 1
                        it[memo] = JsonObject.EMPTY
                    }.value
            }
        transaction {
            PageTable.insert {
                it[index] = 0
                it[url] = "IMAGE_CLIENT_TEST/$mangaId/0"
                it[imageUrl] = pageUrl
                it[chapter] = chapterId
            }
        }
        return mangaId to chapterId
    }

    private inner class TestImageSource : HttpSource() {
        override val id: Long = 77_001_001L
        override val name: String = "TestImageSource"
        override val baseUrl: String = "http://127.0.0.1"
        override val lang: String = "en"
        override val supportsLatest: Boolean = false
        var observedOnImageDispatcher = CompletableDeferred<Unit>()
        var observedOnThumbnailDispatcher = CompletableDeferred<Unit>()
        val observedThumbnailCallTimeoutMillis = AtomicInteger(0)

        fun resetDispatcherObservations() {
            observedOnImageDispatcher = CompletableDeferred()
            observedOnThumbnailDispatcher = CompletableDeferred()
            observedThumbnailCallTimeoutMillis.set(0)
        }

        override val client: OkHttpClient by lazy {
            network.client
                .newBuilder()
                .addInterceptor { chain ->
                    val call = chain.call()
                    if (call in network.imageDispatcher.runningCalls()) {
                        observedOnImageDispatcher.complete(Unit)
                    }
                    if (call in network.thumbnailDispatcher.runningCalls()) {
                        val timeoutMillis = TimeUnit.NANOSECONDS.toMillis(call.timeout().timeoutNanos()).toInt()
                        observedThumbnailCallTimeoutMillis.set(timeoutMillis)
                        observedOnThumbnailDispatcher.complete(Unit)
                    }
                    chain.proceed(
                        chain
                            .request()
                            .newBuilder()
                            .header("X-Source-Client", "custom")
                            .build(),
                    )
                }.build()
        }
    }
}

private val PNG_BYTES: ByteArray =
    Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAACklEQVR4nGMAAQAABQABDQottAAAAABJRU5ErkJggg==",
    )
