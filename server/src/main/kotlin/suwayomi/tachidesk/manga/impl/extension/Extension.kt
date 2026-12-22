package suwayomi.tachidesk.manga.impl.extension

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import android.app.Application
import android.content.Context
import android.content.pm.PackageInfo
import android.net.Uri
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.local.LocalSource
import io.github.oshai.kotlinlogging.KotlinLogging
import net.dongliu.apk.parser.ApkFile
import net.dongliu.apk.parser.bean.Icon
import okhttp3.CacheControl
import org.apache.commons.compress.archivers.zip.ZipFile
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.BatchUpdateStatement
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.statements.toExecutable
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.graphql.types.ExtensionType
import suwayomi.tachidesk.manga.impl.util.AndroidManifestParser
import suwayomi.tachidesk.manga.impl.util.PackageTools
import suwayomi.tachidesk.manga.impl.util.PackageTools.EXTENSION_FEATURE
import suwayomi.tachidesk.manga.impl.util.PackageTools.LIB_VERSION_MAX
import suwayomi.tachidesk.manga.impl.util.PackageTools.LIB_VERSION_MIN
import suwayomi.tachidesk.manga.impl.util.PackageTools.METADATA_CONTENT_WARNING
import suwayomi.tachidesk.manga.impl.util.PackageTools.METADATA_EXTENSION_LIB
import suwayomi.tachidesk.manga.impl.util.PackageTools.METADATA_NAME
import suwayomi.tachidesk.manga.impl.util.PackageTools.METADATA_NSFW
import suwayomi.tachidesk.manga.impl.util.PackageTools.METADATA_SOURCE_CLASS
import suwayomi.tachidesk.manga.impl.util.PackageTools.dex2jar
import suwayomi.tachidesk.manga.impl.util.PackageTools.getPackageInfo
import suwayomi.tachidesk.manga.impl.util.ResourceArscIconParser
import suwayomi.tachidesk.manga.impl.util.network.await
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.impl.util.storage.ImageResponse.clearCachedImage
import suwayomi.tachidesk.manga.impl.util.storage.ImageResponse.getImageResponse
import suwayomi.tachidesk.manga.impl.util.storage.ImageResponse.saveImage
import suwayomi.tachidesk.manga.model.dataclass.ContentWarning
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.ExtensionUserTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.manga.model.table.StubSourceTable
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.database.dbSuspendTransaction
import suwayomi.tachidesk.server.database.dbTransaction
import suwayomi.tachidesk.server.user.ForbiddenException
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.hasPermission
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.Path
import kotlin.io.path.absolutePathString
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteIfExists
import kotlin.io.path.deleteRecursively
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.inputStream
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSameFileAs
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.outputStream
import kotlin.io.path.relativeTo
import kotlin.io.path.walk

object Extension {
    private val logger = KotlinLogging.logger {}
    private val applicationDirs: ApplicationDirs by injectLazy()

    private suspend fun fetchExtensionFile(url: String): Path {
        val name = Uri.parse(url).lastPathSegment!!
        val savePath = Path(applicationDirs.tempRoot) / "extensions" / name
        // download jar file
        downloadExtension(url, savePath)

        return savePath
    }

    suspend fun installExtension(
        pkgName: String,
        userId: Int? = null,
        installPrivately: Boolean = false,
        isUpdate: Boolean = false,
    ): String {
        logger.debug { "Installing $pkgName" }
        if (!isUpdate && reuseInstalledExtension(pkgName, userId, installPrivately)) {
            return pkgName
        }
        val extension =
            transaction {
                ExtensionTable
                    .select(ExtensionTable.apkUrl, ExtensionTable.jarUrl)
                    .where { ExtensionTable.pkgName eq pkgName }
                    .firstOrNull()
            } ?: throw NullPointerException("Could not find extension for $pkgName")
        val jarUrl = extension[ExtensionTable.jarUrl]
        val apkUrl = extension[ExtensionTable.apkUrl]

        return when {
            jarUrl != null -> {
                installExtension(isUpdate = isUpdate, userId = userId, installPrivately = installPrivately) {
                    val jar = fetchExtensionFile(jarUrl)
                    val manifest = extractAndParseAndroidManifest(jar)
                    ExtensionPackage.Jar(jar, manifest)
                }
            }

            apkUrl != null -> {
                installExtension(isUpdate = isUpdate, userId = userId, installPrivately = installPrivately) {
                    val apk = fetchExtensionFile(apkUrl)
                    val packageInfo = getPackageInfo(apk)
                    ExtensionPackage.Apk(apk, packageInfo)
                }
            }

            else -> {
                throw NullPointerException("Could not find extension url for $pkgName")
            }
        }
    }

