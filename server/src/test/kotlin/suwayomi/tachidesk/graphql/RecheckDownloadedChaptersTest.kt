package suwayomi.tachidesk.graphql

import eu.kanade.tachiyomi.source.local.LocalSource
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.manga.impl.util.getChapterCbzPath
import suwayomi.tachidesk.manga.impl.util.getChapterDownloadPath
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.test.GraphQLTest
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecheckDownloadedChaptersTest : GraphQLTest() {
    private val testSourceId = 732_001L
    private val createdMangaIds = mutableListOf<Int>()
    private val createdFiles = mutableListOf<File>()

    @AfterEach
    fun cleanup() {
        createdFiles.forEach { file ->
            if (file.isDirectory) {
                file.deleteRecursively()
            } else {
                file.delete()
            }
        }
        createdFiles.clear()

        transaction {
            createdMangaIds.forEach { mangaId ->
                val chapterIds = ChapterTable.selectAll().where { ChapterTable.manga eq mangaId }.map { it[ChapterTable.id].value }
                chapterIds.forEach { chapterId ->
                    ChapterUserTable.deleteWhere { ChapterUserTable.chapter eq chapterId }
                }
                ChapterTable.deleteWhere { ChapterTable.manga eq mangaId }
                MangaTable.deleteWhere { MangaTable.id eq mangaId }
            }
            SourceTable.deleteWhere { SourceTable.id eq testSourceId }
            ExtensionTable.deleteWhere { ExtensionTable.pkgName eq "test.recheck.ext" }
        }
        createdMangaIds.clear()
    }

    private fun seedMangaWithSource(): Int {
        val mangaId =
            transaction {
                val extId =
                    ExtensionTable
                        .selectAll()
                        .where { ExtensionTable.pkgName eq "test.recheck.ext" }
                        .firstOrNull()
                        ?.get(ExtensionTable.id)
                        ?: ExtensionTable.insertAndGetId {
                            it[apkName] = "test.apk"
                            it[name] = "Test Recheck Ext"
                            it[pkgName] = "test.recheck.ext"
                            it[versionName] = "1.0"
                            it[versionCode] = 1
                            it[lang] = "en"
                            it[extensionLib] = "1.4"
                            it[contentWarning] = 0
                            it[isInstalled] = true
                        }
                if (SourceTable.selectAll().where { SourceTable.id eq testSourceId }.empty()) {
                    SourceTable.insert {
                        it[id] = testSourceId
                        it[name] = "Test Recheck Source"
                        it[lang] = "en"
                        it[extension] = extId
                    }
                }
                MangaTable
                    .insertAndGetId {
                        it[url] = "/recheck-manga-${System.nanoTime()}"
                        it[title] = "Recheck Test Manga"
                        it[sourceReference] = testSourceId
                    }.value
            }
        createdMangaIds.add(mangaId)
        return mangaId
    }

    private fun seedChapter(
        mangaId: Int,
        name: String,
        sourceOrder: Int,
        isDownloaded: Boolean,
        pageCount: Int = -1,
        koreaderHash: String? = null,
    ): Int =
        transaction {
            ChapterTable
                .insertAndGetId {
                    it[url] = "/ch-$sourceOrder-${System.nanoTime()}"
                    it[ChapterTable.name] = name
                    it[ChapterTable.sourceOrder] = sourceOrder
                    it[ChapterTable.manga] = mangaId
                    it[ChapterTable.isDownloaded] = isDownloaded
                    it[ChapterTable.pageCount] = pageCount
                    it[ChapterTable.koreaderHash] = koreaderHash
                }.value
        }

    @Test
    fun `recheckDownloadedChapters syncs CBZ, folder, empty folder, and missing downloads`() {
        val mangaId = seedMangaWithSource()
        val cbzChapterId = seedChapter(mangaId, "Chapter 1", 1, isDownloaded = false, pageCount = -1)
        val folderChapterId = seedChapter(mangaId, "Chapter 2", 2, isDownloaded = false, pageCount = -1)
        val emptyFolderChapterId = seedChapter(mangaId, "Chapter 3", 3, isDownloaded = false, pageCount = -1)
        val missingChapterId = seedChapter(mangaId, "Chapter 4", 4, isDownloaded = true, pageCount = 5, koreaderHash = "deadbeef")

        // Local source manga should be ignored
        val localMangaId =
            transaction {
                MangaTable
                    .insertAndGetId {
                        it[url] = "/local-recheck-${System.nanoTime()}"
                        it[title] = "Local Recheck"
                        it[sourceReference] = LocalSource.ID
                    }.value
            }
        createdMangaIds.add(localMangaId)
        val localChapterId = seedChapter(localMangaId, "Local Chapter 1", 1, isDownloaded = true, pageCount = 3)

        runBlocking {
            DownloadManager.clear()

            val cbzFile = File(getChapterCbzPath(mangaId, cbzChapterId))
            cbzFile.parentFile.mkdirs()
            ZipOutputStream(cbzFile.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("001.png"))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("002.png"))
                zip.write(byteArrayOf(4, 5, 6))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("ComicInfo.xml"))
                zip.write("<ComicInfo/>".toByteArray())
                zip.closeEntry()
            }
            createdFiles.add(cbzFile.parentFile)

            val folderDir = File(getChapterDownloadPath(mangaId, folderChapterId))
            folderDir.mkdirs()
            File(folderDir, "001.jpg").writeBytes(byteArrayOf(1, 2, 3))
            File(folderDir, "ComicInfo.xml").writeText("<ComicInfo/>")
            createdFiles.add(folderDir)

            val emptyFolderDir = File(getChapterDownloadPath(mangaId, emptyFolderChapterId))
            emptyFolderDir.mkdirs()
            File(emptyFolderDir, "ComicInfo.xml").writeText("<ComicInfo/>")
            createdFiles.add(emptyFolderDir)
        }

        val response =
            graphql(
                """
                mutation(${'$'}input: RecheckDownloadedChaptersInput!) {
                    recheckDownloadedChapters(input: ${'$'}input) {
                        clientMutationId
                        checkedCount
                        markedDownloadedCount
                        markedNotDownloadedCount
                    }
                }
                """.trimIndent(),
                mapOf("input" to mapOf("clientMutationId" to "recheck-1", "mangaId" to mangaId)),
            )

        response.assertNoErrors()
        assertEquals("recheck-1", response.dataPath("recheckDownloadedChapters", "clientMutationId"))
        assertEquals(4, (response.dataPath("recheckDownloadedChapters", "checkedCount") as Number).toInt())
        assertEquals(2, (response.dataPath("recheckDownloadedChapters", "markedDownloadedCount") as Number).toInt())
        assertEquals(1, (response.dataPath("recheckDownloadedChapters", "markedNotDownloadedCount") as Number).toInt())

        transaction {
            val cbzRow = ChapterTable.selectAll().where { ChapterTable.id eq cbzChapterId }.first()
            assertTrue(cbzRow[ChapterTable.isDownloaded])
            assertEquals(2, cbzRow[ChapterTable.pageCount])

            val folderRow = ChapterTable.selectAll().where { ChapterTable.id eq folderChapterId }.first()
            assertTrue(folderRow[ChapterTable.isDownloaded])
            assertEquals(1, folderRow[ChapterTable.pageCount])

            val emptyRow = ChapterTable.selectAll().where { ChapterTable.id eq emptyFolderChapterId }.first()
            assertFalse(emptyRow[ChapterTable.isDownloaded])

            val missingRow = ChapterTable.selectAll().where { ChapterTable.id eq missingChapterId }.first()
            assertFalse(missingRow[ChapterTable.isDownloaded])
            assertNull(missingRow[ChapterTable.koreaderHash])

            val cbzUserRow =
                ChapterUserTable
                    .selectAll()
                    .where { (ChapterUserTable.chapter eq cbzChapterId) and (ChapterUserTable.user eq 1) }
                    .first()
            assertTrue(cbzUserRow[ChapterUserTable.isDownloaded])

            val localRow = ChapterTable.selectAll().where { ChapterTable.id eq localChapterId }.first()
            assertTrue(localRow[ChapterTable.isDownloaded])
        }
    }
}
