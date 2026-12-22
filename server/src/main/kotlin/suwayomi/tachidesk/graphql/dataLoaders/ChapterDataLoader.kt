/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

package suwayomi.tachidesk.graphql.dataLoaders

import com.expediagroup.graphql.dataloader.KotlinDataLoader
import graphql.GraphQLContext
import org.dataloader.DataLoader
import org.dataloader.DataLoaderFactory
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.Slf4jSqlDebugLogger
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.countDistinct
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.server.getAttribute
import suwayomi.tachidesk.graphql.server.primitives.firstRowPerPartition
import suwayomi.tachidesk.graphql.server.primitives.inIds
import suwayomi.tachidesk.graphql.types.ChapterNodeList
import suwayomi.tachidesk.graphql.types.ChapterNodeList.Companion.toNodeList
import suwayomi.tachidesk.graphql.types.ChapterType
import suwayomi.tachidesk.manga.impl.extension.ExtensionVisibility
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.server.JavalinSetup
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.user.requireUser

class ChapterDataLoader : KotlinDataLoader<Int, ChapterType> {
    override val dataLoaderName = "ChapterDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, ChapterType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(JavalinSetup.Attribute.TachideskUser).requireUser()
                val visibleOp = ExtensionVisibility.chapterOp(userId)
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chapters =
                        ChapterTable
                            .getWithUserData(userId)
                            .selectAll()
                            .where { (ChapterTable.id inIds ids) and visibleOp }
                            .map { ChapterType(it) }
                            .associateBy { it.id }
                    ids.map { chapters[it] }
                }
            }
        }
}

class ChaptersForMangaDataLoader : KotlinDataLoader<Int, ChapterNodeList> {
    override val dataLoaderName = "ChaptersForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, ChapterNodeList> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(JavalinSetup.Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chaptersByMangaId =
                        ChapterTable
                            .getWithUserData(userId)
                            .selectAll()
                            .where { ChapterTable.manga inIds ids }
                            .map { ChapterType(it) }
                            .groupBy { it.mangaId }
                    ids.map { (chaptersByMangaId[it] ?: emptyList()).toNodeList() }
                }
            }
        }
}

class ChapterCountForMangaDataLoader : KotlinDataLoader<Int, Int> {
    override val dataLoaderName = "ChapterCountForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, Int> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val count = ChapterTable.id.count()
                    val countByMangaId =
                        ChapterTable
                            .select(ChapterTable.manga, count)
                            .where { ChapterTable.manga inIds ids }
                            .groupBy(ChapterTable.manga)
                            .associate { it[ChapterTable.manga].value to it[count].toInt() }
                    ids.map { countByMangaId[it] ?: 0 }
                }
            }
        }
}

data class MangaChapterStats(
    val unreadCount: Int,
    val downloadCount: Int,
    val bookmarkCount: Int,
)

class ChapterFlagCountForMangaDataLoader : KotlinDataLoader<Int, MangaChapterStats> {
    override val dataLoaderName = "ChapterFlagCountForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, MangaChapterStats> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(JavalinSetup.Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)

                    val unreadCount =
                        Case()
                            .When(ChapterUserTable.isRead eq false or (ChapterUserTable.isRead.isNull()), intLiteral(1))
                            .Else(intLiteral(0))
                            .sum()

                    val downloadCount =
                        Case()
                            .When(ChapterUserTable.isDownloaded eq true, intLiteral(1))
                            .Else(intLiteral(0))
                            .sum()

                    val bookmarkCount =
                        Case()
                            .When(ChapterUserTable.isBookmarked eq true, intLiteral(1))
                            .Else(intLiteral(0))
                            .sum()

                    val statsByMangaId =
                        ChapterTable
                            .getWithUserData(userId)
                            .select(
                                ChapterTable.manga,
                                unreadCount,
                                downloadCount,
                                bookmarkCount,
                            ).where {
                                ChapterTable.manga inIds ids
                            }.groupBy(ChapterTable.manga)
                            .associate {
                                val mangaId = it[ChapterTable.manga].value

                                mangaId to
                                    MangaChapterStats(
                                        unreadCount = it[unreadCount] ?: 0,
                                        downloadCount = it[downloadCount] ?: 0,
                                        bookmarkCount = it[bookmarkCount] ?: 0,
                                    )
                            }

                    ids.map {
                        statsByMangaId[it] ?: MangaChapterStats(
                            unreadCount = 0,
                            downloadCount = 0,
                            bookmarkCount = 0,
                        )
                    }
                }
            }
        }
}

class HasDuplicateChaptersForMangaDataLoader : KotlinDataLoader<Int, Boolean> {
    override val dataLoaderName = "HasDuplicateChaptersForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, Boolean> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    // One group per manga instead of one per (manga, chapter number): no index covers that pair,
                    // and on H2 grouping a library's chapters by it cost about 3x as much
                    val chapterCount = ChapterTable.id.count()
                    val distinctNumberCount = ChapterTable.chapter_number.countDistinct()
                    val mangaIdsWithDuplicates =
                        ChapterTable
                            .select(ChapterTable.manga)
                            .where { (ChapterTable.manga inIds ids) and (ChapterTable.chapter_number greaterEq 0f) }
                            .groupBy(ChapterTable.manga)
                            .having { chapterCount greater distinctNumberCount }
                            .mapTo(mutableSetOf()) { it[ChapterTable.manga].value }
                    ids.map { it in mangaIdsWithDuplicates }
                }
            }
        }
}