    private fun addHold(
        extensionId: Int,
        userId: Int,
    ) {
        val holds =
            ExtensionUserTable
                .selectAll()
                .where { (ExtensionUserTable.extension eq extensionId) and (ExtensionUserTable.user eq userId) }
                .count() > 0
        if (!holds) {
            ExtensionUserTable.insert {
                it[ExtensionUserTable.extension] = EntityID(extensionId, ExtensionTable)
                it[ExtensionUserTable.user] = EntityID(userId, UserAccountTable)
            }
        }
    }

    private fun reuseInstalledExtension(
        pkgName: String,
        userId: Int?,
        installPrivately: Boolean,
    ): Boolean =
        transaction {
            val record =
                ExtensionTable
                    .selectAll()
                    .where { ExtensionTable.pkgName eq pkgName }
                    .firstOrNull() ?: return@transaction false
            if (!record[ExtensionTable.isInstalled]) return@transaction false
            if (installPrivately) {
                if (userId != null) {
                    addHold(record[ExtensionTable.id].value, userId)
                }
            } else {
                ExtensionTable.update({ ExtensionTable.pkgName eq pkgName }) {
                    it[isPrivate] = false
                }
            }
            true
        }

    private fun copyToExtensionsRoot(
        inputStream: InputStream,
        extensionName: String,
    ): Path {
        val rootPath = Path(applicationDirs.tempRoot) / "extensions"
        val downloadedFile = rootPath.resolve(extensionName).normalize()
        check(downloadedFile.startsWith(rootPath) && downloadedFile.parent == rootPath) {
            "File '$extensionName' is not a valid extension file"
        }
        logger.debug { "Saving jar at $extensionName" }
        // download jar file
        downloadedFile.createParentDirectories()
        downloadedFile.outputStream().buffered().use { out ->
            inputStream.use {
                it.copyTo(out)
            }
        }
        return downloadedFile
    }

    suspend fun installExternalExtension(
        inputStream: InputStream,
        extensionName: String,
        userId: Int? = null,
        installPrivately: Boolean = false,
    ): String =
        when {
            extensionName.endsWith(".jar") -> {
                installExtension(isExternal = true, userId = userId, installPrivately = installPrivately) {
                    val jar = copyToExtensionsRoot(inputStream, extensionName)
                    val manifest = extractAndParseAndroidManifest(jar)
                    ExtensionPackage.Jar(jar, manifest)
                }
            }

            extensionName.endsWith(".apk") -> {
                installExtension(isExternal = true, userId = userId, installPrivately = installPrivately) {
                    val apk = copyToExtensionsRoot(inputStream, extensionName)
                    val packageInfo = getPackageInfo(apk)
                    ExtensionPackage.Apk(apk, packageInfo)
                }
            }

            else -> {
                throw NullPointerException("Could not find extension type for $extensionName")
            }
        }

    sealed class ExtensionPackage {
        abstract val file: Path
        abstract val metadata: PackageMetadata

        // Abstract hook for type-specific preprocessing
        abstract suspend fun prepareJarAndIcons(extensionsRoot: Path): Path

        fun getApkName(): String {
            val apkNameWithVersion = file.nameWithoutExtension + "-v${metadata.versionName}" + ".apk"

            return if (file.name.contains(metadata.versionName)) {
                file.name.substringBeforeLast(".") + ".apk"
            } else {
                apkNameWithVersion
            }
        }

