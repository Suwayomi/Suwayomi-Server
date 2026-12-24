package suwayomi.tachidesk.opds.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.exposed.v1.core.SortOrder
import suwayomi.tachidesk.i18n.MR
import suwayomi.tachidesk.manga.impl.Manga
import suwayomi.tachidesk.manga.impl.Source
import suwayomi.tachidesk.manga.impl.sync.KoreaderSyncService
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.opds.constants.OpdsConstants
import suwayomi.tachidesk.opds.dto.OpdsMangaFilter
import suwayomi.tachidesk.opds.dto.OpdsSearchCriteria
import suwayomi.tachidesk.opds.dto.PrimaryFilterType
import suwayomi.tachidesk.opds.model.OpdsContentXml
import suwayomi.tachidesk.opds.model.OpdsEntryXml
import suwayomi.tachidesk.opds.model.OpdsLinkXml
import suwayomi.tachidesk.opds.repository.ChapterRepository
import suwayomi.tachidesk.opds.repository.MangaRepository
import suwayomi.tachidesk.opds.repository.NavigationRepository
import suwayomi.tachidesk.opds.util.OpdsDateUtil
import suwayomi.tachidesk.opds.util.OpdsStringUtil.encodeForOpdsURL
import suwayomi.tachidesk.opds.util.OpdsXmlUtil
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.value
import java.util.Locale

/**
 * Builds OPDS feeds by fetching data from repositories and converting it into XML format.
 */
object OpdsFeedBuilder {
    private fun currentFormattedTime() = OpdsDateUtil.formatCurrentInstantForOpds()

