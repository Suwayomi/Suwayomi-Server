package suwayomi.tachidesk.graphql

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import suwayomi.tachidesk.manga.impl.util.lang.EMPTY
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.test.GraphQLTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createLibraryManga
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The chapter count and the last read chapter reuse the chapter stats of the same request: whichever fields a query
 * selects, and at whatever depth, they must give what they gave on their own.
 */
class MangaChapterStatsQueryTest : GraphQLTest() {
    private fun insertChapter(
        mangaId: Int,
        sourceOrder: Int,
        lastReadAt: Long? = null,
        read: Boolean = false,
    ): Int =
        transaction {
            val chapterId =
                ChapterTable
                    .insertAndGetId {
                        it[url] = "$mangaId-$sourceOrder"
                        it[name] = "$sourceOrder"
                        it[ChapterTable.sourceOrder] = sourceOrder
                        it[manga] = mangaId
                        it[memo] = JsonObject.EMPTY
                    }.value
            if (lastReadAt != null) {
                ChapterUserTable.insert {
                    it[chapter] = chapterId
                    it[user] = 1
                    it[isRead] = read
                    it[ChapterUserTable.lastReadAt] = lastReadAt
                }
            }
            chapterId
        }

    private data class Library(
        val read: Int,
        val readLast: Int,
        val neverRead: Int,
        val neverReadLast: Int,
    )

    private fun createLibrary(): Library {
        val read = createLibraryManga("Read")
        insertChapter(read, 1, lastReadAt = 100L, read = true)
        val readLast = insertChapter(read, 2, lastReadAt = 300L, read = true)
        insertChapter(read, 3, lastReadAt = 200L)
        insertChapter(read, 4)
        val neverRead = createLibraryManga("Never read")
        insertChapter(neverRead, 1)
        val neverReadLast = insertChapter(neverRead, 2)
        return Library(read, readLast, neverRead, neverReadLast)
    }

    private fun mangas(selection: String): Map<Int, Map<*, *>> {
        val response = graphql("query { mangas(condition: { inLibrary: true }) { nodes { id $selection } } }")
        response.assertNoErrors()
        @Suppress("UNCHECKED_CAST")
        val nodes = response.dataPath("mangas", "nodes") as List<Map<*, *>>
        return nodes.associateBy { it["id"] as Int }
    }

    @Test
    fun libraryFieldsTogether() {
        val library = createLibrary()

        val mangas = mangas("chapters { totalCount } user { unreadCount lastReadChapter { id } }")

        val read = mangas.getValue(library.read)
        assertEquals(4, read.path("chapters", "totalCount"))
        assertEquals(2, read.path("user", "unreadCount"))
        assertEquals(library.readLast, read.path("user", "lastReadChapter", "id"))
        val neverRead = mangas.getValue(library.neverRead)
        assertEquals(2, neverRead.path("chapters", "totalCount"))
        assertEquals(2, neverRead.path("user", "unreadCount"))
        assertEquals(library.neverReadLast, neverRead.path("user", "lastReadChapter", "id"))
    }

    @Test
    fun statsSelectedAfterTheCount() {
        val library = createLibrary()

        val mangas = mangas("user { lastReadChapter { id } unreadCount } chapters { totalCount }")

        assertEquals(4, mangas.getValue(library.read).path("chapters", "totalCount"))
        assertEquals(library.readLast, mangas.getValue(library.read).path("user", "lastReadChapter", "id"))
    }

    @Test
    fun deprecatedFieldsAtTheMangaLevel() {
        val library = createLibrary()

        val mangas = mangas("unreadCount lastReadChapter { id } chapters { totalCount }")

        assertEquals(4, mangas.getValue(library.read).path("chapters", "totalCount"))
        assertEquals(2, mangas.getValue(library.read).path("unreadCount"))
        assertEquals(library.readLast, mangas.getValue(library.read).path("lastReadChapter", "id"))
    }

    @Test
    fun countAlone() {
        val library = createLibrary()

        val mangas = mangas("chapters { totalCount }")

        assertEquals(4, mangas.getValue(library.read).path("chapters", "totalCount"))
        assertEquals(2, mangas.getValue(library.neverRead).path("chapters", "totalCount"))
    }

    @Test
    fun lastReadChapterAlone() {
        val library = createLibrary()

        val mangas = mangas("user { lastReadChapter { id } }")

        assertEquals(library.readLast, mangas.getValue(library.read).path("user", "lastReadChapter", "id"))
        assertEquals(library.neverReadLast, mangas.getValue(library.neverRead).path("user", "lastReadChapter", "id"))
    }

    @AfterEach
    internal fun tearDown() {
        clearTables(ChapterUserTable, ChapterTable, MangaTable)
    }
}