        class Apk(
            override val file: Path,
            val packageInfo: PackageInfo,
        ) : ExtensionPackage() {
            override val metadata =
                PackageMetadata(
                    packageName = packageInfo.packageName,
                    versionName = packageInfo.versionName,
                    versionCode = packageInfo.versionCode,
                    reqFeatures = packageInfo.reqFeatures.orEmpty().map { it.name },
                    metaData = MetadataProvider.FromPackageInfo(packageInfo.applicationInfo.metaData),
                    label = packageInfo.applicationInfo.nonLocalizedLabel?.toString(),
                )

            override suspend fun prepareJarAndIcons(extensionsRoot: Path): Path {
                val jarFile = extensionsRoot / (getApkName().substringBeforeLast(".") + ".jar")
                jarFile.deleteIfExists()
                dex2jar(file, jarFile)
                extractAssetsFromApk(file, jarFile)
                extractAndCacheApkIcon(file, metadata.packageName)
                file.deleteExisting()
                return jarFile
            }
        }

        class Jar(
            override val file: Path,
            val manifest: AndroidManifestParser.AndroidManifest,
        ) : ExtensionPackage() {
            override val metadata =
                PackageMetadata(
                    packageName = manifest.packageName,
                    versionName = manifest.versionName!!,
                    versionCode = manifest.versionCode!!,
                    reqFeatures = manifest.usesFeatures.mapNotNull { it.name },
                    metaData = MetadataProvider.FromManifest(manifest.application!!.metaData),
                    label = manifest.application.label,
                )

            override suspend fun prepareJarAndIcons(extensionsRoot: Path): Path {
                val jarFile = extensionsRoot / (getApkName().substringBeforeLast(".") + ".jar")

                try {
                    jarFile.deleteIfExists()
                } catch (_: Exception) {
                    // This most likely means that the file could not get deleted during uninstallation on windows due
                    // to its strict file locking for loaded jars.
                    // We can just ignore it and reuse the existing jar since it's for the requested version anyway.
                    return jarFile
                }

                ZipFile.builder().setPath(file).get().use { jarZip ->
                    try {
                        cacheIcon(
                            metadata.packageName,
                            ResourceArscIconParser.extractIcon(jarZip),
                        )
                    } catch (e: Exception) {
                        logger.warn(e) { "Failed to extract icon from JAR ${metadata.packageName}" }
                    }
                }

                file.copyTo(jarFile)
                file.deleteExisting()
                return jarFile
            }
        }
    }

    data class PackageMetadata(
        val packageName: String,
        val versionName: String,
        val versionCode: Int,
        val reqFeatures: List<String>,
        val metaData: MetadataProvider,
        val label: String?,
    )

    sealed interface MetadataProvider {
        fun getString(key: String): String?

        fun getInt(key: String): Int

        class FromPackageInfo(
            private val bundle: android.os.Bundle,
        ) : MetadataProvider {
            override fun getString(key: String): String? = bundle.getString(key)

            override fun getInt(key: String): Int = bundle.getInt(key)
        }

        class FromManifest(
            private val list: List<AndroidManifestParser.MetaData>,
        ) : MetadataProvider {
            override fun getString(key: String): String? = list.find { it.name == key }?.value

            override fun getInt(key: String): Int = getString(key)?.toIntOrNull() ?: 0
        }
    }

    private fun getJarPath(apkName: String): Path {
        val fileNameWithoutType = apkName.substringBeforeLast(".")

        return Path(applicationDirs.extensionsRoot) / "$fileNameWithoutType.jar"
    }

    private fun getJarPath(extension: ResultRow): Path {
        val apkName =
            extension[ExtensionTable.apkName] ?: throw NullPointerException("Missing ${extension[ExtensionTable.pkgName]} apkName")

        return getJarPath(apkName)
    }

    private fun getJarPathForPkgName(pkgName: String): Path {
        val extension = transaction { ExtensionTable.selectAll().where { ExtensionTable.pkgName eq pkgName }.first() }

        return getJarPath(extension)
    }

    private fun unload(
        apkName: String,
        sources: List<Long> = emptyList(),
    ) {
        val jarPath = getJarPath(apkName)

        // clear all loaded sources
        sources.forEach { GetSource.unregisterSource(it) }

        // free up the file descriptor if exists
        PackageTools.jarLoaderMap.remove(jarPath.absolutePathString())?.close()
    }

