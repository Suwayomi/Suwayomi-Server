package suwayomi.tachidesk.global.impl.sync

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.manga.impl.Category
import suwayomi.tachidesk.manga.model.table.CategoryMangaTable
import suwayomi.tachidesk.manga.model.table.CategoryTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable

internal enum class CategoryDeletion {
    REMEMBER_FOR_SERVER,
    KNOWN_TO_SERVER,
}

internal fun removeCategories(
    userId: Int,
    categoryIds: List<Int>,
    deletion: CategoryDeletion,
) {
    if (categoryIds.isEmpty()) return
    transaction {
        val affectedManga =
            CategoryMangaTable
                .select(CategoryMangaTable.manga)
                .where { (CategoryMangaTable.category inList categoryIds) and (CategoryMangaTable.user eq userId) }
                .map { it[CategoryMangaTable.manga].value }
        val affected = (MangaUserTable.manga inList affectedManga) and (MangaUserTable.user eq userId)
        MangaUserTable.update({ affected }) { it[isSyncing] = true }
        CategoryTable.update({ CategoryTable.user eq userId }) { it[isSyncing] = true }

        when (deletion) {
            CategoryDeletion.REMEMBER_FOR_SERVER -> {
                categoryIds.forEach { Category.removeCategory(userId, it) }
            }

            CategoryDeletion.KNOWN_TO_SERVER -> {
                CategoryTable.deleteWhere { (CategoryTable.id inList categoryIds) and (CategoryTable.user eq userId) }
                Category.normalizeCategories(userId)
            }
        }

        MangaUserTable.update({ affected }) { it[isSyncing] = false }
        CategoryTable.update({ CategoryTable.user eq userId }) { it[isSyncing] = false }
    }
}
