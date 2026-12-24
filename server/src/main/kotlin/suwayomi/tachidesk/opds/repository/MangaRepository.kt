package suwayomi.tachidesk.opds.repository

import eu.kanade.tachiyomi.source.model.MangasPage
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Count
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.MangaList.insertOrUpdate
import suwayomi.tachidesk.manga.impl.Source
import suwayomi.tachidesk.manga.impl.util.source.GetSource
import suwayomi.tachidesk.manga.impl.util.source.StubSource
import suwayomi.tachidesk.manga.model.dataclass.ContentWarning
import suwayomi.tachidesk.manga.model.dataclass.toGenreList
import suwayomi.tachidesk.manga.model.table.CategoryMangaTable
import suwayomi.tachidesk.manga.model.table.CategoryTable
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.MangaStatus
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.manga.model.table.isVisibleToUser
import suwayomi.tachidesk.opds.dto.OpdsLibraryFeedResult
import suwayomi.tachidesk.opds.dto.OpdsMangaAcqEntry
import suwayomi.tachidesk.opds.dto.OpdsMangaDetails
import suwayomi.tachidesk.opds.dto.OpdsMangaFilter
import suwayomi.tachidesk.opds.dto.OpdsSearchCriteria
import suwayomi.tachidesk.opds.dto.PrimaryFilterType
import suwayomi.tachidesk.opds.util.OpdsStringUtil.formatSourceName
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.value
import suwayomi.tachidesk.server.user.ForbiddenException

/**
 * Applies dynamic filters based on the current user configuration and cross-filters.
 * Allows excluding a specific field to calculate mutual exclusion facet counts efficiently.
 *
 * @param criteria The filtering criteria.
 * @param excludeField The field to exclude from filtering.
 */
fun Query.applyOpdsMangaFilter(
    userId: Int,
    criteria: OpdsMangaFilter,
    excludeField: String? = null,
) {
    if (excludeField != "source_id") {
        criteria.sourceId?.let { andWhere { MangaTable.sourceReference eq it } }
    }
    if (excludeField != "category_id") {
        criteria.categoryId?.let { andWhere { CategoryMangaTable.category eq it } }
    }
    if (excludeField != "status_id") {
        criteria.statusId?.let { andWhere { MangaTable.status eq it } }
    }
    if (excludeField != "lang_code") {
        criteria.langCode?.let { andWhere { SourceTable.lang eq it } }
    }
    if (excludeField != "genre") {
        criteria.genre?.let { genre ->
            val genreTrimmed = genre.trim()
            andWhere {
                (MangaTable.genre like "%, $genreTrimmed, %") or
                    (MangaTable.genre like "$genreTrimmed, %") or
                    (MangaTable.genre like "%, $genreTrimmed") or
                    (MangaTable.genre eq genreTrimmed)
            }
        }
    }
    if (excludeField != "filter") {
        criteria.filter?.let { filterVal ->
            when (filterVal) {
                "unread" -> {
                    andWhere {
                        MangaTable.id inSubQuery
                            ChapterTable.getWithUserData(userId).select(ChapterTable.manga).where {
                                ChapterUserTable.isRead eq false or (ChapterUserTable.isRead.isNull())
                            }
                    }
                }

                "downloaded" -> {
                    andWhere {
                        MangaTable.id inSubQuery
                            ChapterTable.getWithUserData(userId).select(ChapterTable.manga).where { ChapterUserTable.isDownloaded eq true }
                    }
                }

                "ongoing" -> {
                    andWhere { MangaTable.status eq MangaStatus.ONGOING.value }
                }

                "completed" -> {
                    andWhere { MangaTable.status eq MangaStatus.COMPLETED.value }
                }
            }
        }
    }
}

/**
 * Repository for fetching manga data tailored for OPDS feeds.
 */
object MangaRepository {
    private fun opdsItemsPerPage(userId: Int): Int = userConfig.opdsItemsPerPage.value(userId)

    private val chapterAggregateSorts = setOf("last_read_desc", "latest_chapter_desc", "unread_desc")

    /**
     * Maps a database [ResultRow] to an [OpdsMangaAcqEntry] data transfer object.
     * @return The mapped [OpdsMangaAcqEntry].
     */
    private fun ResultRow.toOpdsMangaAcqEntry(): OpdsMangaAcqEntry =
        OpdsMangaAcqEntry(
            id = this[MangaTable.id].value,
            title = this[MangaTable.title],
            author = this[MangaTable.author],
            genres = this[MangaTable.genre].toGenreList(),
            description = this[MangaTable.description],
            thumbnailUrl = this[MangaTable.thumbnail_url],
            sourceLang = this[SourceTable.lang],
            status = this[MangaTable.status],
            sourceName = formatSourceName(this[SourceTable.name], this[SourceTable.lang]),
            lastFetchedAt = this[MangaTable.lastFetchedAt],
            url = this[MangaTable.realUrl],
        )

