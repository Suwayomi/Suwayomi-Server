package suwayomi.tachidesk.manga.impl.track.tracker.mangabaka

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.impl.track.tracker.model.Track
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.assertEquals

class MangaBakaTotalChaptersTest : ApplicationTest() {
    @Test
    fun `total chapters are set for ended series`() {
        assertTotalChapters(141, "completed", "\"141\"")
        assertTotalChapters(558, "cancelled", "\"558\"")
        assertTotalChapters(24, "completed", "\"24.5\"")
    }

    @Test
    fun `total chapters are not set for other series or without a total`() {
        assertTotalChapters(0, "releasing", "\"1202\"")
        assertTotalChapters(0, "hiatus", "\"420\"")
        assertTotalChapters(0, "completed", "null")
    }

    private fun assertTotalChapters(
        expected: Int,
        status: String,
        totalChapters: String,
    ) = runBlocking {
        val api = api(status, totalChapters)
        val tracker = spyk(MangaBaka(TrackerManager.MANGABAKA))
        coEvery { tracker.api(USER_ID) } returns api

        assertEquals(expected, api.search("title").single().total_chapters, "search, $status")
        assertEquals(expected, tracker.refresh(USER_ID, track(totalChapters = 7)).total_chapters, "refresh, $status")
    }

    private fun track(totalChapters: Int): Track =
        Track.create(TrackerManager.MANGABAKA).apply {
            remote_id = 4024
            title = "Title"
            total_chapters = totalChapters
        }

    private fun api(
        status: String,
        totalChapters: String,
    ): MangaBakaApi {
        val series =
            """
            {
                "id": 4024, "cover": {"x250": {"x1": null}}, "authors": [], "artists": [], "description": null,
                "published": {"start_date": "2009-09-09"}, "status": "$status", "type": "manga", "rating": null,
                "titles": [], "total_chapters": $totalChapters
            }
            """.trimIndent()
        val libraryEntry =
            """
            {
                "state": "reading", "start_date": null, "finish_date": null, "is_private": false,
                "progress_chapter": 5, "rating": null
            }
            """.trimIndent()

        val client =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val path = chain.request().url.encodedPath
                    val data =
                        when {
                            path.endsWith("/series/search") -> "[$series]"
                            path.contains("/my/library/") -> libraryEntry
                            else -> series
                        }
                    Response
                        .Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("""{"data": $data}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }.build()
        val auth = mockk<MangaBakaInterceptor>()
        every { auth.intercept(any()) } answers { firstArg<Interceptor.Chain>().let { it.proceed(it.request()) } }

        return MangaBakaApi(TrackerManager.MANGABAKA, client, auth)
    }

    private companion object {
        const val USER_ID = 1
    }
}