    private fun unload(
        extension: ResultRow,
        sources: List<Long>,
    ) {
        val pkgName = extension[ExtensionTable.pkgName]
        val apkName = extension[ExtensionTable.apkName] ?: throw NullPointerException("Missing $pkgName apkName")

        unload(apkName, sources)
    }

    private fun unload(
        pkgName: String,
        withSources: Boolean,
    ) {
        val (extension, sources) =
            transaction {
                val extension = ExtensionTable.selectAll().where { ExtensionTable.pkgName eq pkgName }.first()
                val sources =
                    if (withSources) {
                        SourceTable
                            .selectAll()
                            .where {
                                SourceTable.extension eq extension[ExtensionTable.id].value
                            }.map { it[SourceTable.id].value }
                    } else {
                        emptyList()
                    }

                extension to sources
            }

        unload(extension, sources)
    }

    suspend fun installExtension(
        isExternal: Boolean = false,
        isUpdate: Boolean = false,
        userId: Int? = null,
        installPrivately: Boolean = false,
        fetchPackage: suspend () -> ExtensionPackage,
    ): String {
        val extPackage = fetchPackage()
        val metadata = extPackage.metadata
        val pkgName = metadata.packageName

        val extension =
            transaction {
                ExtensionTable
                    .select(
                        ExtensionTable.isInstalled,
                        ExtensionTable.versionCode,
                        ExtensionTable.isPrivate,
                        ExtensionTable.contentWarning,
                    ).where { ExtensionTable.pkgName eq pkgName }
                    .firstOrNull()
            }
        val restricted = userId != null && !hasPermission(userId, UserPermission.ACCESS_NSFW)
        if (restricted && (extension?.get(ExtensionTable.contentWarning) ?: 0) >= ContentWarning.MIXED.ordinal) {
            extPackage.file.deleteExisting()
            throw ForbiddenException()
        }

        val isInstalled = extension?.get(ExtensionTable.isInstalled) ?: isUpdate
        val existingIsPrivate = extension?.get(ExtensionTable.isPrivate)
        val isExternalUpdate = isExternal && metadata.versionCode > (extension?.get(ExtensionTable.versionCode) ?: -1)

        val targetPrivate =
            when {
                isUpdate -> existingIsPrivate ?: installPrivately
                isInstalled && isExternalUpdate -> (existingIsPrivate ?: false) && installPrivately
                else -> installPrivately
            }

        if (!metadata.reqFeatures.contains(EXTENSION_FEATURE)) {
            extPackage.file.deleteExisting()
            throw Exception("This file is not a Tachiyomi extension")
        }

        val libVersion = metadata.versionName.substringBeforeLast('.').toDouble()
        if (libVersion < LIB_VERSION_MIN || libVersion > LIB_VERSION_MAX) {
            extPackage.file.deleteExisting()
            throw Exception(
                "Lib version is $libVersion, while only versions " +
                    "$LIB_VERSION_MIN to $LIB_VERSION_MAX are allowed",
            )
        }

        if (extension != null && isInstalled && userId != null) {
            val visibleOp = ExtensionVisibility.extensionOp(userId) or ExtensionType.hasStoreListingOp()
            val visible =
                transaction {
                    ExtensionTable
                        .select(ExtensionTable.id)
                        .where { (ExtensionTable.pkgName eq pkgName) and visibleOp }
                        .count() > 0
                }
            if (!visible) {
                extPackage.file.deleteExisting()
                throw Exception("Extension \"$pkgName (v${metadata.versionName})\" already installed")
            }
        }

        if (isExternal && isInstalled && !isExternalUpdate && !isUpdate) {
            extPackage.file.deleteExisting()
            throw Exception("Extension \"$pkgName (v${metadata.versionName})\" already installed")
        }

        if (!isUpdate && !isExternalUpdate && reuseInstalledExtension(pkgName, userId, installPrivately)) {
            extPackage.file.deleteExisting()
            return pkgName
        }

        var contentWarning =
            extPackage.metadata
                .metaData
                .getInt(METADATA_CONTENT_WARNING)
        if (contentWarning == 0) {
            contentWarning = extPackage.metadata
                .metaData
                .getString(METADATA_CONTENT_WARNING)
                ?.toIntOrNull() ?: 0
            if (contentWarning == 0) {
                contentWarning = extPackage.metadata
                    .metaData
                    .getString(METADATA_NSFW)
                    ?.toIntOrNull() ?: 0
            }
        }

        if (restricted && contentWarning >= ContentWarning.MIXED.ordinal) {
            extPackage.file.deleteExisting()
            throw ForbiddenException()
        }

        val sourceClass =
            metadata.metaData
                .getString(METADATA_SOURCE_CLASS)!!
                .trim()

        val className =
            if (sourceClass.startsWith(".")) {
                pkgName + sourceClass
            } else {
                sourceClass
            }

        logger.debug { "Main class for extension is $className" }

        val extensionsRoot = Path(applicationDirs.extensionsRoot)
        val jarFile = extPackage.prepareJarAndIcons(extensionsRoot)

        val oldJarFile =
            try {
                getJarPathForPkgName(pkgName)
            } catch (_: Exception) {
                null
            }

        val isSameFile = jarFile.toAbsolutePath() == oldJarFile?.toAbsolutePath()
        check(!isSameFile) { "Extension can't be updated to the same version. Reinstall the extension instead" }

        return PackageTools.blockJarUsageWhile(listOfNotNull(oldJarFile, jarFile)) { loadExtensionSources ->
            val apkName = extPackage.getApkName()

            dbSuspendTransaction {
                try {
                    val extensionName =
                        metadata.metaData.getString(METADATA_NAME)
                            ?: metadata.label?.substringAfter("Tachiyomi: ")
                            ?: throw Exception("Could not resolve extension name")

                    val extensionLibVersion =
                        metadata.metaData
                            .getString(METADATA_EXTENSION_LIB)
                            .takeUnless { it == "0" }
                            ?: metadata.versionName.substringBeforeLast('.')

                    val unloadOldJar = isInstalled
                    if (unloadOldJar) {
                        unload(pkgName = pkgName, withSources = true)
                    }

                    setupJar(
                        extensionMainClassInstance = loadExtensionSources(jarFile, className),
                        className = className,
                        extensionName = extensionName,
                        extensionLibVersion = extensionLibVersion,
                        apkName = apkName,
                        pkgName = pkgName,
                        versionName = metadata.versionName,
                        versionCode = metadata.versionCode,
                        contentWarning = contentWarning,
                        isPrivate = targetPrivate,
                    )

                    if (!isUpdate && installPrivately && userId != null) {
                        val extensionId =
                            ExtensionTable
                                .select(ExtensionTable.id)
                                .where { ExtensionTable.pkgName eq pkgName }
                                .first()[ExtensionTable.id]
                                .value
                        addHold(extensionId, userId)
                    }

                    val removeOldJarFile = oldJarFile != null && oldJarFile.exists() && !jarFile.isSameFileAs(oldJarFile)
                    if (removeOldJarFile) {
                        tryToDeleteFile(oldJarFile)
                    }

                    removeDeletionOnStartupRequest(jarFile)
                } catch (e: Throwable) {
                    unload(apkName = apkName)

                    jarFile.deleteIfExists()

                    throw e
                }
            }

            pkgName
        }
    }

