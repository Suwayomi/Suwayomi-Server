package suwayomi.tachidesk.manga.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.chapter.getChapterDownloadReady
import suwayomi.tachidesk.manga.impl.download.fileProvider.ChaptersFilesProvider
import suwayomi.tachidesk.manga.impl.download.fileProvider.impl.ArchiveProvider
import suwayomi.tachidesk.manga.impl.download.fileProvider.impl.FolderProvider
import suwayomi.tachidesk.manga.impl.download.model.DownloadQueueItem
import suwayomi.tachidesk.manga.impl.util.getChapterCbzPath
import suwayomi.tachidesk.manga.impl.util.getChapterDownloadPath
import suwayomi.tachidesk.manga.model.dataclass.ChapterDataClass
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.toDataClass
import suwayomi.tachidesk.server.serverConfig
import xyz.nulldev.androidcompat.util.SafePath
import java.io.File
import java.io.InputStream

object ChapterDownloadHelper {
    private val logger = KotlinLogging.logger {}

    suspend fun getImage(
        mangaId: Int,
        chapterId: Int,
        index: Int,
    ): Pair<InputStream, String> = provider(mangaId, chapterId).getImage().execute(index)

    suspend fun getImageCount(
        mangaId: Int,
        chapterId: Int,
    ): Int = provider(mangaId, chapterId).getImageCount()

    /**
     * Checks disk directly for a valid CBZ archive or folder download without falling back to the DB.
     * Returns the number of downloaded image files (excluding ComicInfo.xml), or 0 if none exist or the archive is unreadable.
     */
    suspend fun getDownloadedImageCountOnDisk(
        mangaId: Int,
        chapterId: Int,
    ): Int {
        val cbzFile = File(getChapterCbzPath(mangaId, chapterId))
        if (cbzFile.isFile) {
            return try {
                ArchiveProvider(mangaId, chapterId).getImageCount()
            } catch (e: Exception) {
                logger.warn(e) { "Failed to read CBZ archive for mangaId=$mangaId chapterId=$chapterId at ${cbzFile.path}" }
                0
            }
        }

        val chapterFolder = File(getChapterDownloadPath(mangaId, chapterId))
        if (chapterFolder.isDirectory) {
            return try {
                FolderProvider(mangaId, chapterId).getImageCount()
            } catch (e: Exception) {
                logger.warn(e) { "Failed to read download folder for mangaId=$mangaId chapterId=$chapterId at ${chapterFolder.path}" }
                0
            }
        }

        return 0
    }

    suspend fun delete(
        mangaId: Int,
        chapterId: Int,
    ): Boolean = provider(mangaId, chapterId).delete()

    /**
     * This function should never be called without calling [getChapterDownloadReady] beforehand.
     */
    suspend fun download(
        mangaId: Int,
        chapterId: Int,
        download: DownloadQueueItem,
        scope: CoroutineScope,
        step: suspend (DownloadQueueItem?, Boolean) -> Unit,
    ): Boolean = provider(mangaId, chapterId).download().execute(download, scope, step)

    // return the appropriate provider based on how the download was saved. For the logic is simple but will evolve when new types of downloads are available
    private suspend fun provider(
        mangaId: Int,
        chapterId: Int,
    ): ChaptersFilesProvider<*> {
        val chapterFolder = File(getChapterDownloadPath(mangaId, chapterId))
        val cbzFile = File(getChapterCbzPath(mangaId, chapterId))
        if (cbzFile.exists()) return ArchiveProvider(mangaId, chapterId)
        if (!chapterFolder.exists() && serverConfig.downloadAsCbz.value) return ArchiveProvider(mangaId, chapterId)
        return FolderProvider(mangaId, chapterId)
    }

    suspend fun getArchiveStreamWithSize(
        mangaId: Int,
        chapterId: Int,
    ): Pair<InputStream, Long> = provider(mangaId, chapterId).getAsArchiveStream()

    suspend fun getChapterArchiveSize(
        mangaId: Int,
        chapterId: Int,
    ): Long = provider(mangaId, chapterId).getArchiveSize()

    private fun getChapterWithCbzFileName(chapterId: Int): Pair<ChapterDataClass, String> =
        transaction {
            val row =
                (ChapterTable innerJoin MangaTable)
                    .select(ChapterTable.columns + MangaTable.title)
                    .where { ChapterTable.id eq chapterId }
                    .firstOrNull() ?: throw IllegalArgumentException("ChapterId $chapterId not found")

            val chapter = ChapterTable.toDataClass(row)
            Pair(chapter, getCbzFileName(row[MangaTable.title], chapter))
        }

    fun getCbzFileName(
        mangaTitle: String,
        chapter: ChapterDataClass,
    ): String {
        val scanlatorName = chapter.scanlator?.trim()?.takeIf { it.isNotEmpty() }
        val chapterName =
            chapter.name
                .trim()
                .run { if (endsWith(".cbz", true)) substring(0, length - 4) else this }
                .takeIf { it.isNotEmpty() }

        val fileName =
            buildString {
                append(mangaTitle.trim())
                append(" - ")

                if (chapterName != null) {
                    append(chapterName)
                } else if (chapter.chapterNumber >= 0f) {
                    // chapterNumber is a Float, drop .0 for whole numbers
                    val formatNumber =
                        if (chapter.chapterNumber % 1 == 0f) {
                            chapter.chapterNumber.toInt().toString()
                        } else {
                            chapter.chapterNumber.toString()
                        }
                    append("#$formatNumber")
                } else {
                    // Fallback without name nor valid chapter number
                    append("#${chapter.index}")
                }

                if (scanlatorName != null) {
                    append(" [")
                    append(scanlatorName)
                    append("]")
                }
                append(".cbz")
            }

        // Sanitize filename for OS compatibility
        return SafePath.buildValidFilename(fileName)
    }

    suspend fun getCbzForDownload(
        userId: Int,
        chapterId: Int,
        markAsRead: Boolean?,
    ): Triple<InputStream, String, Long> {
        val (chapterData, fileName) = getChapterWithCbzFileName(chapterId)

        val cbzFile = provider(chapterData.mangaId, chapterData.id).getAsArchiveStream()

        if (markAsRead == true) {
            try {
                Chapter.modifyChapter(
                    userId = userId,
                    chapterData.mangaId,
                    chapterData.index,
                    isRead = true,
                    isBookmarked = null,
                    markPrevRead = null,
                    lastPageRead = null,
                )
            } catch (e: Exception) {
                // the archive can be a temp file that is deleted on close
                cbzFile.first.close()
                throw e
            }
        }

        return Triple(cbzFile.first, fileName, cbzFile.second)
    }

    suspend fun getCbzMetadataForDownload(chapterId: Int): Pair<String, Long> { // fileName, fileSize
        val (chapterData, fileName) = getChapterWithCbzFileName(chapterId)

        val fileSize = provider(chapterData.mangaId, chapterData.id).getArchiveSize()

        return Pair(fileName, fileSize)
    }
}
