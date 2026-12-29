package suwayomi.tachidesk.manga.impl.download

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.local.LocalSource
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.manga.impl.ChapterDownloadHelper
import suwayomi.tachidesk.manga.impl.chapter.getChapterDownloadReadyById
import suwayomi.tachidesk.manga.impl.download.model.DownloadQueueItem
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Downloading
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Error
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Finished
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Queued
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdate
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.ERROR
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.FINISHED
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.PAUSED
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.PROGRESS
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.STOPPED
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import java.util.concurrent.CopyOnWriteArrayList

class Downloader(
    private val scope: CoroutineScope,
    val sourceId: Long,
    private val downloadQueue: CopyOnWriteArrayList<DownloadQueueItem>,
    private val notifier: (immediate: Boolean, download: DownloadUpdate?) -> Unit,
    private val onComplete: () -> Unit,
    private val onDownloadFinished: () -> Unit,
) {
    companion object {
        private const val MAX_RETRIES = 3
        internal const val INITIAL_RETRY_DELAY_MS = 2_000L
        internal const val MAX_RETRY_DELAY_MS = 60_000L
        private const val BACKOFF_POLL_INTERVAL_MS = 250L

        internal fun calculateRetryDelayMs(tries: Int): Long {
            if (tries <= 0) return 0L
            val shift = (tries - 1).coerceAtMost(10)
            val delay = INITIAL_RETRY_DELAY_MS * (1L shl shift)
            return delay.coerceAtMost(MAX_RETRY_DELAY_MS)
        }

        internal fun isPendingDownload(item: DownloadQueueItem): Boolean =
            item.state == Queued || item.state == Finished || (item.state == Error && item.tries < MAX_RETRIES)

        internal fun selectNextDownload(
            downloads: List<DownloadQueueItem>,
            now: Long,
        ): DownloadQueueItem? = downloads.firstOrNull { isPendingDownload(it) && it.nextRetryAt <= now }
    }

    private val logger = KotlinLogging.logger("${Downloader::class.java.name} source($sourceId)")

    private var job: Job? = null
    private val availableSourceDownloads
        get() = downloadQueue.filter { it.sourceId == sourceId }

    class StopDownloadException : Exception("Cancelled download")

    class PauseDownloadException : Exception("Pause download")

    class EmptyChapterException : Exception("Chapter does not have any pages to download")

    private fun notify(
        immediate: Boolean,
        update: DownloadUpdate? = null,
    ) {
        val isDownloadCanceled = !downloadQueue.contains(update?.downloadQueueItem)
        if (isDownloadCanceled) {
            return
        }

        notifier(immediate, update)
    }

    private fun notify(
        immediate: Boolean,
        type: DownloadUpdateType,
        download: DownloadQueueItem?,
    ) {
        notify(immediate, download?.let { DownloadUpdate(type, download, downloadQueue.indexOf(download)) })
    }

    private suspend fun step(
        type: DownloadUpdateType,
        download: DownloadQueueItem?,
        immediate: Boolean,
    ) {
        notify(immediate, type, download)
        currentCoroutineContext().ensureActive()
        if (download != null && download != selectNextDownload(availableSourceDownloads, System.currentTimeMillis())) {
            if (download in downloadQueue) {
                throw PauseDownloadException()
            } else {
                throw StopDownloadException()
            }
        }
    }

    val isActive
        get() = job?.isActive == true

    fun start() {
        if (!isActive) {
            job =
                scope
                    .launch {
                        run()
                    }.also { job ->
                        job.invokeOnCompletion {
                            if (it !is CancellationException) {
                                logger.debug { "completed" }
                                onComplete()
                            }
                        }
                    }
            logger.debug { "started" }
            notify(false)
        }
    }

    suspend fun stop() {
        job?.cancelAndJoin()
        logger.debug { "stopped" }
    }

    private fun finishDownload(
        logger: KLogger,
        download: DownloadQueueItem,
    ) {
        notify(true, FINISHED, download)
        downloadQueue -= download
        onDownloadFinished()
        logger.debug { "finished" }
    }

    private suspend fun run() {
        while (downloadQueue.isNotEmpty() && currentCoroutineContext().isActive) {
            val now = System.currentTimeMillis()
            val sourceDownloads = availableSourceDownloads
            val download = selectNextDownload(sourceDownloads, now)
            if (download == null) {
                val nextRetryAt =
                    sourceDownloads
                        .filter(::isPendingDownload)
                        .minOfOrNull { it.nextRetryAt }
                        ?: break
                val waitMs = (nextRetryAt - now).coerceIn(1L, BACKOFF_POLL_INTERVAL_MS)
                delay(waitMs)
                continue
            }

            val logContext = "${logger.name} - downloadChapter($download))"
            val downloadLogger = KotlinLogging.logger(logContext)

            // Skip local source downloads
            if (sourceId == LocalSource.ID) {
                finishDownload(downloadLogger, download)
                continue
            }

            downloadLogger.debug { "start" }

            // handle cases were the downloader was stopped before the finished download could be removed from the queue
            // otherwise, it will create an endless loop, due to never removing the finished chapter and thinking that the
            // current download chapter was moved down in the queue
            if (download.state == Finished) {
                finishDownload(downloadLogger, download)
                break
            }

            try {
                download.state = Downloading
                download.errorMessage = null
                step(PROGRESS, download, true)

                val chapter = getChapterDownloadReadyById(0, download.chapterId)

                if (chapter.pageCount <= 0) {
                    throw EmptyChapterException()
                }

                download.pageCount = chapter.pageCount

                ChapterDownloadHelper.download(download.mangaId, download.chapterId, download, scope) { downloadChapter, immediate ->
                    step(PROGRESS, downloadChapter, immediate)
                }
                download.state = Finished
                download.nextRetryAt = 0L
                transaction {
                    // Mark it as downloaded for those who requested it
                    val requestingUserIds =
                        ChapterUserTable
                            .select(ChapterUserTable.user)
                            .where {
                                (ChapterUserTable.chapter eq download.chapterId) and
                                    (ChapterUserTable.isDownloadRequested eq true)
                            }.map { it[ChapterUserTable.user].value }

                    if (requestingUserIds.isNotEmpty()) {
                        ChapterTable.update({ (ChapterTable.id eq download.chapterId) }) {
                            it[isDownloaded] = true
                        }

                        ChapterUserTable.update(
                            {
                                (ChapterUserTable.chapter eq download.chapterId) and
                                    (ChapterUserTable.user inList requestingUserIds)
                            },
                        ) {
                            it[ChapterUserTable.isDownloaded] = true
                        }
                    }
                }
                finishDownload(downloadLogger, download)
            } catch (e: CancellationException) {
                downloadLogger.debug { "Downloader was stopped" }
                availableSourceDownloads.filter { it.state == Downloading }.forEach { it.state = Queued }
                notify(false, STOPPED, download)
            } catch (e: StopDownloadException) {
                downloadLogger.debug { "Download was dequeued" }
            } catch (e: PauseDownloadException) {
                downloadLogger.debug { "paused" }
                download.state = Queued
                notify(false, PAUSED, download)
            } catch (e: EmptyChapterException) {
                downloadLogger.warn(e) { "failed due to" }
                download.tries = MAX_RETRIES
                download.errorMessage = e.message ?: e::class.simpleName
                download.state = Error
                notify(false, ERROR, download)
            } catch (e: Exception) {
                downloadLogger.warn(e) { "failed due to" }
                download.tries++
                download.errorMessage = e.message ?: e::class.simpleName
                if (download.tries >= MAX_RETRIES) {
                    download.nextRetryAt = 0L
                    download.state = Error
                    notify(false, ERROR, download)
                } else {
                    val retryDelayMs = calculateRetryDelayMs(download.tries)
                    download.nextRetryAt = System.currentTimeMillis() + retryDelayMs
                    download.state = Queued
                    downloadLogger.debug { "Scheduled retry #${download.tries} in ${retryDelayMs}ms" }
                }
            }
        }
    }
}