    private fun setupJar(
        extensionMainClassInstance: Any,
        className: String,
        extensionName: String,
        extensionLibVersion: String,
        apkName: String,
        pkgName: String,
        versionName: String,
        versionCode: Int,
        contentWarning: Int,
        isPrivate: Boolean,
    ) {
        // collect sources from the extension
        val httpSources: List<Source> =
            when (extensionMainClassInstance) {
                is Source -> listOf(extensionMainClassInstance)
                is SourceFactory -> extensionMainClassInstance.createSources()
                else -> throw RuntimeException("Unknown source class type! ${extensionMainClassInstance.javaClass}")
            }

        val langs = httpSources.map { it.lang }.toSet()
        val extensionLang =
            when (langs.size) {
                0 -> ""
                1 -> langs.first()
                else -> "all"
            }

        dbTransaction {
            ExtensionTable.upsert(keys = arrayOf(ExtensionTable.pkgName)) {
                it[this.apkName] = apkName
                it[name] = extensionName
                it[this.pkgName] = pkgName
                it[this.versionName] = versionName
                it[this.versionCode] = versionCode.toLong()
                it[extensionLib] = extensionLibVersion
                it[lang] = extensionLang
                it[this.contentWarning] = contentWarning
                it[this.isInstalled] = true
                it[this.hasUpdate] = false
                it[this.isPrivate] = isPrivate
                it[this.classFQName] = className
            }

            val extensionId =
                ExtensionTable
                    .select(
                        ExtensionTable.id,
                    ).where { ExtensionTable.pkgName eq pkgName }
                    .first()[ExtensionTable.id]
                    .value

            val dbSourceIds =
                SourceTable
                    .select(
                        SourceTable.id,
                    ).where { SourceTable.extension eq extensionId }
                    .map { it[SourceTable.id].value }
            val httpSourceIds = httpSources.map { it.id }.toSet()

            val (sourceIdsToUpdate, sourceIdsToDelete) = dbSourceIds.partition { it in httpSourceIds }
            val sourcesToInsert = httpSources.filterNot { sourceIdsToUpdate.contains(it.id) }

            SourceTable.deleteWhere { SourceTable.id inList sourceIdsToDelete }

            SourceTable.batchInsert(sourcesToInsert) {
                this[SourceTable.id] = it.id
                this[SourceTable.name] = it.name
                this[SourceTable.lang] = it.lang
                this[SourceTable.extension] = extensionId
                this[SourceTable.contentWarning] = contentWarning
            }

            if (sourceIdsToUpdate.isNotEmpty()) {
                BatchUpdateStatement(SourceTable)
                    .apply {
                        sourceIdsToUpdate.forEach { sourceId ->
                            addBatch(EntityID(sourceId, SourceTable))

                            val httpSource = httpSources.find { it.id == sourceId }!!

                            this[SourceTable.name] = httpSource.name
                            this[SourceTable.lang] = httpSource.lang
                            this[SourceTable.extension] = extensionId
                            this[SourceTable.contentWarning] = contentWarning
                        }
                    }.toExecutable()
                    .execute(this@dbTransaction)
            }

            StubSourceTable.batchUpsert(httpSources, StubSourceTable.id) {
                this[StubSourceTable.id] = it.id
                this[StubSourceTable.name] = it.name
                this[StubSourceTable.lang] = it.lang
            }
        }
    }