class LastReadChapterForMangaDataLoader : KotlinDataLoader<Int, ChapterType> {
    override val dataLoaderName = "LastReadChapterForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, ChapterType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(JavalinSetup.Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chaptersByMangaId =
                        firstChapterPerManga(
                            mangaIds = ids,
                            userId = userId,
                            orderBy =
                                listOf(
                                    ChapterUserTable.lastReadAt to SortOrder.DESC_NULLS_LAST,
                                    ChapterTable.sourceOrder to SortOrder.DESC,
                                ),
                        )
                    ids.map { chaptersByMangaId[it] }
                }
            }
        }
}

class LatestReadChapterForMangaDataLoader : KotlinDataLoader<Int, ChapterType> {
    override val dataLoaderName = "LatestReadChapterForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, ChapterType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(JavalinSetup.Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chaptersByMangaId =
                        firstChapterPerManga(
                            mangaIds = ids,
                            userId = userId,
                            filter = ChapterUserTable.isRead eq true,
                            orderBy = listOf(ChapterTable.sourceOrder to SortOrder.DESC),
                        )
                    ids.map { chaptersByMangaId[it] }
                }
            }
        }
}

class LatestFetchedChapterForMangaDataLoader : KotlinDataLoader<Int, ChapterType> {
    override val dataLoaderName = "LatestFetchedChapterForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, ChapterType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(JavalinSetup.Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chaptersByMangaId =
                        firstChapterPerManga(
                            mangaIds = ids,
                            userId = userId,
                            orderBy = listOf(ChapterTable.fetchedAt to SortOrder.DESC, ChapterTable.sourceOrder to SortOrder.DESC),
                            rankOnUserData = false,
                        )
                    ids.map { chaptersByMangaId[it] }
                }
            }
        }
}

class LatestUploadedChapterForMangaDataLoader : KotlinDataLoader<Int, ChapterType> {
    override val dataLoaderName = "LatestUploadedChapterForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, ChapterType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(JavalinSetup.Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chaptersByMangaId =
                        firstChapterPerManga(
                            mangaIds = ids,
                            userId = userId,
                            orderBy = listOf(ChapterTable.date_upload to SortOrder.DESC, ChapterTable.sourceOrder to SortOrder.DESC),
                            rankOnUserData = false,
                        )
                    ids.map { chaptersByMangaId[it] }
                }
            }
        }
}

class FirstUnreadChapterForMangaDataLoader : KotlinDataLoader<Int, ChapterType> {
    override val dataLoaderName = "FirstUnreadChapterForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, ChapterType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(JavalinSetup.Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chaptersByMangaId =
                        firstChapterPerManga(
                            mangaIds = ids,
                            userId = userId,
                            filter = ChapterUserTable.isRead eq false or ChapterUserTable.isRead.isNull(),
                            orderBy = listOf(ChapterTable.sourceOrder to SortOrder.ASC),
                        )
                    ids.map { chaptersByMangaId[it] }
                }
            }
        }
}

class HighestNumberedChapterForMangaDataLoader : KotlinDataLoader<Int, ChapterType> {
    override val dataLoaderName = "HighestNumberedChapterForMangaDataLoader"

    override fun getDataLoader(graphQLContext: GraphQLContext): DataLoader<Int, ChapterType> =
        DataLoaderFactory.newDataLoader { ids ->
            future {
                val userId = graphQLContext.getAttribute(JavalinSetup.Attribute.TachideskUser).requireUser()
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chaptersByMangaId =
                        firstChapterPerManga(
                            mangaIds = ids,
                            userId = userId,
                            filter = ChapterTable.chapter_number greater 0f,
                            orderBy =
                                listOf(
                                    ChapterTable.chapter_number to SortOrder.DESC_NULLS_LAST,
                                    ChapterTable.sourceOrder to SortOrder.DESC,
                                ),
                            rankOnUserData = false,
                        )
                    ids.map { chaptersByMangaId[it] }
                }
            }
        }
}

// Set rankOnUserData to false when orderBy and filter only read ChapterTable, so the chapter index is read in order
internal fun firstChapterPerManga(
    mangaIds: List<Int>,
    userId: Int,
    orderBy: List<Pair<Expression<*>, SortOrder>>,
    filter: Op<Boolean>? = null,
    rankOnUserData: Boolean = true,
): Map<Int, ChapterType> {
    if (mangaIds.isEmpty()) return emptyMap()

    val chaptersWithUserData = ChapterTable.getWithUserData(userId)
    return chaptersWithUserData
        .firstRowPerPartition(
            keys = MangaTable.select(MangaTable.id).where { MangaTable.id inIds mangaIds },
            partitionBy = ChapterTable.manga,
            idColumn = ChapterTable.id,
            orderBy = orderBy,
            where = filter,
            rankedOn = if (rankOnUserData) chaptersWithUserData else ChapterTable,
        ).associate { it[ChapterTable.manga].value to ChapterType(it) }
}
