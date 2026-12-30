package suwayomi.tachidesk.manga.impl.download

import io.mockk.coEvery
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import suwayomi.tachidesk.manga.impl.chapter.getChapterDownloadReadyById
import suwayomi.tachidesk.manga.impl.download.model.DownloadQueueItem
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Error
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Queued
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class DownloaderBatchTest {
    @Test
    fun retriesCountOnceAndTheNextChapterWaits() =
        runTest {
            mockkStatic(::getChapterDownloadReadyById)
            try {
                var attempts = 0
                coEvery { getChapterDownloadReadyById(any(), any()) } coAnswers {
                    attempts++
                    throw IOException("source failure")
                }
                var time = 0L
                val limiter = DownloadBatchLimiter(emptySet(), {}, { time })
                val queue = CopyOnWriteArrayList(listOf(DownloadQueueItem(1, 0, 1, 123, 0), DownloadQueueItem(2, 1, 1, 123, 0)))
                val downloader =
                    Downloader(
                        scope = this,
                        sourceId = 123,
                        downloadQueue = queue,
                        notifier = { _, _ -> },
                        onComplete = {},
                        onDownloadFinished = {},
                        cooldownRemainingMillis = { limiter.remainingMillis(123, 1, 5) },
                        onChapterCompleted = { limiter.completed(123, 1, 5) },
                    )

                downloader.start()
                advanceUntilIdle()
                assertEquals(3, attempts)
                assertEquals(Error, queue[0].state)
                assertEquals(Queued, queue[1].state)
                assertEquals(300_000, limiter.remainingMillis(123, 1, 5))

                time = 300_000
                downloader.start()
                advanceUntilIdle()
                assertEquals(6, attempts)
                assertEquals(Error, queue[1].state)
            } finally {
                unmockkStatic(::getChapterDownloadReadyById)
            }
        }

    @Test
    fun stoppingAnInProgressDownloadDoesNotCountIt() =
        runTest {
            mockkStatic(::getChapterDownloadReadyById)
            try {
                coEvery { getChapterDownloadReadyById(any(), any()) } coAnswers { awaitCancellation() }
                val queue = CopyOnWriteArrayList(listOf(DownloadQueueItem(1, 0, 1, 123, 0)))
                var completed = 0
                val downloader =
                    Downloader(
                        scope = this,
                        sourceId = 123,
                        downloadQueue = queue,
                        notifier = { _, _ -> },
                        onComplete = {},
                        onDownloadFinished = {},
                        cooldownRemainingMillis = { 0 },
                        onChapterCompleted = { completed++ },
                    )

                downloader.start()
                runCurrent()
                downloader.stop()
                assertEquals(0, completed)
                assertEquals(Queued, queue.single().state)
            } finally {
                unmockkStatic(::getChapterDownloadReadyById)
            }
        }
}
