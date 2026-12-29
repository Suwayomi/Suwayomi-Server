package suwayomi.tachidesk.manga.impl.util.storage

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import libcore.net.MimeUtils
import okhttp3.Response
import okhttp3.internal.closeQuietly
import suwayomi.tachidesk.manga.impl.util.KeyedMutex
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.coroutines.cancellation.CancellationException

object ImageResponse {
    private val pathMutex = KeyedMutex<String>()

    private fun pathToInputStream(path: String): InputStream = FileInputStream(path).buffered()

    private val knownExtensions = ImageUtil.ImageType.entries.map { it.extension } + listOf("jpeg", "tmp")

    /** find file with name when file extension is not known */
    fun findFileNameStartingWith(
        directoryPath: String,
        fileName: String,
    ): String? {
        // avoids listing the whole directory when possible
        knownExtensions.firstOrNull { File(directoryPath, "$fileName.$it").isFile }?.let {
            return "$directoryPath/$fileName.$it"
        }

        val target = "$fileName."
        File(directoryPath).listFiles().orEmpty().forEach { file ->
            if (file.name.startsWith(target)) {
                return "$directoryPath/${file.name}"
            }
        }
        return null
    }

    fun getCachedImageResponse(
        cachedFile: String,
        filePath: String,
    ): Pair<InputStream, String> {
        val fileType = cachedFile.substringAfter("$filePath.")
        return Pair(
            pathToInputStream(cachedFile),
            "image/$fileType",
        )
    }

    /**
     * Get a cached image response
     *
     * Note: The caller should also call [ImageResponse.clearCachedImage] when appropriate
     *
     * @param cacheSavePath where to save the cached image. Caller should decide to use perma cache or temp cache (OS temp dir)
     * @param fileName what the saved cache file should be named
     */
    suspend fun getImageResponse(
        saveDir: String,
        fileName: String,
        staleBefore: Long = 0,
        fetcher: suspend () -> Response,
    ): Pair<InputStream, String> {
        val lockKey =
            Path
                .of(saveDir, fileName)
                .toAbsolutePath()
                .normalize()
                .toString()

        return pathMutex.withLock(lockKey) {
            File(saveDir).mkdirs()

            val cachedFile = findFileNameStartingWith(saveDir, fileName)
            val filePath = "$saveDir/$fileName"

            val reusableCachedFile =
                if (cachedFile?.endsWith(".tmp") == true) {
                    File(cachedFile).delete()
                    null
                } else {
                    cachedFile
                }

            if (reusableCachedFile == null) {
                return@withLock fetchAndSaveImage(saveDir, fileName, fetcher)
            }

            if (File(reusableCachedFile).lastModified() >= staleBefore) {
                return@withLock getCachedImageResponse(reusableCachedFile, filePath)
            }

            try {
                refreshCachedImage(reusableCachedFile, filePath, fetcher)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                getCachedImageResponse(reusableCachedFile, filePath)
            }
        }
    }

    private suspend fun fetchAndSaveImage(
        saveDir: String,
        fileName: String,
        fetcher: suspend () -> Response,
    ): Pair<InputStream, String> {
        val filePath = "$saveDir/$fileName"
        val response = fetcher()

        try {
            if (response.code == 200) {
                val (actualSavePath, imageType) =
                    saveImage(
                        filePath,
                        response.body.byteStream(),
                        response.header("Content-Type"),
                    )
                return pathToInputStream(actualSavePath) to imageType
            } else {
                throw Exception("request error! ${response.code}")
            }
        } catch (e: IOException) {
            clearCachedImage(saveDir, fileName)
            throw e
        } finally {
            response.closeQuietly()
        }
    }

    private suspend fun refreshCachedImage(
        cachedFile: String,
        filePath: String,
        fetcher: suspend () -> Response,
    ): Pair<InputStream, String> {
        val response = fetcher()

        try {
            if (response.code != 200) {
                throw Exception("request error! ${response.code}")
            }

            val newImage = response.body.bytes()
            val currentImage = File(cachedFile)

            if (currentImage.readBytes().contentEquals(newImage)) {
                currentImage.setLastModified(System.currentTimeMillis())
                return getCachedImageResponse(cachedFile, filePath)
            }

            val (actualSavePath, imageType) =
                saveImage(
                    filePath,
                    newImage.inputStream(),
                    response.header("Content-Type"),
                )
            if (actualSavePath != cachedFile) {
                currentImage.delete()
            }
            return pathToInputStream(actualSavePath) to imageType
        } finally {
            response.closeQuietly()
        }
    }

    fun saveImage(
        filePath: String,
        image: InputStream,
        mimeType: String?,
    ): Pair<String, String> {
        val normalizedMime =
            mimeType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                ?.takeIf { it.startsWith("image/") }
        val targetPath = Path.of(filePath).toAbsolutePath().normalize()
        val parentDir = targetPath.parent.also { Files.createDirectories(it) }
        val hiddenStagingFile = Files.createTempFile(parentDir, ".${targetPath.fileName}-", ".tmp")
        try {
            image.use { input ->
                Files.newOutputStream(hiddenStagingFile).use { output -> input.copyTo(output) }
            }

            val imageType =
                ImageUtil.findImageType { Files.newInputStream(hiddenStagingFile) }
                    ?: ImageUtil.ImageType.entries.find { it.mime == normalizedMime }
            val extension =
                imageType?.extension
                    ?: normalizedMime?.let { MimeUtils.guessExtensionFromMimeType(it) }
                    ?: "jpg"

            val actualSavePath = "$filePath.$extension"
            Files.move(hiddenStagingFile, Path.of(actualSavePath), StandardCopyOption.REPLACE_EXISTING)
            return Pair(actualSavePath, imageType?.mime ?: normalizedMime ?: "image/jpeg")
        } finally {
            Files.deleteIfExists(hiddenStagingFile)
        }
    }

    fun clearCachedImage(
        saveDir: String,
        fileName: String,
    ) {
        while (true) {
            val cachedFile = findFileNameStartingWith(saveDir, fileName) ?: break
            if (!File(cachedFile).delete()) {
                break
            }
        }
    }

    fun clearImages(saveDir: String): Boolean = File(saveDir).deleteRecursively()
}
