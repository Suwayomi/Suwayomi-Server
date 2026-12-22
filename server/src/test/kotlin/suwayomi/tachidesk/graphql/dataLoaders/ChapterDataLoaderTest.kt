package suwayomi.tachidesk.graphql.dataLoaders

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import graphql.GraphQLContext
import kotlinx.serialization.json.JsonObject
import org.dataloader.DataLoader
import org.dataloader.DataLoaderFactory
import org.dataloader.DataLoaderRegistry
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.graphql.server.toGraphQLContext
import suwayomi.tachidesk.graphql.types.ChapterType
import suwayomi.tachidesk.manga.impl.util.lang.EMPTY
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.server.JavalinSetup
import suwayomi.tachidesk.server.user.UserType
import suwayomi.tachidesk.test.ApplicationTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createLibraryManga
import java.time.Duration
import java.util.concurrent.CompletableFuture

class ChapterDataLoaderTest : ApplicationTest() {
    private val createdUserIds = mutableListOf<Int>()

    @AfterEach
    fun cleanup() {
        clearTables(ChapterUserTable, ChapterTable, MangaTable)
        transaction {
            createdUserIds.forEach { userId ->
                UserAccountTable.deleteWhere { UserAccountTable.id eq userId }
            }
        }
        createdUserIds.clear()
    }

    private fun insertChapter(
        mangaId: Int,
        name: String,
        sourceOrder: Int,
        userId: Int? = 1,
        read: Boolean = false,
        downloaded: Boolean = false,
        bookmarked: Boolean = false,
        chapterNumber: Float = sourceOrder.toFloat(),
        lastReadAt: Long = 0L,
        fetchedAt: Long = 0L,
        dateUpload: Long = 0L,
    ): Int =
        transaction {
            val chapterId =
                ChapterTable
                    .insertAndGetId {
                        it[ChapterTable.url] = "ch-$mangaId-$sourceOrder"
                        it[ChapterTable.name] = name
                        it[ChapterTable.sourceOrder] = sourceOrder
                        it[ChapterTable.manga] = mangaId
                        it[ChapterTable.chapter_number] = chapterNumber
                        it[ChapterTable.fetchedAt] = fetchedAt
                        it[ChapterTable.date_upload] = dateUpload
                        it[ChapterTable.memo] = JsonObject.EMPTY
                    }.value

            userId?.let {
                insertChapterUser(
                    chapterId = chapterId,
                    userId = it,
                    read = read,
                    downloaded = downloaded,
                    bookmarked = bookmarked,
                    lastReadAt = lastReadAt,
                )
            }
            chapterId
        }

    private fun insertChapterUser(
        chapterId: Int,
        userId: Int,
        read: Boolean = false,
        downloaded: Boolean = false,
        bookmarked: Boolean = false,
        lastReadAt: Long = 0L,
    ) {
        transaction {
            ChapterUserTable.insert {
                it[chapter] = chapterId
                it[user] = userId
                it[isRead] = read
                it[isDownloaded] = downloaded
                it[isBookmarked] = bookmarked
                it[ChapterUserTable.lastReadAt] = lastReadAt
            }
        }
    }

    private fun createUser(username: String): Int =
        transaction {
            val userId =
                UserAccountTable
                    .insertAndGetId {
                        it[UserAccountTable.username] = username
                        it[password] = "password"
                    }.value
            createdUserIds.add(userId)
            userId
        }

    // -- firstChapterPerManga tests --

