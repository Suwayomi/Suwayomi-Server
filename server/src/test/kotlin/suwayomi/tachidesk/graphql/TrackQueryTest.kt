package suwayomi.tachidesk.graphql

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.server.user.UserType
import suwayomi.tachidesk.test.GraphQLTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createLibraryManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TrackQueryTest : GraphQLTest() {
    private val user2: UserType = UserType.Admin(2)

    private fun createTrackRecord(
        mangaId: Int,
        user: Int,
        lastChapterRead: Double = 5.0,
        totalChapters: Int = 10,
    ): Int =
        transaction {
            TrackRecordTable
                .insert {
                    it[TrackRecordTable.mangaId] = mangaId
                    it[TrackRecordTable.trackerId] = 1
                    it[TrackRecordTable.remoteId] = 100L
                    it[TrackRecordTable.title] = "Tracked Manga"
                    it[TrackRecordTable.lastChapterRead] = lastChapterRead
                    it[TrackRecordTable.totalChapters] = totalChapters
                    it[TrackRecordTable.status] = 1
                    it[TrackRecordTable.score] = 0.0
                    it[TrackRecordTable.remoteUrl] = "https://example.com/track"
                    it[TrackRecordTable.startDate] = 0L
                    it[TrackRecordTable.finishDate] = 0L
                    it[TrackRecordTable.user] = user
                }.let {
                    TrackRecordTable
                        .selectAll()
                        .where {
                            TrackRecordTable.mangaId eq mangaId and (TrackRecordTable.user eq user)
                        }.first()[TrackRecordTable.id]
                        .value
                }
        }

    @Test
    fun trackersReturnsTrackerList() {
        val response =
            graphql(
                """
                query {
                    trackers {
                        totalCount
                        nodes {
                            id
                            name
                        }
                    }
                }
                """.trimIndent(),
            )

        response.assertNoErrors()
        val totalCount = response.dataPath("trackers", "totalCount") as Int
        assertTrue(totalCount > 0, "there should be at least one tracker")
    }

    @Test
    fun trackersWithFirstAndLastUseTheBackwardSliceEnd() {
        val response =
            graphql(
                """
                query {
                    trackers(order: [{ by: ID, byType: ASC }], first: 2, last: 2) {
                        nodes {
                            id
                        }
                    }
                }
                """.trimIndent(),
            )

        response.assertNoErrors()
        val ids =
            (response.dataPath("trackers", "nodes") as List<*>)
                .map { (it as Map<*, *>)["id"].toString() }
        val expectedIds =
            TrackerManager.services
                .map { it.id }
                .sorted()
                .takeLast(2)
                .map { it.toString() }
        assertEquals(expectedIds, ids)
    }

    @Test
    fun trackersAcceptLegacyBareNameCursor() {
        val response =
            graphql(
                """
                query {
                    trackers(order: [{ by: NAME, byType: ASC }], first: 2, after: "Bangumi") {
                        nodes {
                            name
                        }
                    }
                }
                """.trimIndent(),
            )

        response.assertNoErrors()
        val names =
            (response.dataPath("trackers", "nodes") as List<*>)
                .map { (it as Map<*, *>)["name"] as String }
        assertEquals(listOf("Kitsu", "MangaBaka"), names)
    }

    @Test
    fun trackRecordsCursorPaginationUsesTheTotalChaptersKey() {
        val lowTotalId =
            createTrackRecord(
                createLibraryManga("LowTotal"),
                1,
                lastChapterRead = 100.0,
                totalChapters = 10,
            )
        val highTotalId =
            createTrackRecord(
                createLibraryManga("HighTotal"),
                1,
                lastChapterRead = 1.0,
                totalChapters = 20,
            )

        val first =
            graphql(
                """
                query {
                    trackRecords(order: [{ by: TOTAL_CHAPTERS, byType: ASC }], first: 1) {
                        pageInfo {
                            endCursor
                        }
                        nodes {
                            id
                        }
                    }
                }
                """.trimIndent(),
            )

        first.assertNoErrors()
        assertEquals(lowTotalId, (first.dataPath("trackRecords", "nodes") as List<*>).single().let { (it as Map<*, *>)["id"] })
        val endCursor = first.dataPath("trackRecords", "pageInfo", "endCursor") as String

        val second =
            graphql(
                """
                query {
                    trackRecords(order: [{ by: TOTAL_CHAPTERS, byType: ASC }], first: 1, after: "$endCursor") {
                        nodes {
                            id
                        }
                    }
                }
                """.trimIndent(),
            )

        second.assertNoErrors()
        assertEquals(highTotalId, (second.dataPath("trackRecords", "nodes") as List<*>).single().let { (it as Map<*, *>)["id"] })
    }

    @Test
    fun trackRecordReturnsRecordForOwner() {
        val mangaId = createLibraryManga("Manga")
        val recordId = createTrackRecord(mangaId, 1)

        val response =
            graphql(
                """
                query(${'$'}id: Int!) {
                    trackRecord(id: ${'$'}id) {
                        id
                        title
                        trackerId
                    }
                }
                """.trimIndent(),
                mapOf("id" to recordId),
            )

        response.assertNoErrors()
        assertEquals(recordId, response.dataPath("trackRecord", "id"))
        assertEquals("Tracked Manga", response.dataPath("trackRecord", "title"))
    }

    @Test
    fun trackRecordIsNullForOtherUser() {
        val mangaId = createLibraryManga("Manga")
        val recordId = createTrackRecord(mangaId, 1)

        val response =
            graphql(
                """
                query(${'$'}id: Int!) {
                    trackRecord(id: ${'$'}id) {
                        id
                    }
                }
                """.trimIndent(),
                mapOf("id" to recordId),
                user = user2,
            )

        // error is expected since single item queries error when not usable
        response.assertHasError()
    }

    @Test
    fun trackRecordsListsOwnRecords() {
        val mangaId = createLibraryManga("Manga")
        createTrackRecord(mangaId, 1)

        val response =
            graphql(
                """
                query {
                    trackRecords {
                        totalCount
                        nodes {
                            id
                            title
                        }
                    }
                }
                """.trimIndent(),
            )

        response.assertNoErrors()
        assertEquals(1, response.dataPath("trackRecords", "totalCount"))
    }

    @Test
    fun trackRecordsIsIsolatedPerUser() {
        val mangaId = createLibraryManga("Manga")
        createTrackRecord(mangaId, 1)

        val response =
            graphql(
                """
                query {
                    trackRecords {
                        totalCount
                    }
                }
                """.trimIndent(),
                user = user2,
            )

        response.assertNoErrors()
        assertEquals(0, response.dataPath("trackRecords", "totalCount"), "user 2 should not see user 1's track records")
    }

    @AfterEach
    internal fun tearDown() {
        clearTables(
            TrackRecordTable,
            ChapterTable,
            MangaUserTable,
            MangaTable,
        )
    }
}
