package suwayomi.tachidesk.graphql

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions
import suwayomi.tachidesk.graphql.queries.ChapterQuery
import suwayomi.tachidesk.graphql.queries.ChapterQuery.ChapterOrder
import suwayomi.tachidesk.graphql.queries.ChapterQuery.ChapterOrderBy
import suwayomi.tachidesk.graphql.server.primitives.applySort
import suwayomi.tachidesk.graphql.types.DatabaseType
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.selectReadAfter
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.server.user.UserCodeService
import suwayomi.tachidesk.test.GraphQLTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createChapters
import suwayomi.tachidesk.test.createLibraryManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A filter on the read date starts from the user's rows, and must return what the general query returns. */
class ReadHistoryQueryTest : GraphQLTest() {
    @AfterEach
    fun cleanup() {
        clearTables(ChapterUserTable, ChapterTable, MangaUserTable, MangaTable)
    }

    /** Chapters read at a few shared dates, read without a date, never opened, and read by another user. */
    private fun history() {
        val otherUser = transaction { UserCodeService.createUser("history_other_${System.nanoTime()}", "password", null) }
        repeat(3) { createChapters(createLibraryManga("Manga $it"), 20, read = true) }
        transaction {
            val chapters = ChapterTable.selectAll().map { it[ChapterTable.id].value }
            chapters.forEachIndexed { index, id ->
                if (index % 4 != 0) {
                    ChapterUserTable.update({ ChapterUserTable.chapter eq id }) {
                        it[lastReadAt] = 1_700_000_000L + index % 7
                    }
                }
                ChapterUserTable.insert {
                    it[chapter] = id
                    it[user] = otherUser
                    it[lastReadAt] = 1_800_000_000L + index
                }
            }
        }
    }

    private fun page(
        filter: String,
        arguments: String,
        tieBreak: String = "",
    ): Map<String, Any?> {
        val response =
            graphql(
                """
                query {
                    chapters(
                        filter: { $filter }
                        order: [{ by: LAST_READ_AT, byType: DESC } $tieBreak]
                        $arguments
                    ) {
                        totalCount
                        pageInfo { hasNextPage hasPreviousPage startCursor endCursor }
                        nodes { id user { lastReadAt } }
                    }
                }
                """.trimIndent(),
            )
        response.assertNoErrors()
        @Suppress("UNCHECKED_CAST")
        return response.dataPath("chapters") as Map<String, Any?>
    }

    @Test
    fun `the read date filter returns the same pages as the general query`() {
        history()
        val byDate = "lastReadAt: { isNull: false, greaterThan: \"0\" }"
        // Nested, so the query can't tell that every match has a date
        val general = "and: [{ $byDate }]"

        val full = page(byDate, "")
        assertEquals(45, full["totalCount"])
        val sourceOrder = ", { by: SOURCE_ORDER, byType: DESC }"
        for (tieBreak in listOf("", sourceOrder)) {
            for (arguments in listOf("", "first: 10", "first: 10, offset: 20", "last: 10")) {
                val expected = page(general, arguments, tieBreak)
                assertEquals(expected, page(byDate, arguments, tieBreak), "$arguments $tieBreak")
                // Every series is in the library
                assertEquals(expected, page("$byDate, inLibrary: { equalTo: true }", arguments, tieBreak), "library $arguments $tieBreak")
            }
        }
        val cursor = (page(byDate, "first: 10")["pageInfo"] as Map<*, *>)["endCursor"]
        assertEquals(page(general, "first: 10, after: \"$cursor\""), page(byDate, "first: 10, after: \"$cursor\""))
    }

    @Test
    fun `an or group still lets chapters without a read date in`() {
        history()

        val result = page("lastReadAt: { greaterThan: \"0\" }, or: [{ isRead: { equalTo: true } }]", "")

        assertEquals(60, result["totalCount"])
    }

    @Test
    fun `the latest reads come off the index`() {
        // The plan text is H2 specific
        Assumptions.assumeTrue(serverConfig.databaseType.value == DatabaseType.H2)
        history()

        for (reverse in listOf(false, true)) {
            val plan =
                transaction {
                    val query =
                        ChapterTable
                            .selectReadAfter(1, 0)
                            .applySort(
                                listOf(
                                    ChapterOrder(ChapterOrderBy.LAST_READ_AT, SortOrder.DESC),
                                    ChapterOrder(ChapterOrderBy.ID, SortOrder.ASC),
                                ),
                                before = null,
                                last = null,
                                reverse = reverse,
                                index = ChapterQuery.historyOrder,
                            ).limit(10)
                    exec("EXPLAIN " + query.prepareSQL(this, prepared = false), explicitStatementType = StatementType.SELECT) { rs ->
                        buildString { while (rs.next()) appendLine(rs.getString(1)) }
                    }.orEmpty()
                }
            assertTrue("CHAPTERUSER_USER_LAST_READ_AT_CHAPTER" in plan.uppercase(), "reverse=$reverse:\n$plan")
            assertTrue("index sorted */" in plan, "reverse=$reverse plan sorts every row:\n$plan")
        }
    }
}