    @Test
    fun `returns empty map for empty manga ids`() {
        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = emptyList(),
                    userId = 1,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }
        assertEquals(emptyMap<Int, Any>(), result)
    }

    @Test
    fun `returns one chapter per manga ordered by sourceOrder ASC`() {
        val manga1 = createLibraryManga("Manga 1")
        val manga2 = createLibraryManga("Manga 2")
        insertChapter(manga1, "Ch 1", sourceOrder = 1)
        insertChapter(manga1, "Ch 2", sourceOrder = 2)
        insertChapter(manga1, "Ch 3", sourceOrder = 3)
        insertChapter(manga2, "Ch 1", sourceOrder = 1)
        insertChapter(manga2, "Ch 2", sourceOrder = 2)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1, manga2),
                    userId = 1,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        assertEquals(2, result.size)
        assertEquals("Ch 1", result[manga1]?.name)
        assertEquals("Ch 1", result[manga2]?.name)
    }

    @Test
    fun `ranking without the user data join finds the same chapters with the user's data`() {
        val manga1 = createLibraryManga("Manga 1")
        val manga2 = createLibraryManga("Manga 2")
        insertChapter(manga1, "Old", sourceOrder = 1, fetchedAt = 100L, read = true, lastReadAt = 5L)
        insertChapter(manga1, "New", sourceOrder = 2, fetchedAt = 200L, read = true, lastReadAt = 7L)
        insertChapter(manga2, "Same time, lower order", sourceOrder = 1, fetchedAt = 300L)
        insertChapter(manga2, "Same time, higher order", sourceOrder = 2, fetchedAt = 300L, userId = null)

        val orderBy = listOf(ChapterTable.fetchedAt to SortOrder.DESC, ChapterTable.sourceOrder to SortOrder.DESC)
        val (withJoin, withoutJoin) =
            transaction {
                firstChapterPerManga(listOf(manga1, manga2), 1, orderBy) to
                    firstChapterPerManga(listOf(manga1, manga2), 1, orderBy, rankOnUserData = false)
            }

        assertEquals(withJoin.mapValues { it.value.id }, withoutJoin.mapValues { it.value.id })
        assertEquals("New", withoutJoin[manga1]?.name)
        assertEquals(true, withoutJoin[manga1]?.isRead)
        assertEquals(7L, withoutJoin[manga1]?.lastReadAt)
        assertEquals("Same time, higher order", withoutJoin[manga2]?.name)
    }

    @Test
    fun `returns one chapter per manga ordered by sourceOrder DESC`() {
        val manga1 = createLibraryManga("Manga 1")
        insertChapter(manga1, "Ch 1", sourceOrder = 1)
        insertChapter(manga1, "Ch 2", sourceOrder = 2)
        insertChapter(manga1, "Ch 3", sourceOrder = 3)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.DESC),
                )
            }

        assertEquals("Ch 3", result[manga1]?.name)
    }

    @Test
    fun `filter limits which chapters are considered`() {
        val manga1 = createLibraryManga("Manga 1")
        insertChapter(manga1, "Ch 1 unread", sourceOrder = 1, read = false)
        insertChapter(manga1, "Ch 2 read", sourceOrder = 2, read = true)
        insertChapter(manga1, "Ch 3 read", sourceOrder = 3, read = true)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    filter = ChapterUserTable.isRead eq true,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        // should skip Ch 1 (unread) and return Ch 2 as first read chapter
        assertEquals("Ch 2 read", result[manga1]?.name)
    }

    @Test
    fun `returns null for manga with no matching chapters`() {
        val manga1 = createLibraryManga("Manga 1")
        insertChapter(manga1, "Ch 1", sourceOrder = 1, read = false)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    filter = ChapterUserTable.isRead eq true,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        assertNull(result[manga1])
    }

    @Test
    fun `returns null for manga with no chapters`() {
        val manga1 = createLibraryManga("Manga 1")

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        assertNull(result[manga1])
    }

    // -- Simulates LastReadChapterForMangaDataLoader --

    @Test
    fun `lastRead - returns chapter with most recent lastReadAt`() {
        val manga1 = createLibraryManga("Manga 1")
        insertChapter(manga1, "Ch 1", sourceOrder = 1, lastReadAt = 100L)
        insertChapter(manga1, "Ch 2", sourceOrder = 2, lastReadAt = 300L)
        insertChapter(manga1, "Ch 3", sourceOrder = 3, lastReadAt = 200L)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    orderBy = listOf(ChapterUserTable.lastReadAt to SortOrder.DESC),
                )
            }

        assertEquals("Ch 2", result[manga1]?.name)
    }

    @Test
    fun `lastRead - breaks equal timestamps by highest sourceOrder`() {
        val mangaId = createLibraryManga("Last Read Tie")
        insertChapter(mangaId, "Ch 1", sourceOrder = 1, lastReadAt = 300L)
        insertChapter(mangaId, "Ch 2", sourceOrder = 2, lastReadAt = 300L)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = 1,
                    orderBy =
                        listOf(
                            ChapterUserTable.lastReadAt to SortOrder.DESC,
                            ChapterTable.sourceOrder to SortOrder.DESC,
                        ),
                )
            }

        assertEquals("Ch 2", result[mangaId]?.name)
    }

    @Test
    fun `lastRead - a real timestamp wins over a missing user row`() {
        val mangaId = createLibraryManga("Last Read Missing State")
        insertChapter(mangaId, "Never read", sourceOrder = 2, userId = null)
        insertChapter(mangaId, "Actually read", sourceOrder = 1, lastReadAt = 300L)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = 1,
                    orderBy =
                        listOf(
                            ChapterUserTable.lastReadAt to SortOrder.DESC_NULLS_LAST,
                            ChapterTable.sourceOrder to SortOrder.DESC,
                        ),
                )
            }

        assertEquals("Actually read", result[mangaId]?.name)
    }

    // -- Simulates LatestReadChapterForMangaDataLoader --

    @Test
    fun `latestRead - returns read chapter with highest sourceOrder`() {
        val manga1 = createLibraryManga("Manga 1")
        insertChapter(manga1, "Ch 1", sourceOrder = 1, read = true)
        insertChapter(manga1, "Ch 2", sourceOrder = 2, read = true)
        insertChapter(manga1, "Ch 3", sourceOrder = 3, read = false)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    filter = ChapterUserTable.isRead eq true,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.DESC),
                )
            }

        assertEquals("Ch 2", result[manga1]?.name)
    }

    @Test
    fun `latestRead - excludes a chapter with no user row`() {
        val mangaId = createLibraryManga("Latest Read Missing State")
        insertChapter(mangaId, "Read chapter", sourceOrder = 1, read = true)
        insertChapter(mangaId, "No user state", sourceOrder = 2, userId = null)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = 1,
                    filter = ChapterUserTable.isRead eq true,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.DESC),
                )
            }

        assertEquals("Read chapter", result[mangaId]?.name)
    }

    // -- Simulates FirstUnreadChapterForMangaDataLoader --

    @Test
    fun `firstUnread - returns unread chapter with lowest sourceOrder`() {
        val manga1 = createLibraryManga("Manga 1")
        insertChapter(manga1, "Ch 1", sourceOrder = 1, read = true)
        insertChapter(manga1, "Ch 2", sourceOrder = 2, read = false)
        insertChapter(manga1, "Ch 3", sourceOrder = 3, read = false)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    filter = ChapterUserTable.isRead eq false,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        assertEquals("Ch 2", result[manga1]?.name)
    }

    // -- Simulates LatestFetchedChapterForMangaDataLoader --

    @Test
    fun `latestFetched - returns chapter with most recent fetchedAt`() {
        val manga1 = createLibraryManga("Manga 1")
        insertChapter(manga1, "Ch 1", sourceOrder = 1, fetchedAt = 100L)
        insertChapter(manga1, "Ch 2", sourceOrder = 2, fetchedAt = 300L)
        insertChapter(manga1, "Ch 3", sourceOrder = 3, fetchedAt = 300L)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    orderBy = listOf(ChapterTable.fetchedAt to SortOrder.DESC, ChapterTable.sourceOrder to SortOrder.DESC),
                )
            }

        // Same fetchedAt → tiebreak by sourceOrder DESC → Ch 3
        assertEquals("Ch 3", result[manga1]?.name)
    }

    // -- Simulates LatestUploadedChapterForMangaDataLoader --

    @Test
    fun `latestUploaded - returns chapter with most recent dateUpload`() {
        val manga1 = createLibraryManga("Manga 1")
        insertChapter(manga1, "Ch 1", sourceOrder = 1, dateUpload = 500L)
        insertChapter(manga1, "Ch 2", sourceOrder = 2, dateUpload = 100L)
        insertChapter(manga1, "Ch 3", sourceOrder = 3, dateUpload = 300L)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    orderBy = listOf(ChapterTable.date_upload to SortOrder.DESC, ChapterTable.sourceOrder to SortOrder.DESC),
                )
            }

        assertEquals("Ch 1", result[manga1]?.name)
    }

    @Test
    fun `latestUploaded - breaks equal upload dates by highest sourceOrder`() {
        val mangaId = createLibraryManga("Upload Date Tie")
        insertChapter(mangaId, "Ch 1", sourceOrder = 1, dateUpload = 500L)
        insertChapter(mangaId, "Ch 2", sourceOrder = 2, dateUpload = 500L)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = 1,
                    orderBy = listOf(ChapterTable.date_upload to SortOrder.DESC, ChapterTable.sourceOrder to SortOrder.DESC),
                )
            }

        assertEquals("Ch 2", result[mangaId]?.name)
    }

    // -- Simulates HighestNumberedChapterForMangaDataLoader --

    @Test
    fun `highestNumbered - returns chapter with highest chapterNumber above 0`() {
        val manga1 = createLibraryManga("Manga 1")
        insertChapter(manga1, "Ch 1", sourceOrder = 1, chapterNumber = 1f)
        insertChapter(manga1, "Ch 2", sourceOrder = 2, chapterNumber = 50f)
        insertChapter(manga1, "Ch 3", sourceOrder = 3, chapterNumber = 25f)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1),
                    userId = 1,
                    filter = ChapterTable.chapter_number greater 0f,
                    orderBy = listOf(ChapterTable.chapter_number to SortOrder.DESC_NULLS_LAST),
                )
            }

        assertEquals("Ch 2", result[manga1]?.name)
    }

    @Test
    fun `highestNumbered - breaks equal numbers by highest sourceOrder`() {
        val mangaId = createLibraryManga("Chapter Number Tie")
        insertChapter(mangaId, "Ch 1", sourceOrder = 1, chapterNumber = 50f)
        insertChapter(mangaId, "Ch 2", sourceOrder = 2, chapterNumber = 50f)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = 1,
                    filter = ChapterTable.chapter_number greater 0f,
                    orderBy =
                        listOf(
                            ChapterTable.chapter_number to SortOrder.DESC_NULLS_LAST,
                            ChapterTable.sourceOrder to SortOrder.DESC,
                        ),
                )
            }

        assertEquals("Ch 2", result[mangaId]?.name)
    }

    // -- Multi-manga batch test --

    @Test
    fun `batch - correctly partitions results across multiple manga`() {
        val manga1 = createLibraryManga("Manga 1")
        val manga2 = createLibraryManga("Manga 2")
        val manga3 = createLibraryManga("Manga 3")
        insertChapter(manga1, "M1-Ch1", sourceOrder = 1, read = false)
        insertChapter(manga1, "M1-Ch2", sourceOrder = 2, read = true)
        insertChapter(manga2, "M2-Ch1", sourceOrder = 1, read = true)
        insertChapter(manga2, "M2-Ch2", sourceOrder = 2, read = false)
        // manga3 has no unread chapters
        insertChapter(manga3, "M3-Ch1", sourceOrder = 1, read = true)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(manga1, manga2, manga3),
                    userId = 1,
                    filter = ChapterUserTable.isRead eq false,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        assertEquals("M1-Ch1", result[manga1]?.name)
        assertEquals("M2-Ch2", result[manga2]?.name)
        assertNull(result[manga3])
    }

    @Test
    fun `firstUnread treats a missing chapter user row as unread`() {
        val mangaId = createLibraryManga("Missing User Row")
        insertChapter(mangaId, "Read chapter", sourceOrder = 1, read = true)
        insertChapter(mangaId, "Implicitly unread chapter", sourceOrder = 2, userId = null)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = 1,
                    filter = ChapterUserTable.isRead eq false or ChapterUserTable.isRead.isNull(),
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        assertEquals("Implicitly unread chapter", result[mangaId]?.name)
        assertEquals(false, result[mangaId]?.isRead)
    }

    @Test
    fun `a row belonging only to another user counts as missing and unread`() {
        val secondUserId = createUser("chapter-loader-wrong-user")
        val mangaId = createLibraryManga("Wrong User State")
        insertChapter(mangaId, "Read chapter", sourceOrder = 1, read = true)
        val otherUserChapterId = insertChapter(mangaId, "Other user's chapter", sourceOrder = 2, userId = null)
        insertChapterUser(otherUserChapterId, secondUserId, read = true)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = 1,
                    filter = ChapterUserTable.isRead eq false or ChapterUserTable.isRead.isNull(),
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        assertEquals("Other user's chapter", result[mangaId]?.name)
        assertEquals(false, result[mangaId]?.isRead)
    }

    @Test
    fun `chapter selection is isolated by user`() {
        val secondUserId = createUser("chapter-loader-isolation")
        val mangaId = createLibraryManga("User Isolation")
        val firstChapterId = insertChapter(mangaId, "Chapter 1", sourceOrder = 1, read = false)
        val secondChapterId = insertChapter(mangaId, "Chapter 2", sourceOrder = 2, read = true)
        insertChapterUser(firstChapterId, secondUserId, read = true)
        insertChapterUser(secondChapterId, secondUserId, read = false)

        val userOneResult =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = 1,
                    filter = ChapterUserTable.isRead eq false or ChapterUserTable.isRead.isNull(),
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }
        val userTwoResult =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = secondUserId,
                    filter = ChapterUserTable.isRead eq false or ChapterUserTable.isRead.isNull(),
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        assertEquals("Chapter 1", userOneResult[mangaId]?.name)
        assertEquals("Chapter 2", userTwoResult[mangaId]?.name)
    }

    @Test
    fun `returned chapter contains state for the requested user`() {
        val secondUserId = createUser("chapter-loader-state")
        val mangaId = createLibraryManga("User State")
        val chapterId =
            insertChapter(
                mangaId = mangaId,
                name = "Chapter 1",
                sourceOrder = 1,
                read = false,
                downloaded = false,
                bookmarked = false,
                lastReadAt = 10L,
            )
        insertChapterUser(
            chapterId = chapterId,
            userId = secondUserId,
            read = true,
            downloaded = true,
            bookmarked = true,
            lastReadAt = 20L,
        )

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = secondUserId,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }.getValue(mangaId)

        assertEquals(true, result.isRead)
        assertEquals(true, result.isDownloaded)
        assertEquals(true, result.isBookmarked)
        assertEquals(20L, result.lastReadAt)
    }

    @Test
    fun `multiple users do not duplicate chapters in a manga result`() {
        val secondUserId = createUser("chapter-loader-duplicates")
        val mangaId = createLibraryManga("No Cross-user Duplicates")
        val chapterId = insertChapter(mangaId, "Chapter 1", sourceOrder = 1)
        insertChapterUser(chapterId, secondUserId, read = true)

        val result =
            transaction {
                firstChapterPerManga(
                    mangaIds = listOf(mangaId),
                    userId = 1,
                    orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                )
            }

        assertEquals(1, result.size)
        assertEquals("Chapter 1", result[mangaId]?.name)
    }

    @Test
    fun `duplicates - finds the manga with two chapters of the same number`() {
        val duplicated = createLibraryManga("Duplicated")
        insertChapter(duplicated, "Chapter 1", 1, chapterNumber = 1f)
        insertChapter(duplicated, "Chapter 2", 2, chapterNumber = 2f)
        insertChapter(duplicated, "Chapter 2 (other scanlator)", 3, chapterNumber = 2f)
        val unique = createLibraryManga("Unique")
        insertChapter(unique, "Chapter 1", 1, chapterNumber = 1f)
        insertChapter(unique, "Chapter 1.5", 2, chapterNumber = 1.5f)
        val unnumbered = createLibraryManga("Unnumbered")
        insertChapter(unnumbered, "Extra", 1, chapterNumber = -1f)
        insertChapter(unnumbered, "Extra 2", 2, chapterNumber = -1f)
        val empty = createLibraryManga("Empty")

        val result = loadHasDuplicateChapters(listOf(duplicated, unique, unnumbered, empty))

        assertEquals(listOf(true, false, false, false), result)
    }

    @Test
    fun `duplicates - only looks at the requested manga`() {
        val requested = createLibraryManga("Requested")
        insertChapter(requested, "Chapter 1", 1, chapterNumber = 1f)
        val other = createLibraryManga("Other")
        insertChapter(other, "Chapter 1", 1, chapterNumber = 1f)
        insertChapter(other, "Chapter 1 again", 2, chapterNumber = 1f)

        assertEquals(listOf(false), loadHasDuplicateChapters(listOf(requested)))
    }

    private fun loadHasDuplicateChapters(mangaIds: List<Int>): List<Boolean> {
        val dataLoader = HasDuplicateChaptersForMangaDataLoader().getDataLoader(emptyMap<Any, Any>().toGraphQLContext())
        val values = dataLoader.loadMany(mangaIds)
        dataLoader.dispatch()
        return values.join()
    }

    // -- Chapter stats: counts, last read time and their reuse --

    @Test
    fun `stats - count the chapters and take the user's last read time`() {
        val secondUserId = createUser("chapter-stats-user")
        val read = createLibraryManga("Read")
        insertChapter(read, "Ch 1", 1, read = true, lastReadAt = 100L)
        val chapter2 = insertChapter(read, "Ch 2", 2, lastReadAt = 300L)
        insertChapter(read, "Ch 3", 3, userId = null)
        insertChapterUser(chapter2, secondUserId, lastReadAt = 900L)
        val neverRead = createLibraryManga("Never read")
        insertChapter(neverRead, "Ch 1", 1, userId = null)
        val empty = createLibraryManga("Empty")

        val stats = loadChapterStats(listOf(read, neverRead, empty))

        assertEquals(listOf(3, 1, 0), stats.map { it.chapterCount })
        assertEquals(listOf(2, 1, 0), stats.map { it.unreadCount })
        assertEquals(listOf(300L, null, null), stats.map { it.lastReadAt })
    }

    @Test
    fun `count - reuses the stats this request already asked for`() {
        val withStats = createLibraryManga("With stats")
        insertChapter(withStats, "Ch 1", 1)
        val withoutStats = createLibraryManga("Without stats")
        insertChapter(withoutStats, "Ch 1", 1)
        insertChapter(withoutStats, "Ch 2", 2)
        // Stats that don't match the rows tell which source the count came from
        val context = contextWithStats { MangaChapterStats.NONE.copy(chapterCount = 42) }
        val statsLoader = context.statsLoader()
        val countLoader = ChapterCountForMangaDataLoader().getDataLoader(context)

        statsLoader.load(withStats)
        val counts = countLoader.loadMany(listOf(withStats, withoutStats))
        countLoader.dispatch()

        assertEquals(listOf(42, 2), counts.join())
    }

    @Test
    fun `lastRead - looks up the chapter read at the stats' last read time`() {
        val mangaId = createLibraryManga("Looked up")
        insertChapter(mangaId, "Ch 1", 1, lastReadAt = 100L)
        insertChapter(mangaId, "Ch 2", 2, lastReadAt = 300L)
        // An older time than the rows hold: only the lookup would pick Ch 1
        val context = contextWithStats { MangaChapterStats.NONE.copy(lastReadAt = 100L) }
        val lastReadLoader = LastReadChapterForMangaDataLoader().getDataLoader(context)

        val chapter = lastReadLoader.load(mangaId)
        lastReadLoader.dispatch()

        assertEquals("Ch 1", chapter.join()?.name)
    }

    @Test
    fun `lastRead - the real stats give the same chapter as the ranking`() {
        val mangaId = createLibraryManga("Real stats")
        insertChapter(mangaId, "Ch 1", 1, lastReadAt = 100L)
        insertChapter(mangaId, "Ch 2", 2, lastReadAt = 300L)
        insertChapter(mangaId, "Ch 3", 3, lastReadAt = 200L)
        val context = contextWith(CHAPTER_STATS to ChapterFlagCountForMangaDataLoader().getDataLoader(adminContext()))
        val lastReadLoader = LastReadChapterForMangaDataLoader().getDataLoader(context)

        val chapter = lastReadLoader.load(mangaId)
        lastReadLoader.dispatch()

        assertEquals("Ch 2", chapter.join()?.name)
    }

    @Test
    fun `lastReadChapterPerManga - matches the ranking`() {
        val secondUserId = createUser("last-read-lookup")
        // The latest time, a tie on it broken by the highest source order
        val tie = createLibraryManga("Tie")
        insertChapter(tie, "Ch 1", 1, lastReadAt = 100L)
        insertChapter(tie, "Ch 2", 2, lastReadAt = 300L)
        insertChapter(tie, "Ch 3", 3, lastReadAt = 300L)
        insertChapter(tie, "Ch 4", 4, lastReadAt = 200L)
        // Another manga read at the same time as Tie's older chapter
        val sameTime = createLibraryManga("Same time")
        insertChapter(sameTime, "Ch 1", 1, lastReadAt = 300L)
        insertChapter(sameTime, "Ch 2", 2, lastReadAt = 100L)
        // Rows never read, and no row at all: no time to look up
        val zero = createLibraryManga("Zero")
        insertChapter(zero, "Ch 1", 1)
        insertChapter(zero, "Ch 2", 2)
        insertChapter(zero, "Ch 3", 3, userId = null)
        val noRow = createLibraryManga("No row")
        insertChapter(noRow, "Ch 1", 1, userId = null)
        insertChapter(noRow, "Ch 2", 2, userId = null)
        // Only another user read it
        val otherUser = createLibraryManga("Other user")
        val otherUsersChapter = insertChapter(otherUser, "Ch 1", 1, userId = null)
        insertChapter(otherUser, "Ch 2", 2, userId = null)
        insertChapterUser(otherUsersChapter, secondUserId, lastReadAt = 500L)
        val mangaIds = listOf(tie, sameTime, zero, noRow, otherUser)

        val lastReadAt = loadChapterStats(mangaIds).map { it.lastReadAt }
        val times = mangaIds.zip(lastReadAt).toMap()
        // Without a row of the user: taken in chapter order, without the ranking
        assertEquals(listOf(noRow, otherUser), mangaIds.filter { times[it] == null })
        val (lookedUp, ranked) =
            transaction {
                lastReadChapterPerManga(mangaIds, 1, times) to
                    firstChapterPerManga(mangaIds, 1, lastReadOrder)
            }
        // One lookup a statement: each statement holds a single lookup, no UNION
        val oneByOne = transaction { lastReadChapterPerManga(mangaIds, 1, times, lookupsPerStatement = 1) }

        assertEquals(ranked.mapValues { it.value.id }, lookedUp.mapValues { it.value.id })
        assertEquals(lookedUp.mapValues { it.value.id }, oneByOne.mapValues { it.value.id })
        assertEquals(
            listOf("Ch 3", "Ch 1", "Ch 2", "Ch 2", "Ch 2"),
            mangaIds.map { lookedUp[it]?.name },
        )
    }

    @Test
    fun `lastReadChapterPerManga - ranks the mangas without a usable time`() {
        val mangaId = createLibraryManga("Stale")
        insertChapter(mangaId, "Ch 1", 1, lastReadAt = 100L)
        insertChapter(mangaId, "Ch 2", 2, lastReadAt = 300L)

        val result =
            transaction {
                // Missing, and a time no chapter holds anymore (deleted since)
                lastReadChapterPerManga(listOf(mangaId), 1, emptyMap()) to
                    lastReadChapterPerManga(listOf(mangaId), 1, mapOf(mangaId to 999L))
            }

        assertEquals("Ch 2", result.first[mangaId]?.name)
        assertEquals("Ch 2", result.second[mangaId]?.name)
    }

    private val lastReadOrder =
        listOf(
            ChapterUserTable.lastReadAt to SortOrder.DESC_NULLS_LAST,
            ChapterTable.sourceOrder to SortOrder.DESC,
        )

    private fun adminContext(): GraphQLContext = mapOf(JavalinSetup.Attribute.TachideskUser to UserType.Admin(1)).toGraphQLContext()

    private fun contextWith(vararg loaders: Pair<String, DataLoader<*, *>>): GraphQLContext {
        val registry = DataLoaderRegistry()
        loaders.forEach { (name, loader) -> registry.register(name, loader) }
        return adminContext().put(DataLoaderRegistry::class, registry)
    }

    private fun contextWithStats(stats: (mangaId: Int) -> MangaChapterStats): GraphQLContext =
        contextWith(
            CHAPTER_STATS to
                DataLoaderFactory.newDataLoader<Int, MangaChapterStats> { ids ->
                    CompletableFuture.completedFuture(ids.map(stats))
                },
        )

    private fun GraphQLContext.statsLoader(): DataLoader<Int, MangaChapterStats> =
        get<DataLoaderRegistry>(DataLoaderRegistry::class)!!.getDataLoader(CHAPTER_STATS)!!

    private fun loadChapterStats(mangaIds: List<Int>): List<MangaChapterStats> {
        val dataLoader = ChapterFlagCountForMangaDataLoader().getDataLoader(adminContext())
        val values = dataLoader.loadMany(mangaIds)
        dataLoader.dispatch()
        return values.join()
    }

    @Test
    fun `stays fast on H2 with many chapters`() {
        val mangaIds = (1..SCALE_MANGAS).map { createLibraryManga("Scale $it") }
        transaction {
            mangaIds.forEach { mangaId ->
                ChapterTable.batchInsert(1..SCALE_CHAPTERS_PER_MANGA) { sourceOrder ->
                    this[ChapterTable.url] = "ch-$mangaId-$sourceOrder"
                    this[ChapterTable.name] = "Chapter $sourceOrder"
                    this[ChapterTable.sourceOrder] = sourceOrder
                    this[ChapterTable.manga] = mangaId
                    this[ChapterTable.memo] = JsonObject.EMPTY
                }
            }
        }

        // With the chapters leading the FROM, H2 re-scans the ranking for every chapter
        val result =
            assertTimeout<Map<Int, ChapterType>>(Duration.ofSeconds(2)) {
                transaction {
                    firstChapterPerManga(
                        mangaIds = mangaIds,
                        userId = 1,
                        orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                    )
                }
            }

        assertEquals(mangaIds.toSet(), result.keys)
        assertEquals("Chapter 1", result.getValue(mangaIds.first()).name)
    }

    private companion object {
        const val CHAPTER_STATS = "ChapterFlagCountForMangaDataLoader"
        const val SCALE_MANGAS = 40
        const val SCALE_CHAPTERS_PER_MANGA = 50
    }
}