    private fun extractAndCacheApkIcon(
        apkFile: Path,
        pkgName: String,
    ) {
        try {
            val iconData =
                ApkFile(apkFile.toFile()).use { apk ->
                    apk.allIcons
                        .filterIsInstance<Icon>()
                        .mapNotNull { it.data?.let { data -> data to it.density } }
                        .maxByOrNull { (_, density) -> density }
                        ?.first
                }
            if (iconData == null) {
                logger.warn { "No icon found in APK $pkgName" }
                return
            }
            cacheIcon(pkgName, iconData.inputStream())
        } catch (e: Exception) {
            logger.warn(e) { "Failed to extract icon from APK $pkgName" }
        }
    }

    private fun cacheIcon(
        pkgName: String,
        inputStream: InputStream,
    ) {
        val iconCacheDir = Path(applicationDirs.extensionsRoot) / "icon"
        iconCacheDir.createDirectories()
        clearCachedImage(iconCacheDir.absolutePathString(), pkgName)
        saveImage("$iconCacheDir/$pkgName", inputStream, null)
    }

    @OptIn(ExperimentalPathApi::class)
    private fun extractAssetsFromApk(
        apkFile: Path,
        jarFile: Path,
    ) {
        val assetsFolder = apkFile.parent / "${apkFile.nameWithoutExtension}_assets"
        assetsFolder.createDirectories()
        ZipInputStream(apkFile.inputStream()).use { zipInputStream ->
            var zipEntry = zipInputStream.nextEntry
            while (zipEntry != null) {
                if (zipEntry.name.startsWith("assets/") && !zipEntry.isDirectory) {
                    val assetFile = assetsFolder / zipEntry.name
                    assetFile.createParentDirectories()
                    assetFile.outputStream().use { outputStream ->
                        zipInputStream.copyTo(outputStream)
                    }
                }
                zipEntry = zipInputStream.nextEntry
            }
        }

        val tempJarFile = jarFile.parent / "${jarFile.nameWithoutExtension}_temp.jar"
        ZipInputStream(jarFile.inputStream()).use { jarZipInputStream ->
            ZipOutputStream(tempJarFile.outputStream()).use { jarZipOutputStream ->
                var zipEntry = jarZipInputStream.nextEntry
                while (zipEntry != null) {
                    if (!zipEntry.name.startsWith("META-INF/")) {
                        jarZipOutputStream.putNextEntry(ZipEntry(zipEntry.name))
                        jarZipInputStream.copyTo(jarZipOutputStream)
                    }
                    zipEntry = jarZipInputStream.nextEntry
                }
                assetsFolder.walk().forEach { file ->
                    if (file.isRegularFile()) {
                        jarZipOutputStream.putNextEntry(ZipEntry(file.relativeTo(assetsFolder).toString().replace("\\", "/")))
                        file.inputStream().use { inputStream ->
                            inputStream.copyTo(jarZipOutputStream)
                        }
                        jarZipOutputStream.closeEntry()
                    }
                }
            }
        }

        jarFile.deleteIfExists()
        tempJarFile.copyTo(jarFile)
        tempJarFile.deleteExisting()

        assetsFolder.deleteRecursively()
    }