    /**
     * Centralized function to retrieve paginated, sorted, and filtered manga from the library.
     * @param criteria Additional filtering criteria for categories, sources, etc.
     * @param pageNum The page number for pagination.
     * @param sort The sorting parameter.
     * @param filter The filtering parameter.
     * @return An [OpdsLibraryFeedResult] containing the list of manga, total count, and the specific filter name.
     */
    fun getLibraryManga(
        userId: Int,
        criteria: OpdsMangaFilter,
        pageNum: Int,
        sort: String?,
        filter: String?,
        canViewPrivate: Boolean = false,
    ): OpdsLibraryFeedResult =
        transaction {
            // Base query with necessary joins for filtering
            var baseJoin =
                MangaTable
                    .getWithUserData(userId)
                    .innerJoin(
                        SourceTable,
                        { MangaTable.sourceReference },
                        { SourceTable.id },
                    )

            if (criteria.categoryId != null) {
                baseJoin =
                    baseJoin.leftJoin(
                        CategoryMangaTable,
                        { MangaTable.id },
                        { CategoryMangaTable.manga },
                        additionalConstraint = {
                            CategoryMangaTable.user eq userId
                        },
                    )
            }

            // The chapter join yields a row per chapter that must be grouped,
            // so it is only added for sorts aggregating over chapters
            val sortByChapters = sort in chapterAggregateSorts
            val query =
                (
                    if (sortByChapters) {
                        baseJoin.leftJoin(
                            ChapterTable.getWithUserData(userId),
                            { MangaTable.id },
                            { ChapterTable.manga },
                        )
                    } else {
                        baseJoin
                    }
                ).select(MangaTable.columns + MangaUserTable.columns + SourceTable.lang + SourceTable.name)
                    .where { MangaUserTable.inLibrary eq true }

            query.applyOpdsMangaFilter(userId, criteria)
            applyMangaLibrarySort(query, sort)

            if (sortByChapters) {
                // PostgreSQL derives the selected columns from their table keys
                query.groupBy(MangaTable.id, MangaUserTable.id, SourceTable.lang, SourceTable.name)
            }

            // Efficiently get the name of the primary filter item
            val specificFilterName =
                when (criteria.primaryFilter) {
                    PrimaryFilterType.SOURCE -> {
                        criteria.sourceId?.takeIf { Source.isVisible(userId, canViewPrivate, it) }?.let {
                            SourceTable
                                .select(SourceTable.name, SourceTable.lang)
                                .where { SourceTable.id eq it }
                                .firstOrNull()
                                ?.let { formatSourceName(it[SourceTable.name], it[SourceTable.lang]) }
                        }
                    }

                    PrimaryFilterType.CATEGORY -> {
                        criteria.categoryId?.let {
                            CategoryTable
                                .select(CategoryTable.name)
                                .where { CategoryTable.id eq it }
                                .firstOrNull()
                                ?.get(CategoryTable.name)
                        }
                    }

                    PrimaryFilterType.GENRE -> {
                        criteria.genre
                    }

                    // Controller will map this to a localized string
                    PrimaryFilterType.STATUS -> {
                        criteria.statusId.toString()
                    }

                    // Controller will map this to a display name
                    PrimaryFilterType.LANGUAGE -> {
                        criteria.langCode
                    }

                    else -> {
                        null
                    }
                }

            // Counting the page query would wrap its joins, grouping and
            // ordering in a subquery, while the base join has a row per manga
            val totalCount =
                baseJoin
                    .select(MangaTable.id)
                    .where { MangaUserTable.inLibrary eq true }
                    .apply { applyOpdsMangaFilter(userId, criteria) }
                    .count()
            val itemsPerPage = opdsItemsPerPage(userId)
            val mangas =
                query
                    .limit(itemsPerPage)
                    .offset(((pageNum - 1) * itemsPerPage).toLong())
                    .map { it.toOpdsMangaAcqEntry() }

            OpdsLibraryFeedResult(mangas, totalCount, specificFilterName)
        }

