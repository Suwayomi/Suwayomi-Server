package suwayomi.tachidesk.manga.impl.download.fileProvider.impl

import suwayomi.tachidesk.manga.impl.Manga
import suwayomi.tachidesk.manga.impl.download.fileProvider.DownloadedFilesProvider
import suwayomi.tachidesk.manga.impl.download.fileProvider.FileDownload0Args
import suwayomi.tachidesk.manga.impl.download.fileProvider.RetrieveFile0Args
import suwayomi.tachidesk.manga.impl.util.KeyedMutex
import suwayomi.tachidesk.manga.impl.util.getThumbnailDownloadPath
import suwayomi.tachidesk.manga.impl.util.storage.ImageResponse
import suwayomi.tachidesk.manga.impl.util.storage.ImageResponse.getCachedImageResponse
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.InputStream

class MissingThumbnailException : Exception("No thumbnail found")

private val applicationDirs: ApplicationDirs by injectLazy()
private val thumbnailMutex = KeyedMutex<Int>()

class ThumbnailFileProvider(
    val mangaId: Int,
) : DownloadedFilesProvider {
    private fun getFilePath(): String? {
        val filePath = ImageResponse.findFileNameStartingWith(applicationDirs.thumbnailDownloadsRoot, mangaId.toString())
        if (filePath?.endsWith(".tmp") == true) {
            File(filePath).delete()
            return null
        }
        return filePath
    }

    fun getImageImpl(): Pair<InputStream, String> {
        val filePathWithoutExt = getThumbnailDownloadPath(mangaId)
        val filePath = getFilePath() ?: throw MissingThumbnailException()

        return getCachedImageResponse(filePath, filePathWithoutExt)
    }

    override suspend fun getImage(): RetrieveFile0Args = RetrieveFile0Args(::getImageImpl)

    private suspend fun downloadImpl(): Boolean =
        thumbnailMutex.withLock(mangaId) {
            if (getFilePath() != null) {
                return@withLock true
            }

            val (inputStream, mime) = Manga.fetchMangaThumbnail(mangaId)
            inputStream.use { image ->
                ImageResponse.saveImage(getThumbnailDownloadPath(mangaId), image, mime)
            }

            true
        }

    suspend fun refreshIfStale(staleBefore: Long) {
        thumbnailMutex.withLock(mangaId) {
            if (getFilePath() == null) {
                return@withLock
            }

            ImageResponse
                .getImageResponse(applicationDirs.thumbnailDownloadsRoot, mangaId.toString(), staleBefore) {
                    Manga.fetchMangaThumbnailResponse(mangaId)
                }.first
                .close()
        }
    }

    override fun download(): FileDownload0Args = FileDownload0Args(::downloadImpl)

    override suspend fun delete(): Boolean =
        thumbnailMutex.withLock(mangaId) {
            val filePath = getFilePath() ?: return@withLock true
            File(filePath).delete()
        }
}