    private fun extractAndParseAndroidManifest(jar: Path): AndroidManifestParser.AndroidManifest =
        ZipFile.builder().setPath(jar).get().use { jarZip ->
            jarZip.getInputStream(jarZip.getEntry("AndroidManifest.xml")).use {
                AndroidManifestParser.parse(it)
            }
        }

    private val network: NetworkHelper by injectLazy()

    private suspend fun downloadExtension(
        url: String,
        savePath: Path,
    ) {
        val response =
            network.client
                .newCall(
                    GET(url, cache = CacheControl.FORCE_NETWORK),
                ).await()

        savePath.createParentDirectories()
        response.body.byteStream().use {
            savePath.outputStream().buffered().use { out ->
                it.copyTo(out)
            }
        }
    }

    private val filesToDeleteOnStartup = ConcurrentHashMap.newKeySet<String>()
    private val preferences = Injekt.get<Application>().getSharedPreferences(Extension.javaClass.name, Context.MODE_PRIVATE)
    private const val FILES_TO_DELETE = "files_to_delete"

    fun cleanupExtensionFiles() {
        logger.debug { "Cleanup extension files that could not be deleted during extension update/deinstallation" }
        val failedFileDeletions =
            preferences
                .getStringSet(FILES_TO_DELETE, emptySet())
                ?.filterNot {
                    runCatching { Path(it).deleteIfExists() }.getOrDefault(false)
                }.orEmpty()
        preferences.edit().putStringSet(FILES_TO_DELETE, failedFileDeletions.toSet()).apply()
    }

    private fun tryToDeleteFile(file: Path) {
        try {
            file.deleteIfExists()
        } catch (e: Exception) {
            logger.warn(e) { "Could not delete file $file, requesting deletion on startup" }
            filesToDeleteOnStartup.add(file.toRealPath().absolutePathString())
            preferences.edit().putStringSet(FILES_TO_DELETE, filesToDeleteOnStartup).apply()
        }
    }

    private fun removeDeletionOnStartupRequest(file: Path) {
        filesToDeleteOnStartup.remove(file.toRealPath().absolutePathString())
        preferences.edit().putStringSet(FILES_TO_DELETE, filesToDeleteOnStartup).apply()
    }