    /**
     * Fetches a paginated list of manga from a specific source (for exploration).
     * @param sourceId The ID of the source.
     * @param pageNum The page number for pagination.
     * @param sort The sorting parameter ('popular' or 'latest').
     * @param includeNsfw Whether the user may fetch NSFW sources.
     * @return A pair containing the list of [OpdsMangaAcqEntry] and a boolean indicating if there's a next page.
     */
    suspend fun getMangaBySource(
        userId: Int,
        sourceId: Long,
        pageNum: Int,
        sort: String,
        includeNsfw: Boolean,
        canViewPrivate: Boolean = false,
    ): Pair<List<OpdsMangaAcqEntry>, Boolean> {
        // block fetching NSFW sources for users without the NSFW permission
        if (!includeNsfw) {
            val isSourceNsfw =
                transaction {
                    val nsfwQuery =
                        ExtensionTable
                            .getWithUserData(userId)
                            .innerJoin(SourceTable)
                            .select(SourceTable.contentWarning)
                            .where { SourceTable.id eq sourceId }
                    if (!canViewPrivate) {
                        nsfwQuery.andWhere { ExtensionTable.isVisibleToUser() }
                    }
                    nsfwQuery
                        .firstOrNull()
                        ?.let { it[SourceTable.contentWarning] >= ContentWarning.MIXED.ordinal }
                        ?: false
                }

            if (isSourceNsfw) {
                throw ForbiddenException()
            }
        }

        val source = if (Source.isVisible(userId, canViewPrivate, sourceId)) GetSource.getSourceOrStub(sourceId) else StubSource(sourceId)
        val mangasPage: MangasPage =
            if (sort == "latest" && source.supportsLatest) {
                source.getLatestUpdates(pageNum)
            } else {
                source.getPopularManga(pageNum)
            }

        val mangaIds = mangasPage.insertOrUpdate(sourceId)
        val mangaPositions = mangaIds.withIndex().associate { (index, id) -> id to index }
        val mangaEntries =
            transaction {
                MangaTable
                    .getWithUserData(userId)
                    .innerJoin(
                        SourceTable,
                        { MangaTable.sourceReference },
                        { SourceTable.id },
                    ).select(MangaTable.columns + MangaUserTable.columns + SourceTable.name + SourceTable.lang)
                    .where { MangaTable.id inList mangaIds }
                    .map { it.toOpdsMangaAcqEntry() }
            }.sortedBy { manga -> mangaPositions[manga.id] }

        return Pair(mangaEntries, mangasPage.hasNextPage)
    }

    /**
     * Finds manga in the library based on search criteria (query, author, title).
     * @param criteria The search criteria.
     * @return A pair containing the list of matching [OpdsMangaAcqEntry] and the total count.
     */
    fun findMangaByCriteria(
        userId: Int,
        criteria: OpdsSearchCriteria,
        pageNum: Int,
    ): Pair<List<OpdsMangaAcqEntry>, Long> =
        transaction {
            val conditions = mutableListOf<Op<Boolean>>()
            conditions += (MangaUserTable.inLibrary eq true)

            criteria.query?.takeIf { it.isNotBlank() }?.let { q ->
                val lowerQ = q.lowercase()
                conditions += (
                    (MangaTable.title.lowerCase() like "%$lowerQ%") or
                        (MangaTable.author.lowerCase() like "%$lowerQ%") or
                        (MangaTable.genre.lowerCase() like "%$lowerQ%")
                )
            }
            criteria.author?.takeIf { it.isNotBlank() }?.let { author ->
                conditions += (MangaTable.author.lowerCase() like "%${author.lowercase()}%")
            }
            criteria.title?.takeIf { it.isNotBlank() }?.let { title ->
                conditions += (MangaTable.title.lowerCase() like "%${title.lowercase()}%")
            }

            val finalCondition = conditions.reduce { acc, op -> acc and op }

            val query =
                MangaTable
                    .getWithUserData(userId)
                    .innerJoin(
                        SourceTable,
                        { MangaTable.sourceReference },
                        { SourceTable.id },
                    ).select(MangaTable.columns + MangaUserTable.columns + SourceTable.name + SourceTable.lang)
                    .where(finalCondition)
                    .orderBy(MangaTable.title to SortOrder.ASC)

            val totalCount = query.count()
            val itemsPerPage = opdsItemsPerPage(userId)
            val mangas =
                query
                    .limit(itemsPerPage)
                    .offset(((pageNum - 1) * itemsPerPage).toLong())
                    .map { it.toOpdsMangaAcqEntry() }
            Pair(mangas, totalCount)
        }