    /**
     * Generates the root navigation feed for the OPDS catalog.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @return An XML string representing the root feed.
     */
    fun getRootFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
    ): String {
        val navItems = NavigationRepository.getRootNavigationItems(locale)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "", // Root path is empty
                title = MR.strings.opds_feeds_root.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_NAVIGATION,
            )
        builder.totalResults = navItems.size.toLong()
        val updated = currentFormattedTime()
        val languageTag = locale.toLanguageTag()
        builder.entries.addAll(
            navItems.map { item ->
                OpdsEntryXml(
                    id = "urn:suwayomi:navigation:root:${item.id}",
                    title = item.title,
                    updated = updated,
                    link =
                        listOf(
                            OpdsLinkXml(
                                rel =
                                    if (item.id == "library-updates") {
                                        OpdsConstants.LINK_REL_SORT_NEW
                                    } else {
                                        OpdsConstants.LINK_REL_SUBSECTION
                                    },
                                href = "$baseUrl/${item.id}?lang=$languageTag",
                                type = item.linkType,
                                title = item.title,
                            ),
                        ),
                    content = OpdsContentXml(type = "text", value = item.description),
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates the history feed showing recently read chapters.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param pageNum The page number for pagination.
     * @return An XML string representing the history feed.
     */
    suspend fun getHistoryFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        pageNum: Int,
    ): String {
        val (historyItems, total) = ChapterRepository.getHistory(userId, pageNum)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "history",
                title = MR.strings.opds_feeds_history_title.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                pageNum = pageNum,
            )
        builder.totalResults = total
        val skipMetadata = userConfig.opdsSkipChapterMetadataFeed.value(userId)
        if (skipMetadata) OpdsChapterPrefetcher.prefetchPageCounts(historyItems.map { it.chapter })
        val syncResults =
            if (skipMetadata) KoreaderSyncService.checkAndPullProgress(userId, historyItems.map { it.chapter.id }) else emptyMap()
        builder.entries.addAll(
            historyItems.map { item ->
                OpdsEntryBuilder.createChapterListEntry(
                    userId,
                    baseUrl,
                    locale,
                    item.chapter,
                    item.manga,
                    true,
                    skipMetadata,
                    syncResults[item.chapter.id],
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates a feed for search results based on the provided criteria.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param criteria The search criteria.
     * @param pageNum The page number for pagination.
     * @return An XML string representing the search results feed.
     */
    fun getSearchFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        criteria: OpdsSearchCriteria,
        pageNum: Int,
    ): String {
        val (mangaEntries, total) = MangaRepository.findMangaByCriteria(userId, criteria, pageNum)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "library/series",
                title = MR.strings.opds_feeds_search_results_title.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                pageNum = pageNum,
                explicitQueryParams =
                    listOfNotNull(
                        criteria.query?.let { "query=${it.encodeForOpdsURL()}" },
                        criteria.author?.let { "author=${it.encodeForOpdsURL()}" },
                        criteria.title?.let { "title=${it.encodeForOpdsURL()}" },
                    ).joinToString("&"),
                isSearchFeed = true,
            )
        builder.totalResults = total
        builder.searchTerms = criteria.query
        builder.entries.addAll(mangaEntries.map { OpdsEntryBuilder.mangaAcqEntryToEntry(baseUrl, locale, it) })
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates a generic library feed based on various filtering and sorting criteria.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param criteria The filtering criteria.
     * @param isSearch Indicates if it's a search feed.
     * @param pageNum The page number for pagination.
     * @param sort The sorting parameter.
     * @param filter The filtering parameter.
     * @return An XML string representing the library feed.
     */
    fun getLibraryFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        criteria: OpdsMangaFilter,
        isSearch: Boolean,
        pageNum: Int,
        sort: String?,
        filter: String?,
        canViewPrivate: Boolean = false,
    ): String {
        val result = MangaRepository.getLibraryManga(userId, criteria, pageNum, sort, filter, canViewPrivate)

        val feedTitle =
            when (criteria.primaryFilter) {
                PrimaryFilterType.SOURCE -> {
                    MR.strings.opds_feeds_library_source_specific_title.localized(
                        locale,
                        result.feedTitleComponent ?: criteria.sourceId.toString(),
                    )
                }

                PrimaryFilterType.CATEGORY -> {
                    MR.strings.opds_feeds_category_specific_title.localized(
                        locale,
                        result.feedTitleComponent ?: criteria.categoryId.toString(),
                    )
                }

                PrimaryFilterType.GENRE -> {
                    MR.strings.opds_feeds_genre_specific_title.localized(
                        locale,
                        result.feedTitleComponent ?: "Unknown",
                    )
                }

                PrimaryFilterType.STATUS -> {
                    val statusName =
                        NavigationRepository
                            .getStatuses(userId, locale, pageNum = null, activeFilters = criteria)
                            .first
                            .find { it.id == criteria.statusId }
                            ?.title
                    MR.strings.opds_feeds_status_specific_title.localized(locale, statusName ?: criteria.statusId.toString())
                }

                PrimaryFilterType.LANGUAGE -> {
                    val langName = Locale.forLanguageTag(criteria.langCode ?: "").getDisplayName(locale)
                    MR.strings.opds_feeds_language_specific_title.localized(locale, langName)
                }

                else -> {
                    MR.strings.opds_feeds_all_series_in_library_title.localized(locale)
                }
            }

        val feedUrl =
            when (criteria.primaryFilter) {
                PrimaryFilterType.SOURCE -> "source/${criteria.sourceId}"
                PrimaryFilterType.CATEGORY -> "category/${criteria.categoryId}"
                PrimaryFilterType.GENRE -> "genre/${criteria.genre?.encodeForOpdsURL()}"
                PrimaryFilterType.STATUS -> "status/${criteria.statusId}"
                PrimaryFilterType.LANGUAGE -> "language/${criteria.langCode}"
                else -> "library/series"
            }

        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = feedUrl,
                title = feedTitle,
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                pageNum = pageNum,
                explicitQueryParams = criteria.toCrossFilterQueryParameters(),
                currentSort = criteria.sort,
                currentFilter = criteria.filter,
                isSearchFeed = isSearch,
            )
        builder.totalResults = result.totalCount

        // Add all library facets (sort, filter, and cross-filtering)
        builder.facets.addAll(OpdsFacetBuilder.getLibraryFacets(userId, baseUrl, locale, criteria))

        builder.entries.addAll(result.mangaEntries.map { OpdsEntryBuilder.mangaAcqEntryToEntry(baseUrl, locale, it) })

        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates a navigation feed listing all available sources for exploration.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param pageNum The page number for pagination.
     * @param includeNsfw Whether the user may see NSFW sources.
     * @return An XML string representing the explore sources feed.
     */
    fun getExploreSourcesFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        pageNum: Int,
        includeNsfw: Boolean,
        canViewPrivate: Boolean,
    ): String {
        val (sourceNavEntries, total) = NavigationRepository.getExploreSources(userId, pageNum, includeNsfw, canViewPrivate)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "explore",
                title = MR.strings.opds_feeds_sources_title.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_NAVIGATION,
                pageNum = pageNum,
            )
        builder.totalResults = total
        val updated = currentFormattedTime()
        val languageTag = locale.toLanguageTag()
        builder.entries.addAll(
            sourceNavEntries.map { entry ->
                OpdsEntryXml(
                    id = "urn:suwayomi:navigation:sources:${entry.id}",
                    title = entry.name,
                    updated = updated,
                    content = OpdsContentXml(value = MR.strings.opds_feeds_source_specific_popular_title.localized(locale, entry.name)),
                    link =
                        listOf(
                            OpdsLinkXml(
                                OpdsConstants.LINK_REL_SUBSECTION,
                                "$baseUrl/explore/source/${entry.id}?sort=popular&lang=$languageTag",
                                OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                                entry.name,
                            ),
                        ),
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates a navigation feed listing sources for series present in the library.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param pageNum The page number for pagination.
     * @return An XML string representing the library sources feed.
     */
    fun getLibrarySourcesFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        pageNum: Int,
    ): String {
        val (sourceNavEntries, total) = NavigationRepository.getLibrarySources(userId, pageNum)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "library/sources",
                title = MR.strings.opds_feeds_library_sources_title.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_NAVIGATION,
                pageNum = pageNum,
            )
        builder.totalResults = total
        val updated = currentFormattedTime()
        val languageTag = locale.toLanguageTag()
        builder.entries.addAll(
            sourceNavEntries.map { entry ->
                OpdsEntryXml(
                    id = "urn:suwayomi:navigation:library:sources:${entry.id}",
                    title = entry.name,
                    updated = updated,
                    content = OpdsContentXml(value = MR.strings.opds_feeds_library_source_specific_title.localized(locale, entry.name)),
                    link =
                        listOf(
                            OpdsLinkXml(
                                OpdsConstants.LINK_REL_SUBSECTION,
                                "$baseUrl/source/${entry.id}?lang=$languageTag",
                                OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                                entry.name,
                                thrCount = entry.mangaCount?.toInt(),
                            ),
                        ),
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates an acquisition feed for manga from a specific source (explore context).
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param sourceId The ID of the source.
     * @param pageNum The page number for pagination.
     * @param sort The sorting parameter ('popular' or 'latest').
     * @param includeNsfw Whether the user may fetch NSFW sources.
     * @return An XML string representing the source-specific feed.
     */
    suspend fun getExploreSourceFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        sourceId: Long,
        pageNum: Int,
        sort: String,
        includeNsfw: Boolean,
        canViewPrivate: Boolean,
    ): String {
        val (mangaEntries, hasNextPage) = MangaRepository.getMangaBySource(userId, sourceId, pageNum, sort, includeNsfw, canViewPrivate)
        val sourceInfo = if (Source.isVisible(userId, canViewPrivate, sourceId)) NavigationRepository.getSourceDetails(sourceId) else null
        val sourceName = sourceInfo?.first ?: sourceId.toString()
        val titleRes =
            if (sort ==
                "latest"
            ) {
                MR.strings.opds_feeds_source_specific_latest_title
            } else {
                MR.strings.opds_feeds_source_specific_popular_title
            }
        val feedTitle = titleRes.localized(locale, sourceName)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "explore/source/$sourceId",
                title = feedTitle,
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                pageNum = pageNum,
                currentSort = sort,
            )
        val itemsPerPage = userConfig.opdsItemsPerPage.value(userId)
        builder.totalResults =
            if (hasNextPage) {
                (pageNum * itemsPerPage + 1).toLong()
            } else {
                (pageNum * itemsPerPage).toLong()
            }
        builder.isLastPageKnown = !hasNextPage
        builder.icon = sourceInfo?.second
        builder.facets.addAll(OpdsFacetBuilder.getSourceSortFacets("$baseUrl/explore/source/$sourceId", locale, sort))
        builder.entries.addAll(mangaEntries.map { OpdsEntryBuilder.mangaAcqEntryToEntry(baseUrl, locale, it) })
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates a navigation feed for library categories.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param pageNum The page number for pagination.
     * @return An XML string representing the categories navigation feed.
     */
    fun getCategoriesFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        pageNum: Int,
    ): String {
        val (categoryNavEntries, total) = NavigationRepository.getCategories(userId, pageNum)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "library/categories",
                title = MR.strings.opds_feeds_categories_title.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_NAVIGATION,
                pageNum = pageNum,
            )
        builder.totalResults = total
        val updated = currentFormattedTime()
        val languageTag = locale.toLanguageTag()
        builder.entries.addAll(
            categoryNavEntries.map { entry ->
                OpdsEntryXml(
                    id = "urn:suwayomi:navigation:categories:${entry.id}",
                    title = entry.name,
                    updated = updated,
                    content = OpdsContentXml(value = MR.strings.opds_feeds_category_specific_title.localized(locale, entry.name)),
                    link =
                        listOf(
                            OpdsLinkXml(
                                OpdsConstants.LINK_REL_SUBSECTION,
                                "$baseUrl/category/${entry.id}?lang=$languageTag",
                                OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                                entry.name,
                                thrCount = entry.mangaCount.toInt(),
                            ),
                        ),
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates a navigation feed for library genres.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param pageNum The page number for pagination.
     * @return An XML string representing the genres navigation feed.
     */
    fun getGenresFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        pageNum: Int,
    ): String {
        val (genreNavEntries, total) = NavigationRepository.getGenres(userId, locale, pageNum)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "library/genres",
                title = MR.strings.opds_feeds_genres_title.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_NAVIGATION,
                pageNum = pageNum,
            )
        builder.totalResults = total
        val updated = currentFormattedTime()
        val languageTag = locale.toLanguageTag()
        builder.entries.addAll(
            genreNavEntries.map { entry ->
                OpdsEntryXml(
                    id = "urn:suwayomi:navigation:genres:${entry.id}",
                    title = entry.title,
                    updated = updated,
                    content = OpdsContentXml(value = MR.strings.opds_feeds_genre_specific_title.localized(locale, entry.title)),
                    link =
                        listOf(
                            OpdsLinkXml(
                                OpdsConstants.LINK_REL_SUBSECTION,
                                "$baseUrl/genre/${entry.id}?lang=$languageTag",
                                OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                                entry.title,
                                thrCount = entry.mangaCount.toInt(),
                            ),
                        ),
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates a navigation feed for manga publication statuses.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param pageNum The page number (currently unused).
     * @return An XML string representing the status navigation feed.
     */
    fun getStatusFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        pageNum: Int,
    ): String {
        val (statuses, total) = NavigationRepository.getStatuses(userId, locale, pageNum)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "library/statuses",
                title = MR.strings.opds_feeds_status_title.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_NAVIGATION,
                pageNum = pageNum,
            )
        builder.totalResults = total
        val updated = currentFormattedTime()
        val languageTag = locale.toLanguageTag()
        builder.entries.addAll(
            statuses.map { entry ->
                OpdsEntryXml(
                    id = "urn:suwayomi:navigation:status:${entry.id}",
                    title = entry.title,
                    updated = updated,
                    content = OpdsContentXml(value = MR.strings.opds_feeds_status_specific_title.localized(locale, entry.title)),
                    link =
                        listOf(
                            OpdsLinkXml(
                                OpdsConstants.LINK_REL_SUBSECTION,
                                "$baseUrl/status/${entry.id}?lang=$languageTag",
                                OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                                entry.title,
                                thrCount = entry.mangaCount.toInt(),
                            ),
                        ),
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates a navigation feed for content languages available in the library.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for the user interface.
     * @param pageNum The page number for pagination.
     * @return An XML string representing the languages navigation feed.
     */
    fun getLanguagesFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        pageNum: Int,
    ): String {
        val (languages, total) = NavigationRepository.getContentLanguages(userId, locale, pageNum)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "library/languages",
                title = MR.strings.opds_feeds_languages_title.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_NAVIGATION,
                pageNum = pageNum,
            )
        builder.totalResults = total
        val updated = currentFormattedTime()
        val languageTag = locale.toLanguageTag()
        builder.entries.addAll(
            languages.map { entry ->
                OpdsEntryXml(
                    id = "urn:suwayomi:navigation:language:${entry.id}",
                    title = entry.title,
                    updated = updated,
                    content = OpdsContentXml(value = MR.strings.opds_feeds_language_specific_title.localized(locale, entry.title)),
                    link =
                        listOf(
                            OpdsLinkXml(
                                OpdsConstants.LINK_REL_SUBSECTION,
                                "$baseUrl/language/${entry.id}?lang=$languageTag",
                                OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                                entry.title,
                                thrCount = entry.mangaCount.toInt(),
                            ),
                        ),
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates an acquisition feed of recent chapter updates for series in the library.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param pageNum The page number for pagination.
     * @return An XML string representing the library updates feed.
     */
    suspend fun getLibraryUpdatesFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        pageNum: Int,
    ): String {
        val (updateItems, total) = ChapterRepository.getLibraryUpdates(userId, pageNum)
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "library-updates",
                title = MR.strings.opds_feeds_library_updates_title.localized(locale),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                pageNum = pageNum,
            )
        builder.totalResults = total
        val skipMetadata = userConfig.opdsSkipChapterMetadataFeed.value(userId)
        if (skipMetadata) OpdsChapterPrefetcher.prefetchPageCounts(updateItems.map { it.chapter })
        val syncResults =
            if (skipMetadata) KoreaderSyncService.checkAndPullProgress(userId, updateItems.map { it.chapter.id }) else emptyMap()
        builder.entries.addAll(
            updateItems.map { item ->
                OpdsEntryBuilder.createChapterListEntry(
                    userId,
                    baseUrl,
                    locale,
                    item.chapter,
                    item.manga,
                    true,
                    skipMetadata,
                    syncResults[item.chapter.id],
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates an acquisition feed for all chapters of a specific manga.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param mangaId The ID of the manga.
     * @param pageNum The page number for pagination.
     * @param sortParam The sorting parameter for chapters.
     * @param filterParam The filtering parameter for chapters.
     * @return An XML string representing the series' chapters feed.
     */
    suspend fun getSeriesChaptersFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        mangaId: Int,
        pageNum: Int,
        sortParam: String?,
        filterParam: String?,
    ): String {
        val mangaDetails =
            MangaRepository.getMangaDetails(mangaId)
                ?: return buildNotFoundFeed(
                    userId,
                    baseUrl,
                    locale,
                    "series/$mangaId/chapters",
                    MR.strings.opds_error_manga_not_found.localized(locale, mangaId),
                )
        val (sortColumn, currentSortOrder) =
            when (sortParam?.lowercase()) {
                "asc", "number_asc" -> ChapterTable.sourceOrder to SortOrder.ASC
                "desc", "number_desc" -> ChapterTable.sourceOrder to SortOrder.DESC
                "date_asc" -> ChapterTable.date_upload to SortOrder.ASC
                "date_desc" -> ChapterTable.date_upload to SortOrder.DESC
                else -> ChapterTable.sourceOrder to (userConfig.opdsChapterSortOrder.value(userId))
            }
        val currentFilter =
            filterParam?.lowercase() ?: if (userConfig.opdsShowOnlyUnreadChapters.value(userId)) "unread" else "all"
        var (chapterEntries, totalChapters) =
            ChapterRepository.getChaptersForManga(
                userId,
                mangaId,
                sortColumn,
                currentSortOrder,
                currentFilter,
                pageNum,
            )

        // If no chapters are found in the database, attempt to fetch them from the source.
        if (chapterEntries.isEmpty() && totalChapters == 0L) {
            try {
                Manga.updateMangaAndChapters(mangaId, updateManga = false)

                // Re-query after fetching.
                val (refetchedChapters, refetchedTotal) =
                    ChapterRepository.getChaptersForManga(
                        userId,
                        mangaId,
                        sortColumn,
                        currentSortOrder,
                        currentFilter,
                        pageNum,
                    )
                chapterEntries = refetchedChapters
                totalChapters = refetchedTotal
            } catch (e: Exception) {
                KotlinLogging.logger { }.error(e) { "Failed to fetch chapters online for mangaId: $mangaId" }
            }
        }

        val actualSortParamForLinks =
            sortParam ?: run {
                val prefix = if (sortColumn == ChapterTable.sourceOrder) "number" else "date"
                val suffix = if (currentSortOrder == SortOrder.ASC) "asc" else "desc"
                "${prefix}_$suffix"
            }
        val filterCounts = ChapterRepository.getChapterFilterCounts(userId, mangaId)
        val feedUrl = "series/$mangaId/chapters"
        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = feedUrl,
                title = MR.strings.opds_feeds_manga_chapters.localized(locale, mangaDetails.title),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                pageNum = pageNum,
                currentSort = actualSortParamForLinks,
                currentFilter = currentFilter,
            )
        builder.totalResults = totalChapters
        mangaDetails.thumbnailUrl?.let { OpdsEntryBuilder.thumbnailUrl(mangaDetails.id) }?.also {
            builder.icon = it
            builder.links.add(OpdsLinkXml(OpdsConstants.LINK_REL_IMAGE, it, OpdsConstants.TYPE_IMAGE_JPEG))
            builder.links.add(OpdsLinkXml(OpdsConstants.LINK_REL_IMAGE_THUMBNAIL, it, OpdsConstants.TYPE_IMAGE_JPEG))
        }
        builder.facets.addAll(
            OpdsFacetBuilder.getChapterSortAndFilterFacets(
                "$baseUrl/$feedUrl",
                locale,
                actualSortParamForLinks,
                currentFilter,
                filterCounts,
            ),
        )
        val skipMetadata = userConfig.opdsSkipChapterMetadataFeed.value(userId)
        if (skipMetadata) OpdsChapterPrefetcher.prefetchPageCounts(chapterEntries)
        val syncResults =
            if (skipMetadata) KoreaderSyncService.checkAndPullProgress(userId, chapterEntries.map { it.id }) else emptyMap()
        builder.entries.addAll(
            chapterEntries.map { chapter ->
                OpdsEntryBuilder.createChapterListEntry(
                    userId,
                    baseUrl,
                    locale,
                    chapter,
                    mangaDetails,
                    false,
                    skipMetadata,
                    syncResults[chapter.id],
                )
            },
        )
        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Generates an acquisition feed with detailed metadata for a single chapter.
     * @param baseUrl The base URL for constructing links.
     * @param locale The locale for localization.
     * @param mangaId The ID of the manga.
     * @param chapterSourceOrder The source order index of the chapter.
     * @return An XML string representing the chapter's metadata feed.
     */
    suspend fun getChapterMetadataFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        mangaId: Int,
        chapterSourceOrder: Int,
    ): String {
        val mangaDetails =
            MangaRepository.getMangaDetails(mangaId)
                ?: return buildNotFoundFeed(
                    userId,
                    baseUrl,
                    locale,
                    "series/$mangaId/chapter/$chapterSourceOrder/metadata",
                    MR.strings.opds_error_manga_not_found.localized(locale, mangaId),
                )
        val chapterMetadata =
            ChapterRepository.getChapterDetailsForMetadataFeed(userId, mangaId, chapterSourceOrder)
                ?: return buildNotFoundFeed(
                    userId,
                    baseUrl,
                    locale,
                    "series/$mangaId/chapter/$chapterSourceOrder/metadata",
                    MR.strings.opds_error_chapter_not_found.localized(locale, chapterSourceOrder),
                )

        val builder =
            FeedBuilderInternal(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                idPath = "series/$mangaId/chapter/${chapterMetadata.sourceOrder}/metadata",
                title = MR.strings.opds_feeds_chapter_details.localized(locale, mangaDetails.title, chapterMetadata.name),
                feedType = OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
                pageNum = null,
            )

        mangaDetails.thumbnailUrl?.let { OpdsEntryBuilder.thumbnailUrl(mangaDetails.id) }?.also {
            builder.icon = it
            builder.links.add(OpdsLinkXml(OpdsConstants.LINK_REL_IMAGE, it, OpdsConstants.TYPE_IMAGE_JPEG))
            builder.links.add(OpdsLinkXml(OpdsConstants.LINK_REL_IMAGE_THUMBNAIL, it, OpdsConstants.TYPE_IMAGE_JPEG))
        }

        val (primaryEntry, conflictEntry) =
            OpdsEntryBuilder.createChapterMetadataEntries(
                userId = userId,
                baseUrl = baseUrl,
                locale = locale,
                chapter = chapterMetadata,
                manga = mangaDetails,
            )

        builder.entries.add(primaryEntry)
        if (conflictEntry != null) {
            builder.entries.add(conflictEntry)
            builder.totalResults = 2
        } else {
            builder.totalResults = 1
        }

        return OpdsXmlUtil.serializeFeedToString(builder.build())
    }

    /**
     * Builds a simple OPDS feed to indicate that a resource was not found.
     * @param baseUrl The base URL.
     * @param locale The locale for localization.
     * @param idPath The path that was not found.
     * @param title The title for the feed (e.g., an error message).
     * @return An XML string representing the 'not found' feed.
     */
    fun buildNotFoundFeed(
        userId: Int,
        baseUrl: String,
        locale: Locale,
        idPath: String,
        title: String,
    ): String =
        FeedBuilderInternal(
            userId = userId,
            baseUrl = baseUrl,
            locale = locale,
            idPath = idPath,
            title = title,
            feedType = OpdsConstants.TYPE_ATOM_XML_FEED_ACQUISITION,
            pageNum = null,
        ).apply { totalResults = 0L }
            .build()
            .let(OpdsXmlUtil::serializeFeedToString)
}
