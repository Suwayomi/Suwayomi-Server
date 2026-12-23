package suwayomi.tachidesk.graphql

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Query
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Assumptions
import suwayomi.tachidesk.graphql.types.DatabaseType
import suwayomi.tachidesk.manga.impl.Category
import suwayomi.tachidesk.manga.impl.CategoryManga
import suwayomi.tachidesk.manga.model.table.CategoryMangaTable
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.server.user.UserCodeService
import suwayomi.tachidesk.server.user.UserType
import suwayomi.tachidesk.test.GraphQLTest
import suwayomi.tachidesk.test.createLibraryManga
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Library requests join from the user's library rows; browsed series must stay out of them. */
class LibraryInnerJoinTest : GraphQLTest() {
    private class Library(
        val userId: Int,
        val uncategorised: Int,
        val categorised: Int,
        val categoryId: Int,
        val browsed: Int,
    )

    private fun browsedManga(
        title: String,
        userRow: Int? = null,
    ): Int =
        transaction {
            val id =
                MangaTable
                    .insertAndGetId {
                        it[MangaTable.title] = title
                        it[url] = title
                        it[sourceReference] = 1
                    }.value
            if (userRow != null) {
                MangaUserTable.insert {
                    it[manga] = id
                    it[user] = userRow
                    it[inLibrary] = false
                }
            }
            id
        }

    /** Two library series (one in a category) among series browsed without a user row, browsed with one, or in another user's library. */
    private fun library(name: String): Library {
        val userId = transaction { UserCodeService.createUser(name, "password", null) }
        val otherUser = transaction { UserCodeService.createUser("${name}_other", "password", null) }
        val uncategorised = createLibraryManga("$name uncategorised", userId)
        val categorised = createLibraryManga("$name categorised", userId)
        val categoryId = Category.createCategory(userId, "$name category")
        CategoryManga.addMangaToCategory(userId, categorised, categoryId)
        val browsed = browsedManga("$name browsed")
        browsedManga("$name browsed with a row", userRow = userId)
        createLibraryManga("$name other user's", otherUser)
        return Library(userId, uncategorised, categorised, categoryId, browsed)
    }

    @Suppress("UNCHECKED_CAST")
    private fun ids(nodes: Any?): Set<Int> = (nodes as List<Map<String, Any?>>).map { it["id"] as Int }.toSet()

    @Test
    fun `library requests keep library series only`() {
        val lib = library("innerjoin_gql")

        val response =
            graphql(
                """
                query {
                    byFilter: mangas(filter: { inLibrary: { equalTo: true } }) { totalCount nodes { id } }
                    byCondition: mangas(condition: { inLibrary: true }) { totalCount nodes { id } }
                    withOr: mangas(filter: { or: [{ inLibrary: { equalTo: true } }, { title: { equalTo: "innerjoin_gql browsed" } }] }) {
                        nodes { id }
                    }
                    categories { nodes { id default mangas { totalCount nodes { id } } } }
                }
                """.trimIndent(),
                user = UserType.Admin(lib.userId),
            )

        response.assertNoErrors()
        val library = setOf(lib.uncategorised, lib.categorised)
        assertEquals(library, ids(response.dataPath("byFilter", "nodes")))
        assertEquals(2, response.dataPath("byFilter", "totalCount"))
        assertEquals(library, ids(response.dataPath("byCondition", "nodes")))
        assertEquals(2, response.dataPath("byCondition", "totalCount"))
        assertEquals(library + lib.browsed, ids(response.dataPath("withOr", "nodes")), "an or group lets browsed series through")

        @Suppress("UNCHECKED_CAST")
        val categories = response.dataPath("categories", "nodes") as List<Map<String, Any?>>
        val default = categories.single { it["default"] == true }["mangas"] as Map<String, Any?>
        val category = categories.single { it["default"] != true }["mangas"] as Map<String, Any?>
        assertEquals(setOf(lib.uncategorised), ids(default["nodes"]))
        assertEquals(1, default["totalCount"])
        assertEquals(setOf(lib.categorised), ids(category["nodes"]))
        assertEquals(1, category["totalCount"])
    }

    @Test
    fun `category sizes and lists keep library series only`() {
        val lib = library("innerjoin_impl")
        val defaultId = Category.getDefaultCategoryId(lib.userId)!!

        assertEquals(1, Category.getCategorySize(lib.userId, defaultId))
        assertEquals(1, Category.getCategorySize(lib.userId, lib.categoryId))
        assertEquals(listOf(lib.uncategorised), CategoryManga.getCategoryMangaList(lib.userId, defaultId).map { it.id })
        assertEquals(listOf(lib.categorised), CategoryManga.getCategoryMangaList(lib.userId, lib.categoryId).map { it.id })
        assertEquals(defaultId, Category.getCategoryList(lib.userId).first().id, "an uncategorised series shows the default category")
    }

    @Test
    fun `the uncategorised library count reads the user's rows only`() {
        // The plan text is H2 specific
        Assumptions.assumeTrue(serverConfig.databaseType.value == DatabaseType.H2)
        val lib = library("innerjoin_plan")
        repeat(30) { browsedManga("innerjoin_plan browsed $it") }

        val count = MangaUserTable.manga.count()
        val query = Category.uncategorizedLibrary(lib.userId, count)

        val plan = explain(query)
        assertFalse(Regex("\"PUBLIC\"\\.\"MANGA\"(?!USER)").containsMatchIn(plan), "the plan reads the series rows:\n$plan")
        assertEquals(1L, transaction { query.single()[count] })
    }

    @Test
    fun `a category's list reads its own series before any chapter`() {
        // The plan text is H2 specific
        Assumptions.assumeTrue(serverConfig.databaseType.value == DatabaseType.H2)
        val lib = library("innerjoin_category_plan")

        val plan =
            explain(
                transaction {
                    CategoryManga
                        .categoryLibraryWithChapters(lib.userId)
                        .select(MangaTable.id, ChapterTable.id.count())
                        .where { (CategoryMangaTable.user eq lib.userId) and (CategoryMangaTable.category eq lib.categoryId) }
                        .groupBy(MangaTable.id)
                },
            )

        val order = Regex("\"PUBLIC\"\\.\"(\\w+)\"").findAll(plan.substringAfter("FROM")).map { it.groupValues[1] }.toList()
        val chapters = order.indexOf("CHAPTER")
        assertTrue(order.indexOf("CATEGORYMANGA") in 0..<chapters, "chapters are read before the category is known:\n$plan")
        assertTrue(order.indexOf("MANGAUSER") in 0..<chapters, "chapters are read before the library is known:\n$plan")
    }

    private fun explain(query: Query): String =
        transaction {
            exec("EXPLAIN " + query.prepareSQL(this, prepared = false), explicitStatementType = StatementType.SELECT) { rs ->
                buildString { while (rs.next()) appendLine(rs.getString(1)) }
            }.orEmpty()
        }
}