    private fun removeInstalledExtension(
        extensionRecord: ResultRow,
        extensionId: Int,
        pkgName: String,
    ) {
        val sources = SourceTable.selectAll().where { SourceTable.extension eq extensionId }.map { it[SourceTable.id].value }

        SourceTable.deleteWhere { SourceTable.extension eq extensionId }

        if (extensionRecord[ExtensionTable.isObsolete] || extensionRecord[ExtensionTable.apkUrl] == null) {
            ExtensionTable.deleteWhere { ExtensionTable.pkgName eq pkgName }
        } else {
            ExtensionTable.update({ ExtensionTable.pkgName eq pkgName }) {
                it[isInstalled] = false
                it[hasUpdate] = false
                it[isPrivate] = false
                it[apkName] = null
            }
        }

        unload(extensionRecord, sources)

        tryToDeleteFile(getJarPath(extensionRecord))
    }

    fun uninstallExtension(
        pkgName: String,
        userId: Int? = null,
        isAdmin: Boolean = false,
    ) {
        logger.debug { "Uninstalling $pkgName" }

        transaction {
            val extensionRecord = ExtensionTable.selectAll().where { ExtensionTable.pkgName eq pkgName }.first()
            val extensionId = extensionRecord[ExtensionTable.id].value

            if (userId != null && !isAdmin) {
                ExtensionUserTable.deleteWhere { (ExtensionUserTable.extension eq extensionId) and (ExtensionUserTable.user eq userId) }
                if (!extensionRecord[ExtensionTable.isPrivate]) {
                    ExtensionTable.update({ ExtensionTable.pkgName eq pkgName }) {
                        it[isPrivate] = true
                    }
                }
                val holds =
                    ExtensionUserTable.selectAll().where { ExtensionUserTable.extension eq extensionId }.count()
                if (holds > 0) return@transaction
            } else {
                ExtensionUserTable.deleteWhere { ExtensionUserTable.extension eq extensionId }
            }

            removeInstalledExtension(extensionRecord, extensionId, pkgName)
        }
    }

    fun uninstallIfOrphaned(pkgName: String) {
        transaction {
            val extensionRecord =
                ExtensionTable.selectAll().where { ExtensionTable.pkgName eq pkgName }.firstOrNull()
                    ?: return@transaction
            val extensionId = extensionRecord[ExtensionTable.id].value
            if (extensionRecord[ExtensionTable.isInstalled] &&
                extensionRecord[ExtensionTable.isPrivate] &&
                ExtensionUserTable.selectAll().where { ExtensionUserTable.extension eq extensionId }.count() == 0L
            ) {
                removeInstalledExtension(extensionRecord, extensionId, pkgName)
            }
        }
    }

    suspend fun updateExtension(
        pkgName: String,
        userId: Int? = null,
    ): String {
        val targetExtension =
            checkNotNull(ExtensionsList.updateMap[pkgName]) {
                "Extension update information for \"$pkgName\" missing. Refetch the extensions"
            }
        if (
            targetExtension.contentWarning >= ContentWarning.MIXED &&
            userId != null &&
            !hasPermission(userId, UserPermission.ACCESS_NSFW)
        ) {
            throw ForbiddenException()
        }

        logger.debug { "Updating $pkgName to ${targetExtension.versionName}" }

        val result = installExtension(pkgName, userId = userId, isUpdate = true)

        ExtensionsList.updateMap.remove(pkgName)

        return result
    }

    suspend fun getExtensionIcon(pkgName: String): Pair<InputStream, String> {
        val cacheSaveDir = "${applicationDirs.extensionsRoot}/icon"

        if (pkgName == LocalSource::class.java.`package`.name) {
            return getImageResponse(cacheSaveDir, "localSource") {
                network.client
                    .newCall(GET("", cache = CacheControl.FORCE_NETWORK))
                    .await()
            }
        }

        val iconUrl =
            transaction { ExtensionTable.selectAll().where { ExtensionTable.pkgName eq pkgName }.first() }[ExtensionTable.iconUrl]

        return getImageResponse(cacheSaveDir, pkgName) {
            network.client
                .newCall(
                    GET(iconUrl, cache = CacheControl.FORCE_NETWORK),
                ).await()
        }
    }

    fun proxyExtensionIconUrl(pkgName: String): String = "/api/v1/extension/icon/$pkgName"
}