    /**
     * Retrieves basic details for a single manga, used for populating chapter feed metadata.
     * @param mangaId The ID of the manga.
     * @return An [OpdsMangaDetails] object or null if not found.
     */
    fun getMangaDetails(mangaId: Int): OpdsMangaDetails? =
        transaction {
            val chapterCount = ChapterTable.select(ChapterTable.id).where { ChapterTable.manga eq mangaId }.count()
            MangaTable
                .select(MangaTable.id, MangaTable.title, MangaTable.thumbnail_url, MangaTable.author)
                .where { MangaTable.id eq mangaId }
                .firstOrNull()
                ?.let {
                    OpdsMangaDetails(
                        id = it[MangaTable.id].value,
                        title = it[MangaTable.title],
                        thumbnailUrl = it[MangaTable.thumbnail_url],
                        author = it[MangaTable.author],
                        totalChapters = chapterCount,
                    )
                }
        }

    /**
     * Applies sorting and filtering logic to a manga library query.
     * @param query The Exposed SQL query to modify.
     * @param sort The sorting parameter.
     */
    private fun applyMangaLibrarySort(
        query: Query,
        sort: String?,
    ) {
        val unreadCountExpr =
            Case()
                .When(ChapterUserTable.isRead eq false or (ChapterUserTable.isRead.isNull()), intLiteral(1))
                .Else(intLiteral(0))
                .sum()
        val lastReadAtExpr = ChapterUserTable.lastReadAt.max()
        val latestChapterDateExpr = ChapterTable.date_upload.max()

        // Apply sorting
        when (sort) {
            "alpha_asc" -> query.orderBy(MangaTable.title to SortOrder.ASC)
            "alpha_desc" -> query.orderBy(MangaTable.title to SortOrder.DESC)
            "last_read_desc" -> query.orderBy(lastReadAtExpr to SortOrder.DESC_NULLS_LAST)
            "latest_chapter_desc" -> query.orderBy(latestChapterDateExpr to SortOrder.DESC_NULLS_LAST)
            "date_added_desc" -> query.orderBy(MangaUserTable.inLibraryAt to SortOrder.DESC)
            "unread_desc" -> query.orderBy(unreadCountExpr to SortOrder.DESC)
            else -> query.orderBy(MangaTable.title to SortOrder.ASC) // Default sort
        }
    }

    /**
     * Calculates the count of manga for various library filter facets, respecting other active cross-filters.
     * @param activeFilters The currently active filters to respect during count calculation.
     * @return A map where keys are filter names and values are the counts.
     */
    fun getLibraryFilterCounts(
        userId: Int,
        activeFilters: OpdsMangaFilter,
    ): Map<String, Long> =
        transaction {
            var baseJoin =
                MangaTable
                    .getWithUserData(userId)
                    .innerJoin(
                        SourceTable,
                        { MangaTable.sourceReference },
                        { SourceTable.id },
                    )

            if (activeFilters.categoryId != null) {
                baseJoin =
                    baseJoin.leftJoin(
                        CategoryMangaTable,
                        { MangaTable.id },
                        { CategoryMangaTable.manga },
                        additionalConstraint = { CategoryMangaTable.user eq userId },
                    )
            }

            // All the facets are counted in a single query
            fun countMatching(condition: Op<Boolean>) = Count(Case().When(condition, MangaTable.id), distinct = true)

            val unreadCount =
                countMatching(
                    MangaTable.id inSubQuery
                        ChapterTable.getWithUserData(userId).select(ChapterTable.manga).where {
                            ChapterUserTable.isRead eq false or (ChapterUserTable.isRead.isNull())
                        },
                )
            val downloadedCount =
                countMatching(
                    MangaTable.id inSubQuery
                        ChapterTable.getWithUserData(userId).select(ChapterTable.manga).where { ChapterUserTable.isDownloaded eq true },
                )
            val ongoingCount = countMatching(MangaTable.status eq MangaStatus.ONGOING.value)
            val completedCount = countMatching(MangaTable.status eq MangaStatus.COMPLETED.value)

            val counts =
                baseJoin
                    .select(unreadCount, downloadedCount, ongoingCount, completedCount)
                    .where { MangaUserTable.inLibrary eq true }
                    .apply { applyOpdsMangaFilter(userId, activeFilters, excludeField = "filter") }
                    .first()

            mapOf(
                "unread" to counts[unreadCount],
                "downloaded" to counts[downloadedCount],
                "ongoing" to counts[ongoingCount],
                "completed" to counts[completedCount],
            )
        }
}
