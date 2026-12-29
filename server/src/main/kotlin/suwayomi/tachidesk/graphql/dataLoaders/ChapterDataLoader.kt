/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

package suwayomi.tachidesk.graphql.dataLoaders

import com.expediagroup.graphql.dataloader.KotlinDataLoader
import graphql.GraphQLContext
import kotlinx.coroutines.future.await
import org.dataloader.DataLoader
import org.dataloader.DataLoaderFactory
import org.dataloader.DataLoaderRegistry
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Slf4jSqlDebugLogger
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.countDistinct
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.SizedIterable
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.unionAll
import suwayomi.tachidesk.graphql.server.getAttribute
import suwayomi.tachidesk.graphql.server.primitives.firstRowPerPartition
import suwayomi.tachidesk.graphql.server.primitives.inIds
import suwayomi.tachidesk.graphql.types.ChapterNodeList
import suwayomi.tachidesk.graphql.types.ChapterNodeList.Companion.toNodeList
import suwayomi.tachidesk.graphql.types.ChapterType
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
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chapters =
                        ChapterTable
                            .getWithUserData(userId)
                            .selectAll()
                            .where { ChapterTable.id inIds ids }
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
                // The chapter stats count the chapters as well: reuse those this request already asked for. Only
                // reuse, as they read every chapter's user row, which a plain count doesn't need
                val statsLoader = graphQLContext.chapterStatsLoader()
                val pendingStats =
                    statsLoader
                        ?.let { loader -> ids.mapNotNull { id -> loader.getIfPresent(id).orElse(null)?.let { id to it } } }
                        .orEmpty()
                        .toMap()
                if (pendingStats.isNotEmpty()) statsLoader?.dispatch()

                val toCount = ids.filterNot { it in pendingStats }
                val countByMangaId =
                    if (toCount.isEmpty()) {
                        emptyMap()
                    } else {
                        transaction {
                            addLogger(Slf4jSqlDebugLogger)
                            val count = ChapterTable.id.count()
                            ChapterTable
                                .select(ChapterTable.manga, count)
                                .where { ChapterTable.manga inIds toCount }
                                .groupBy(ChapterTable.manga)
                                .associate { it[ChapterTable.manga].value to it[count].toInt() }
                        }
                    }
                val countFromStats = pendingStats.mapValues { (_, stats) -> stats.await().chapterCount }
                ids.map { countFromStats[it] ?: countByMangaId[it] ?: 0 }
            }
        }
}

data class MangaChapterStats(
    val chapterCount: Int,
    val unreadCount: Int,
    val downloadCount: Int,
    val bookmarkCount: Int,
    /** The user's latest [ChapterUserTable.lastReadAt], null when they have no row for any chapter of the manga */
    val lastReadAt: Long?,
) {
    companion object {
        val NONE = MangaChapterStats(chapterCount = 0, unreadCount = 0, downloadCount = 0, bookmarkCount = 0, lastReadAt = null)
    }
}

private const val CHAPTER_STATS_LOADER = "ChapterFlagCountForMangaDataLoader"

// graphql-kotlin keeps the request's registry in its context, so a loader can reuse another one's batch
private fun GraphQLContext.chapterStatsLoader(): DataLoader<Int, MangaChapterStats>? =
    get<DataLoaderRegistry>(DataLoaderRegistry::class)?.getDataLoader(CHAPTER_STATS_LOADER)

/**
 * The chapter stats of each manga in one pass over its chapters and the user's rows for them: counting the chapters
 * and taking the last read time there costs nothing more, and spares [ChapterCountForMangaDataLoader] and
 * [LastReadChapterForMangaDataLoader] a pass of their own over the same rows.
 */
class ChapterFlagCountForMangaDataLoader : KotlinDataLoader<Int, MangaChapterStats> {
    override val dataLoaderName = CHAPTER_STATS_LOADER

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

                    val chapterCount = ChapterTable.id.count()
                    val lastReadAt = ChapterUserTable.lastReadAt.max()

                    val statsByMangaId =
                        ChapterTable
                            .getWithUserData(userId)
                            .select(
                                ChapterTable.manga,
                                chapterCount,
                                unreadCount,
                                downloadCount,
                                bookmarkCount,
                                lastReadAt,
                            ).where {
                                ChapterTable.manga inIds ids
                            }.groupBy(ChapterTable.manga)
                            .associate {
                                val mangaId = it[ChapterTable.manga].value

                                mangaId to
                                    MangaChapterStats(
                                        chapterCount = it[chapterCount].toInt(),
                                        unreadCount = it[unreadCount] ?: 0,
                                        downloadCount = it[downloadCount] ?: 0,
                                        bookmarkCount = it[bookmarkCount] ?: 0,
                                        lastReadAt = it[lastReadAt],
                                    )
                            }

