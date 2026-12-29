package suwayomi.tachidesk.manga.impl.download

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import android.app.Application
import android.content.Context
import eu.kanade.tachiyomi.source.local.LocalSource
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.graphql.types.ChapterDownloadReorder
import suwayomi.tachidesk.manga.impl.ChapterDownloadHelper
import suwayomi.tachidesk.manga.impl.download.model.DownloadChapter
import suwayomi.tachidesk.manga.impl.download.model.DownloadQueueItem
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Error
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Queued
import suwayomi.tachidesk.manga.impl.download.model.DownloadStatus
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdate
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdates
import suwayomi.tachidesk.manga.impl.download.model.OldDownloadStatus
import suwayomi.tachidesk.manga.impl.download.model.Status
import suwayomi.tachidesk.manga.model.dataclass.ChapterDataClass
import suwayomi.tachidesk.manga.model.dataclass.MangaDataClass
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.toDataClass
import suwayomi.tachidesk.server.serverConfig
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.reflect.jvm.jvmName
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

@OptIn(FlowPreview::class)
object DownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val downloadQueue = CopyOnWriteArrayList<DownloadQueueItem>()
    private val downloadUpdates = CopyOnWriteArraySet<DownloadUpdate>()
    private val downloaders = ConcurrentHashMap<Long, Downloader>()

    private const val DOWNLOAD_QUEUE_KEY = "downloadQueueKey"
    private val sharedPreferences =
        Injekt.get<Application>().getSharedPreferences(DownloadManager::class.jvmName, Context.MODE_PRIVATE)

    private fun loadDownloadQueue(): List<Int> =
        sharedPreferences
            .getStringSet(DOWNLOAD_QUEUE_KEY, emptySet())
            ?.mapNotNull {
                it.toInt()
            }.orEmpty()

    private fun saveDownloadQueue() {
        sharedPreferences
            .edit()
            .putStringSet(DOWNLOAD_QUEUE_KEY, downloadQueue.map { it.chapterId.toString() }.toSet())
            .commit()
    }

    private fun triggerSaveDownloadQueue() {
        scope.launch { saveQueueFlow.emit(Unit) }
    }

    private fun handleDownloadUpdate(
        immediate: Boolean,
        download: DownloadUpdate? = null,
    ) {
        notifyAllClients(immediate, listOfNotNull(download))
    }

    fun restoreAndResumeDownloads() {
        scope.launch {
            logger.debug { "restoreAndResumeDownloads: Restore download queue..." }
            enqueue(loadDownloadQueue())

            if (downloadQueue.size > 0) {
                logger.info { "restoreAndResumeDownloads: Restored download queue, starting downloads..." }
            }
        }
    }

    private val notifyFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    @Deprecated("Replaced with updatesFlow", replaceWith = ReplaceWith("updatesFlow"))
    private val statusFlow = MutableSharedFlow<DownloadStatus>()

    @Deprecated("Replaced with updates", replaceWith = ReplaceWith("updates"))
    val status = statusFlow.onStart { emit(getStatus()) }

    private val updatesFlow = MutableSharedFlow<DownloadUpdates>()
    val updates = updatesFlow.onStart { emit(getDownloadUpdates(addInitial = true)) }

    init {
        scope.launch {
            notifyFlow.sample(1.seconds).collect {
                notifyAllClients(immediate = true, gqlEmit = true)
            }
        }
    }

    private val saveQueueFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        saveQueueFlow.onEach { saveDownloadQueue() }.launchIn(scope)
    }

    private fun notifyAllClients(
        immediate: Boolean = false,
        downloads: List<DownloadUpdate> = emptyList(),
        gqlEmit: Boolean = false,
    ) {
        val outdatedUpdates =
            downloadUpdates.filter { update ->
                downloads.any { download ->
                    download.downloadQueueItem.chapterId ==
                        update.downloadQueueItem.chapterId
                }
            }
        downloadUpdates.removeAll(outdatedUpdates.toSet())
        downloadUpdates.addAll(downloads)

        // There is a problem where too many immediate updates can cause the client to lag out (e.g., in case it has to
        // update the queue in the cache based on the updates).
        // This happens in case e.g., a source is broken and all its downloads error out basically immediately.
        // With each errored out download, a new one starts, which causes an immediate notification to the clients.
        // While the immediate notification functionality is no longer needed for the latest graphql download subscription,
        // it is still required for the deprecated version as well as the rest api subscription.
        if (gqlEmit) {
            val updates = getDownloadUpdates()

            downloadUpdates.clear()

            scope.launch {
                updatesFlow.emit(updates)
            }
        }

        if (immediate) {
            val status = getStatus()
            scope.launch {
                statusFlow.emit(status)
            }

            return
        }

        scope.launch {
            notifyFlow.emit(Unit)
        }
    }

    fun getStatus(): DownloadStatus =
        DownloadStatus(
            if (downloaders.values.any { it.isActive }) {
                Status.Started
            } else {
                Status.Stopped
            },
            downloadQueue.toList(),
        )

    fun getOldStatus(status: DownloadStatus): OldDownloadStatus =
        OldDownloadStatus(
            status.status,
            run {
                val items = status.queue
                val mangaIds = items.map { it.mangaId }.toSet()
                val chapterIds = items.map { it.chapterId }.toSet()
                transaction {
                    val mangas =
                        MangaTable
                            .selectAll()
                            .where { MangaTable.id inList mangaIds }
                            .associateBy({ it[MangaTable.id].value }, { MangaTable.toDataClass(it) })
                    val chapters =
                        ChapterTable
                            .selectAll()
                            .where { ChapterTable.id inList chapterIds }
                            .associateBy({ it[ChapterTable.id].value }, { ChapterTable.toDataClass(it) })
                    items.mapNotNull {
                        DownloadChapter(
                            it.chapterIndex,
                            it.mangaId,
                            chapters[it.chapterId] ?: return@mapNotNull null,
                            mangas[it.mangaId] ?: return@mapNotNull null,
                            it.state,
                            it.progress,
                            it.tries,
                            it.errorMessage,
                        )
                    }
                }
            },
        )

    private fun getDownloadUpdates(addInitial: Boolean = false): DownloadUpdates =
        DownloadUpdates(
            if (downloaders.values.any { it.isActive }) {
                Status.Started
            } else {
                Status.Stopped
            },
            downloadUpdates.toList(),
            if (addInitial) downloadQueue.toList() else null,
        )

    private val downloaderWatch = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        serverConfig.subscribeTo(serverConfig.maxSourcesInParallel, { maxSourcesInParallel ->
            val runningDownloaders = downloaders.values.filter { it.isActive }
            var downloadersToStop = runningDownloaders.size - maxSourcesInParallel

            logger.debug { "Max sources in parallel changed to $maxSourcesInParallel (running downloaders ${runningDownloaders.size})" }

            if (downloadersToStop > 0) {
                runningDownloaders.takeWhile {
                    it.stop()
                    --downloadersToStop > 0
                }
            } else {
                refreshDownloaders()
            }
        })

        scope.launch {
            downloaderWatch.sample(1.seconds).collect {
                val runningDownloaders = downloaders.values.filter { it.isActive }
                val availableDownloads = downloadQueue.filter { it.state != Error }

                logger.info {
                    "Running: ${runningDownloaders.size}, " +
                        "Queued: ${availableDownloads.size}, " +
                        "Failed: ${downloadQueue.size - availableDownloads.size}"
                }

                if (runningDownloaders.size < serverConfig.maxSourcesInParallel.value) {
                    availableDownloads
                        .asSequence()
                        .map { it.sourceId }
                        .distinct()
                        .minus(
                            runningDownloaders.map { it.sourceId }.toSet(),
                        ).take((serverConfig.maxSourcesInParallel.value - runningDownloaders.size).coerceAtLeast(0))
                        .map { getDownloader(it) }
                        .forEach {
                            it.start()
                        }
                    notifyAllClients()
                }
            }
        }
    }

    private fun refreshDownloaders() {
        scope.launch {
            downloaderWatch.emit(Unit)
        }
    }

    private fun getDownloader(sourceId: Long) =
        downloaders.getOrPut(sourceId) {
            Downloader(
                scope = scope,
                sourceId = sourceId,
                downloadQueue = downloadQueue,
                notifier = ::handleDownloadUpdate,
                onComplete = ::refreshDownloaders,
                onDownloadFinished = ::triggerSaveDownloadQueue,
            )
        }

    /**
     * Marks the given chapters as download-requested for [userId] and returns the chapter ids
     * that don't have a shared download on disk yet.
     */
    fun enqueue(
        userId: Int,
        chapterIds: List<Int>,
    ): List<Int> {
        if (chapterIds.isEmpty()) return emptyList()

        val chapterIds =
            transaction {
                val isDownloadedById =
                    ChapterTable
                        .select(ChapterTable.id, ChapterTable.isDownloaded)
                        .where { ChapterTable.id inList chapterIds }
                        .associate { it[ChapterTable.id].value to it[ChapterTable.isDownloaded] }

                // a client can still hold the ids of chapters that a chapter list refresh replaced, which must not fail the others
                val missingChapterIds = chapterIds.filter { it !in isDownloadedById }
                if (missingChapterIds.isNotEmpty()) {
                    logger.info { "Skipping the download of chapters that don't exist: $missingChapterIds" }
                }
                val existingChapterIds = chapterIds.filter { it in isDownloadedById }
                if (existingChapterIds.isEmpty()) return@transaction emptyList()

                ChapterUserTable.batchUpsert(existingChapterIds, ChapterUserTable.chapter, ChapterUserTable.user) { chapterId ->
                    this[ChapterUserTable.user] = userId
                    this[ChapterUserTable.chapter] = chapterId
                    this[ChapterUserTable.isDownloadRequested] = true
                }

                val chapterIdsToEnqueue = existingChapterIds.filter { isDownloadedById[it] == false }.toSet()

                // the shared download already exists, so it counts as downloaded for the user right away
                val chapterIdsAlreadyDownloaded = existingChapterIds.filter { it !in chapterIdsToEnqueue }
                if (chapterIdsAlreadyDownloaded.isNotEmpty()) {
                    ChapterUserTable.update({
                        (ChapterUserTable.user eq userId) and
                            (ChapterUserTable.chapter inList chapterIdsAlreadyDownloaded)
                    }) {
                        it[ChapterUserTable.isDownloaded] = true
                    }
                }

                chapterIdsToEnqueue.toList()
            }

        enqueue(chapterIds)

        return chapterIds
    }

    fun enqueue(chapterIds: List<Int>) {
        if (chapterIds.isEmpty()) return

        val chapters =
            transaction {
                (ChapterTable innerJoin MangaTable)
                    .selectAll()
                    .where { ChapterTable.id inList chapterIds }
                    .orderBy(ChapterTable.manga)
                    .orderBy(ChapterTable.sourceOrder)
                    .toList()
            }

        val mangas =
            transaction {
                chapters
                    .distinctBy { chapter -> chapter[MangaTable.id] }
                    .map { MangaTable.toDataClass(it) }
                    .associateBy { it.id }
            }

        val inputPairs =
            transaction {
                chapters.map {
                    Pair(
                        // this should be safe because mangas is created above from chapters
                        mangas[it[ChapterTable.manga].value]!!,
                        ChapterTable.toDataClass(it),
                    )
                }
            }

        addMultipleToQueue(inputPairs)
    }

    /**
     * Tries to add multiple inputs to queue
     * If any of inputs was actually added to queue, starts the queue
     */
    private fun addMultipleToQueue(inputs: List<Pair<MangaDataClass, ChapterDataClass>>) {
        val size = downloadQueue.size
        val addedChapters = inputs.mapNotNull { addToQueue(it.first, it.second) }
        if (addedChapters.isNotEmpty()) {
            start()
            notifyAllClients(
                false,
                addedChapters.mapIndexed { index, item ->
                    DownloadUpdate(
                        DownloadUpdateType.QUEUED,
                        item,
                        size + index,
                    )
                },
            )
            triggerSaveDownloadQueue()
        }
    }

    /**
     * Tries to add chapter to queue.
     * If chapter is added, returns the created DownloadChapter, otherwise returns null
     */
    private fun addToQueue(
        manga: MangaDataClass,
        chapter: ChapterDataClass,
    ): DownloadQueueItem? {
        val downloadChapter = downloadQueue.firstOrNull { it.chapterId == chapter.id }

        val addToQueue = downloadChapter == null
        if (addToQueue) {
            val newDownloadChapter =
                DownloadQueueItem(
                    chapter.id,
                    chapter.index,
                    manga.id,
                    manga.sourceId.toLong(),
                    downloadQueue.size,
                )
            downloadQueue.add(newDownloadChapter)
            logger.debug { "Added chapter ${chapter.id} to download queue ($newDownloadChapter)" }
            return newDownloadChapter
        }

        val retryDownload = downloadChapter.state == Error
        if (retryDownload) {
            logger.debug { "Chapter ${chapter.id} download failed, retry download ($downloadChapter)" }

            downloadChapter.state = Queued
            downloadChapter.progress = 0f
            downloadChapter.errorMessage = null

            return downloadChapter
        }

        logger.debug { "Chapter ${chapter.id} already present in queue ($downloadChapter)" }
        return null
    }

    /**
     * Clears the download-requested intent of [userId] for the given chapters and removes
     * them from the shared queue only if no user has requested them anymore.
     * Returns the chapter ids that were actually removed from the queue.
     */
    fun dequeue(
        userId: Int,
        chapterIds: List<Int>,
    ): List<Int> {
        if (chapterIds.isEmpty()) return emptyList()

        val chapterIdsWithoutRequest =
            transaction {
                // clear the caller's download request
                ChapterUserTable.update({
                    (ChapterUserTable.user eq userId) and (ChapterUserTable.chapter inList chapterIds)
                }) {
                    it[ChapterUserTable.isDownloadRequested] = false
                }

                // keep the shared queue entry while any user still requests the chapter
                val requestedChapterIds =
                    ChapterUserTable
                        .select(ChapterUserTable.chapter)
                        .where {
                            (ChapterUserTable.chapter inList chapterIds) and
                                (ChapterUserTable.isDownloadRequested eq true)
                        }.map { it[ChapterUserTable.chapter].value }
                        .toSet()

                chapterIds.filter { it !in requestedChapterIds }
            }

        if (chapterIdsWithoutRequest.isEmpty()) return emptyList()

        return dequeue(downloadQueue.filter { it.chapterId in chapterIdsWithoutRequest }.toSet())
    }

    fun dequeue(chapterIds: List<Int>) {
        if (chapterIds.isEmpty()) return
        dequeue(downloadQueue.filter { it.chapterId in chapterIds }.toSet())
    }

    private fun dequeue(chapterDownloads: Set<DownloadQueueItem>): List<Int> {
        logger.debug { "dequeue ${chapterDownloads.size} chapters [${chapterDownloads.joinToString(separator = ", ") { "$it" }}]" }

        downloadQueue.removeAll(chapterDownloads)
        triggerSaveDownloadQueue()

        notifyAllClients(
            false,
            chapterDownloads.toList().map { DownloadUpdate(DownloadUpdateType.DEQUEUED, it, -1) },
        )

        return chapterDownloads.map { it.chapterId }
    }

    fun reorder(
        chapterIndex: Int,
        mangaId: Int,
        to: Int,
    ) {
        val download =
            downloadQueue.find { it.mangaId == mangaId && it.chapterIndex == chapterIndex }
                ?: return

        reorder(listOf(ChapterDownloadReorder(download.chapterId, to)))
    }

    fun reorder(
        chapterId: Int,
        to: Int,
    ) {
        reorder(listOf(ChapterDownloadReorder(chapterId, to)))
    }

    fun reorder(reorders: List<ChapterDownloadReorder>) {
        val updates =
            reorders.mapNotNull {
                val download = reorder(it) ?: return@mapNotNull null

                DownloadUpdate(DownloadUpdateType.POSITION, download, it.to)
            }

        notifyAllClients(false, updates)
        triggerSaveDownloadQueue()
    }

    private fun reorder(reorder: ChapterDownloadReorder): DownloadQueueItem? {
        val (chapterId, to) = reorder

        require(to >= 0) { "'to' must be over or equal to 0" }

        val download = downloadQueue.find { it.chapterId == chapterId } ?: return null

        logger.debug { "reorder download $download from ${downloadQueue.indexOf(download)} to $to" }

        downloadQueue -= download
        downloadQueue.add(to, download)

        return download
    }

    fun start() {
        logger.debug { "start" }

        refreshDownloaders()
    }

    suspend fun stop() {
        logger.debug { "stop" }

        coroutineScope {
            downloaders
                .map { (_, downloader) ->
                    async {
                        downloader.stop()
                    }
                }.awaitAll()
        }
        notifyAllClients()
    }

    data class RecheckDownloadsResult(
        val checkedCount: Int,
        val markedDownloadedCount: Int,
        val markedNotDownloadedCount: Int,
    )

    /**
     * Re-scans the downloads folder against database chapter records (optionally scoped to [mangaId]).
     * Marks chapters with valid files on disk as downloaded (for the shared record and [userId]),
     * and clears downloaded flags/hashes for chapters whose files are missing on disk.
     * Chapters currently in the active download queue and local-source manga are skipped.
     */
    suspend fun recheckDownloadedChapters(
        userId: Int,
        mangaId: Int? = null,
    ): RecheckDownloadsResult {
        val activeChapterIds = downloadQueue.map { it.chapterId }.toSet()

        val chapters =
            transaction {
                val baseCondition =
                    if (mangaId != null) {
                        (MangaTable.sourceReference neq LocalSource.ID) and (ChapterTable.manga eq mangaId)
                    } else {
                        MangaTable.sourceReference neq LocalSource.ID
                    }

                (ChapterTable innerJoin MangaTable)
                    .select(
                        ChapterTable.id,
                        ChapterTable.manga,
                        ChapterTable.isDownloaded,
                        ChapterTable.pageCount,
                    ).where { baseCondition }
                    .map { row ->
                        RecheckChapterSnapshot(
                            chapterId = row[ChapterTable.id].value,
                            mangaId = row[ChapterTable.manga].value,
                            isDownloaded = row[ChapterTable.isDownloaded],
                            pageCount = row[ChapterTable.pageCount],
                        )
                    }.filter { it.chapterId !in activeChapterIds }
            }

        val toMarkDownloaded = mutableListOf<Pair<RecheckChapterSnapshot, Int>>()
        val toMarkNotDownloaded = mutableListOf<Int>()

        for (chapter in chapters) {
            val diskImageCount = ChapterDownloadHelper.getDownloadedImageCountOnDisk(chapter.mangaId, chapter.chapterId)
            val existsOnDisk = diskImageCount > 0

            if (existsOnDisk && !chapter.isDownloaded) {
                toMarkDownloaded.add(chapter to diskImageCount)
            } else if (!existsOnDisk && chapter.isDownloaded) {
                toMarkNotDownloaded.add(chapter.chapterId)
            }
        }

        if (toMarkDownloaded.isNotEmpty() || toMarkNotDownloaded.isNotEmpty()) {
            transaction {
                if (toMarkDownloaded.isNotEmpty()) {
                    val ids = toMarkDownloaded.map { it.first.chapterId }
                    ChapterTable.update({ ChapterTable.id inList ids }) {
                        it[isDownloaded] = true
                    }

                    toMarkDownloaded
                        .filter { (chapter, _) -> chapter.pageCount <= 0 }
                        .forEach { (chapter, diskImageCount) ->
                            ChapterTable.update({ ChapterTable.id eq chapter.chapterId }) {
                                it[pageCount] = diskImageCount
                            }
                        }

                    ChapterUserTable.batchUpsert(ids, ChapterUserTable.chapter, ChapterUserTable.user) { chapterId ->
                        this[ChapterUserTable.user] = userId
                        this[ChapterUserTable.chapter] = chapterId
                        this[ChapterUserTable.isDownloaded] = true
                        this[ChapterUserTable.isDownloadRequested] = true
                    }
                }

                if (toMarkNotDownloaded.isNotEmpty()) {
                    ChapterTable.update({ ChapterTable.id inList toMarkNotDownloaded }) {
                        it[isDownloaded] = false
                        it[koreaderHash] = null
                    }

                    ChapterUserTable.update({ ChapterUserTable.chapter inList toMarkNotDownloaded }) {
                        it[isDownloaded] = false
                        it[isDownloadRequested] = false
                    }
                }
            }
        }

        logger.info {
            "Rechecked ${chapters.size} chapters (mangaId=$mangaId): " +
                "markedDownloaded=${toMarkDownloaded.size}, markedNotDownloaded=${toMarkNotDownloaded.size}"
        }

        return RecheckDownloadsResult(
            checkedCount = chapters.size,
            markedDownloadedCount = toMarkDownloaded.size,
            markedNotDownloadedCount = toMarkNotDownloaded.size,
        )
    }

    private data class RecheckChapterSnapshot(
        val chapterId: Int,
        val mangaId: Int,
        val isDownloaded: Boolean,
        val pageCount: Int,
    )

    suspend fun clear() {
        logger.debug { "clear" }

        stop()
        val removedDownloads = downloadQueue.toList().map { DownloadUpdate(DownloadUpdateType.DEQUEUED, it, -1) }
        downloadQueue.clear()
        triggerSaveDownloadQueue()
        notifyAllClients(false, removedDownloads)
    }
}
