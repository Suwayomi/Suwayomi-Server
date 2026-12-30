package suwayomi.tachidesk.manga.impl.download

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.manga.impl.ChapterDownloadHelper
import suwayomi.tachidesk.manga.impl.chapter.getChapterDownloadReadyById
import suwayomi.tachidesk.manga.impl.download.model.DownloadState
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Error
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Queued
import suwayomi.tachidesk.manga.impl.download.model.Status
import suwayomi.tachidesk.manga.model.dataclass.ChapterDataClass
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.createChapters
import suwayomi.tachidesk.test.createLibraryManga
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadManagerBatchTest : ApplicationTest() {
    @Test
    fun waitingSourceDoesNotBlockAnotherAndStoppingPreventsResumption() =
        runBlocking {
            DownloadManager.clear()
            val enabled = serverConfig.downloadBatchLimitEnabled.value
            val size = serverConfig.downloadBatchSize.value
            val cooldown = serverConfig.downloadBatchCooldownMinutes.value
            val parallel = serverConfig.maxSourcesInParallel.value
            val mangaIds = listOf(createLibraryManga("batch source one"), createLibraryManga("batch source two"))
            transaction {
                MangaTable.update({ MangaTable.id eq mangaIds[1] }) { it[sourceReference] = 2 }
            }
            createChapters(mangaIds[0], 2, false)
            createChapters(mangaIds[1], 1, false)
            val chapters =
                transaction {
                    ChapterTable
                        .select(ChapterTable.id, ChapterTable.manga)
                        .where { ChapterTable.manga inList mangaIds }
                        .groupBy({ it[ChapterTable.manga].value }, { it[ChapterTable.id].value })
                }
            val first = chapters.getValue(mangaIds[0])
            val second = chapters.getValue(mangaIds[1]).single()
            mockkStatic(::getChapterDownloadReadyById)
            mockkObject(ChapterDownloadHelper)
            try {
                coEvery { getChapterDownloadReadyById(any(), any()) } throws IOException("source failure")
                val chapter = mockk<ChapterDataClass>()
                every { chapter.pageCount } returns 1
                coEvery { getChapterDownloadReadyById(any(), first[0]) } returns chapter
                coEvery { ChapterDownloadHelper.download(any(), any(), any(), any(), any()) } returns true
                serverConfig.maxSourcesInParallel.value = 1
                serverConfig.downloadBatchSize.value = 1
                serverConfig.downloadBatchCooldownMinutes.value = 1
                serverConfig.downloadBatchLimitEnabled.value = true

                DownloadManager.enqueue(listOf(first[0]))
                withTimeout(10_000) {
                    while (DownloadManager.getStatus().queue.any { it.chapterId == first[0] }) {
                        delay(50)
                    }
                }
                DownloadManager.enqueue(listOf(first[1], second))
                waitForState(second, Error)
                assertEquals(Queued, chapterState(first[1]))
                assertEquals(Status.Started, DownloadManager.getStatus().status)

                DownloadManager.stop()
                serverConfig.downloadBatchLimitEnabled.value = false
                delay(1_500)
                assertEquals(Queued, chapterState(first[1]))
                assertEquals(Status.Stopped, DownloadManager.getStatus().status)

                DownloadManager.start()
                waitForState(first[1], Error)
            } finally {
                DownloadManager.clear()
                serverConfig.downloadBatchLimitEnabled.value = enabled
                serverConfig.downloadBatchSize.value = size
                serverConfig.downloadBatchCooldownMinutes.value = cooldown
                serverConfig.maxSourcesInParallel.value = parallel
                unmockkObject(ChapterDownloadHelper)
                unmockkStatic(::getChapterDownloadReadyById)
                transaction {
                    ChapterUserTable.deleteWhere { ChapterUserTable.chapter inList (first + second) }
                    ChapterTable.deleteWhere { ChapterTable.id inList (first + second) }
                    MangaUserTable.deleteWhere { MangaUserTable.manga inList mangaIds }
                    MangaTable.deleteWhere { MangaTable.id inList mangaIds }
                }
            }
        }

    private suspend fun waitForState(
        chapterId: Int,
        state: DownloadState,
    ) {
        withTimeout(10_000) {
            while (chapterState(chapterId) != state) {
                delay(50)
            }
        }
    }

    private fun chapterState(chapterId: Int): DownloadState? =
        DownloadManager
            .getStatus()
            .queue
            .firstOrNull { it.chapterId == chapterId }
            ?.state
}
