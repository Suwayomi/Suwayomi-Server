package suwayomi.tachidesk.manga.impl.download

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import suwayomi.tachidesk.manga.impl.download.model.DownloadQueueItem
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Error
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Queued
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DownloaderRetryBackoffTest {
    @Test
    fun `calculateRetryDelayMs grows exponentially and caps at MAX_RETRY_DELAY_MS`() {
        assertEquals(0L, Downloader.calculateRetryDelayMs(0))
        assertEquals(0L, Downloader.calculateRetryDelayMs(-1))
        assertEquals(2_000L, Downloader.calculateRetryDelayMs(1))
        assertEquals(4_000L, Downloader.calculateRetryDelayMs(2))
        assertEquals(8_000L, Downloader.calculateRetryDelayMs(3))
        assertEquals(16_000L, Downloader.calculateRetryDelayMs(4))
        assertEquals(32_000L, Downloader.calculateRetryDelayMs(5))
        assertEquals(60_000L, Downloader.calculateRetryDelayMs(6))
        assertEquals(60_000L, Downloader.calculateRetryDelayMs(100))
    }

    @Test
    fun `selectNextDownload skips items still waiting in backoff`() {
        val now = 10_000L
        val backingOff =
            DownloadQueueItem(chapterId = 1, chapterIndex = 1, mangaId = 1, sourceId = 42L, pageCount = 1).apply {
                state = Queued
                tries = 1
                nextRetryAt = now + 2_000L
            }
        val ready =
            DownloadQueueItem(chapterId = 2, chapterIndex = 2, mangaId = 1, sourceId = 42L, pageCount = 1).apply {
                state = Queued
            }
        val exhausted =
            DownloadQueueItem(chapterId = 3, chapterIndex = 3, mangaId = 1, sourceId = 42L, pageCount = 1).apply {
                state = Error
                tries = 3
            }

        assertSame(ready, Downloader.selectNextDownload(listOf(exhausted, backingOff, ready), now))
        assertNull(Downloader.selectNextDownload(listOf(exhausted, backingOff), now))
        assertSame(backingOff, Downloader.selectNextDownload(listOf(exhausted, backingOff), now + 2_000L))
    }

    @Test
    fun `downloader stops promptly while waiting for retry backoff`() =
        runBlocking {
            val item =
                DownloadQueueItem(chapterId = 1, chapterIndex = 1, mangaId = 1, sourceId = 99L, pageCount = 1).apply {
                    state = Queued
                    tries = 1
                    nextRetryAt = System.currentTimeMillis() + 60_000L
                }
            val queue = CopyOnWriteArrayList(listOf(item))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val downloader =
                Downloader(
                    scope = scope,
                    sourceId = 99L,
                    downloadQueue = queue,
                    notifier = { _, _ -> },
                    onComplete = {},
                    onDownloadFinished = {},
                )

            downloader.start()
            assertTrue(downloader.isActive)

            withTimeout(2_000L) {
                downloader.stop()
            }
            assertEquals(false, downloader.isActive)
        }
}