                    ids.map { statsByMangaId[it] ?: MangaChapterStats.NONE }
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
                // Usually already asked for by the counts of the same request, the stats give the time to look up
                val lastReadAtByMangaId =
                    graphQLContext.chapterStatsLoader()?.let { loader ->
                        val pending = loader.loadMany(ids)
                        loader.dispatch()
                        ids.zip(pending.await()).associate { (id, stats) -> id to stats.lastReadAt }
                    }
                transaction {
                    addLogger(Slf4jSqlDebugLogger)
                    val chaptersByMangaId = lastReadChapterPerManga(ids, userId, lastReadAtByMangaId.orEmpty())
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

/**
 * The chapter with the latest [ChapterUserTable.lastReadAt] of each manga, ties going to the highest source order then
 * the lowest id. Given that time in [lastReadAtByMangaId], the user's index on it finds the chapters read then instead
 * of ranking every chapter; mangas without any row of the user take their highest source order, mangas never read
 * or missing from it are ranked as before.
 */
internal fun lastReadChapterPerManga(
    mangaIds: List<Int>,
    userId: Int,
    lastReadAtByMangaId: Map<Int, Long?>,
    lookupsPerStatement: Int = LAST_READ_LOOKUPS_PER_STATEMENT,
): Map<Int, ChapterType> {
    // 0 is the default of a row never read: too common to look up, and ranked after real times anyway
    val readAt = mangaIds.mapNotNull { id -> lastReadAtByMangaId[id]?.takeIf { it > 0 }?.let { id to it } }.toMap()
    // One lookup per manga, joined by UNION ALL: H2 uses an IN list only on an index's first column, so a single
    // LAST_READ_AT IN (...) would scan every chapter the user ever read, out of the library too.
    val lastReadIds =
        readAt.entries
            .chunked(lookupsPerStatement)
            .flatMap { chunk ->
                chunk
                    .map { (mangaId, lastReadAt) ->
                        ChapterUserTable
                            .innerJoin(ChapterTable, { ChapterUserTable.chapter }, { ChapterTable.id })
                            .select(ChapterTable.id, ChapterTable.manga, ChapterTable.sourceOrder)
                            .where {
                                (ChapterUserTable.user eq userId) and
                                    (ChapterUserTable.lastReadAt eq lastReadAt) and
                                    (ChapterTable.manga eq mangaId)
                            }
                    }.let(::unionAllOf)
            }.groupBy { it[ChapterTable.manga].value }
            .map { (_, rows) ->
                rows
                    .minWith(
                        compareByDescending<ResultRow> { it[ChapterTable.sourceOrder] }.thenBy { it[ChapterTable.id].value },
                    )[ChapterTable.id]
                    .value
            }
    val lastRead =
        if (lastReadIds.isEmpty()) {
            emptyMap()
        } else {
            ChapterTable
                .getWithUserData(userId)
                .selectAll()
                .where { ChapterTable.id inIds lastReadIds }
                .associate { it[ChapterTable.manga].value to ChapterType(it) }
        }
    // Without any row of the user every LAST_READ_AT of the ranking is NULL: it comes down to the chapter order, which
    // the chapter index gives without joining the user's rows
    val (untouched, unresolved) =
        mangaIds
            .filterNot { it in lastRead }
            .partition { lastReadAtByMangaId.containsKey(it) && lastReadAtByMangaId[it] == null }
    return lastRead +
        firstChapterPerManga(untouched, userId, listOf(ChapterTable.sourceOrder to SortOrder.DESC), rankOnUserData = false) +
        firstChapterPerManga(unresolved, userId, LAST_READ_ORDER)
}

private fun unionAllOf(queries: List<Query>): SizedIterable<ResultRow> =
    if (queries.size == 1) {
        queries.single()
    } else {
        queries.drop(2).fold(queries[0].unionAll(queries[1])) { union, query -> union.unionAll(query) }
    }

// Keeps each statement's bind parameters (3 a lookup) far below PostgreSQL's limit of 65535 for large libraries
private const val LAST_READ_LOOKUPS_PER_STATEMENT = 500

private val LAST_READ_ORDER =
    listOf(
        ChapterUserTable.lastReadAt to SortOrder.DESC_NULLS_LAST,
        ChapterTable.sourceOrder to SortOrder.DESC,
    )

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
