package suwayomi.tachidesk.global.impl.sync

import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.manga.impl.Chapter
import suwayomi.tachidesk.manga.impl.Library
import suwayomi.tachidesk.manga.impl.backup.BackupFlags
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupDeletedItem
import suwayomi.tachidesk.manga.model.table.CategoryTable
import suwayomi.tachidesk.manga.model.table.ChapterMetaTable
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.server.database.SQL_ID_CHUNK_SIZE

private const val CATEGORY_UID_PREFIX = "uid:"
private const val CATEGORY_NAME_PREFIX = "name:"

private val logger = KotlinLogging.logger {}

internal enum class TombstoneKind(
    val wire: String,
) {
    MANGA("manga"),
    CHAPTER("chapter"),
    HISTORY("history"),
    CATEGORY("category"),
}

internal data class MangaTombstone(
    val sourceId: Long,
    val mangaUrl: String,
    val at: Long,
)

internal data class ChapterTombstone(
    val sourceId: Long,
    val mangaUrl: String,
    val chapterUrl: String,
    val at: Long,
)

internal sealed interface CategoryIdentity {
    data class Uid(
        val uid: Long,
    ) : CategoryIdentity

    data class Name(
        val name: String,
    ) : CategoryIdentity
}

internal data class CategoryTombstone(
    val identity: CategoryIdentity,
    val at: Long,
)

internal class DeletionPlan(
    val manga: List<MangaTombstone>,
    val chapters: List<ChapterTombstone>,
    val history: List<ChapterTombstone>,
    val categories: List<CategoryTombstone>,
    val ignoredKinds: Set<String>,
)

internal fun deletionPlan(deletions: List<BackupDeletedItem>): DeletionPlan {
    val byKind = deletions.groupBy { item -> TombstoneKind.entries.firstOrNull { it.wire == item.kind } }
    val ignored = byKind[null].orEmpty().map { it.kind }.toSet()

    val manga = byKind[TombstoneKind.MANGA].orEmpty().mapNotNull(::mangaTombstoneOf)
    val chapters = byKind[TombstoneKind.CHAPTER].orEmpty().mapNotNull(::chapterTombstoneOf)
    val history = byKind[TombstoneKind.HISTORY].orEmpty().mapNotNull(::chapterTombstoneOf)
    val categories = byKind[TombstoneKind.CATEGORY].orEmpty().mapNotNull(::categoryTombstoneOf)

    val readable = manga.size + chapters.size + history.size + categories.size
    val unreadable = deletions.size - byKind[null].orEmpty().size - readable
    if (unreadable > 0) logger.warn { "Ignoring $unreadable tombstones with an unreadable key" }

    return DeletionPlan(manga, chapters, history, categories, ignored)
}

private fun mangaTombstoneOf(item: BackupDeletedItem): MangaTombstone? =
    mangaKeyOf(item.key)?.let { (sourceId, url) -> MangaTombstone(sourceId, url, item.at) }

private fun chapterTombstoneOf(item: BackupDeletedItem): ChapterTombstone? = chapterKeyOf(item.key, item.at)

private fun categoryTombstoneOf(item: BackupDeletedItem): CategoryTombstone? =
    categoryIdentityOf(item.key)?.let { CategoryTombstone(it, item.at) }

private fun mangaKeyOf(key: String): Pair<Long, String>? {
    val separator = key.indexOf(MANGA_KEY_SEPARATOR)
    if (separator <= 0 || separator == key.lastIndex) return null
    val sourceId = key.substring(0, separator).toLongOrNull() ?: return null
    return sourceId to key.substring(separator + 1)
}

private fun chapterKeyOf(
    key: String,
    at: Long,
): ChapterTombstone? {
    val separator = key.indexOf(CHAPTER_KEY_SEPARATOR)
    if (separator < 0 || separator == key.lastIndex) return null
    val (sourceId, mangaUrl) = mangaKeyOf(key.substring(0, separator)) ?: return null
    return ChapterTombstone(sourceId, mangaUrl, key.substring(separator + 1), at)
}

private fun categoryIdentityOf(key: String): CategoryIdentity? =
    when {
        key.startsWith(CATEGORY_UID_PREFIX) -> {
            key.removePrefix(CATEGORY_UID_PREFIX).toLongOrNull()?.let { CategoryIdentity.Uid(it) }
        }

        key.startsWith(CATEGORY_NAME_PREFIX) -> {
            key.removePrefix(CATEGORY_NAME_PREFIX).takeIf { it.isNotEmpty() }?.let { CategoryIdentity.Name(it) }
        }

        else -> {
            null
        }
    }

internal suspend fun applyDeletions(
    userId: Int,
    plan: DeletionPlan,
    flags: BackupFlags,
) {
    if (plan.ignoredKinds.isNotEmpty()) logger.debug { "Not applying tombstones of kinds ${plan.ignoredKinds.joinToString()}" }
    if (flags.includeManga) removeFromLibrary(userId, plan.manga)
    if (flags.includeChapters) deleteChapters(userId, plan.chapters)
    if (flags.includeHistory) clearHistory(userId, plan.history)
    if (flags.includeCategories) deleteCategories(userId, plan.categories)
}

private fun isOlderThan(
    tombstoneAt: Long,
    localChangeAt: Long,
): Boolean = tombstoneAt > 0 && localChangeAt > tombstoneAt

private fun removeFromLibrary(
    userId: Int,
    tombstones: List<MangaTombstone>,
) {
    tombstones.groupBy { it.sourceId }.forEach { (sourceId, items) ->
        val atByUrl = items.associate { it.mangaUrl to it.at }
        atByUrl.keys.chunked(SQL_ID_CHUNK_SIZE).forEach { urls ->
            val mangaIds =
                transaction {
                    MangaTable
                        .getWithUserData(userId)
                        .select(MangaTable.id, MangaTable.url, MangaUserTable.lastModifiedAt)
                        .where {
                            (MangaTable.sourceReference eq sourceId) and
                                (MangaTable.url inList urls) and
                                (MangaUserTable.inLibrary eq true)
                        }.filterNot { isOlderThan(atByUrl.getValue(it[MangaTable.url]), it[MangaUserTable.lastModifiedAt]) }
                        .map { it[MangaTable.id].value }
                }
            mangaIds.forEach { removeLeavingVersion(userId, it) }
        }
    }
}

private fun removeLeavingVersion(
    userId: Int,
    mangaId: Int,
) {
    val own = (MangaUserTable.manga eq mangaId) and (MangaUserTable.user eq userId)
    transaction { MangaUserTable.update({ own }) { it[isSyncing] = true } }
    try {
        Library.removeMangaFromLibrary(userId, mangaId)
    } finally {
        transaction { MangaUserTable.update({ own }) { it[isSyncing] = false } }
    }
}

private fun chaptersByManga(tombstones: List<ChapterTombstone>) = tombstones.groupBy { it.sourceId to it.mangaUrl }

private fun localChapters(
    userId: Int,
    mangaKey: Pair<Long, String>,
    tombstones: List<ChapterTombstone>,
    inLibraryOnly: Boolean,
) = transaction {
    val mangaId =
        MangaTable
            .getWithUserData(userId)
            .select(MangaTable.id)
            .where {
                (MangaTable.sourceReference eq mangaKey.first) and
                    (MangaTable.url eq mangaKey.second) and
                    (if (inLibraryOnly) MangaUserTable.inLibrary eq true else Op.TRUE)
            }.firstOrNull()
            ?.get(MangaTable.id)
            ?.value ?: return@transaction emptyList()
    val atByUrl = tombstones.associate { it.chapterUrl to it.at }
    atByUrl.keys.chunked(SQL_ID_CHUNK_SIZE).flatMap { urls ->
        ChapterTable
            .getWithUserData(userId)
            .selectAll()
            .where { (ChapterTable.manga eq mangaId) and (ChapterTable.url inList urls) }
            .map { LocalChapter(mangaId, it, atByUrl.getValue(it[ChapterTable.url])) }
    }
}

private class LocalChapter(
    val mangaId: Int,
    row: ResultRow,
    val tombstoneAt: Long,
) {
    val id: Int = row[ChapterTable.id].value
    val modifiedAt: Long = maxOf(row.getOrNull(ChapterUserTable.lastModifiedAt) ?: 0, row[ChapterTable.fetchedAt])
    val lastReadAt: Long = row.getOrNull(ChapterUserTable.lastReadAt) ?: 0
}

private suspend fun deleteChapters(
    userId: Int,
    tombstones: List<ChapterTombstone>,
) {
    chaptersByManga(tombstones).forEach { (mangaKey, items) ->
        val chapters =
            localChapters(userId, mangaKey, items, inLibraryOnly = true)
                .filterNot { isOlderThan(it.tombstoneAt, it.modifiedAt) }
        chapters.map { it.id }.chunked(SQL_ID_CHUNK_SIZE).forEach { chunk ->
            Chapter.deleteDownloadedChapters(userId, chunk)
            transaction {
                ChapterUserTable.deleteWhere { (ChapterUserTable.chapter inList chunk) and (ChapterUserTable.user eq userId) }
                deleteChaptersNobodyElseHolds(userId, chapters.first().mangaId, chunk)
            }
        }
    }
}

private fun deleteChaptersNobodyElseHolds(
    userId: Int,
    mangaId: Int,
    chapterIds: List<Int>,
) {
    val anotherUserKeepsManga =
        MangaUserTable.select(MangaUserTable.id).where {
            (MangaUserTable.manga eq mangaId) and (MangaUserTable.user neq userId) and (MangaUserTable.inLibrary eq true)
        }
    val anotherUserHoldsState =
        ChapterUserTable.select(ChapterUserTable.id).where {
            (ChapterUserTable.chapter eq ChapterTable.id) and (ChapterUserTable.user neq userId)
        }
    val anotherUserHoldsMeta =
        ChapterMetaTable.select(ChapterMetaTable.id).where {
            (ChapterMetaTable.ref eq ChapterTable.id) and (ChapterMetaTable.user neq userId)
        }
    ChapterTable.deleteWhere {
        (ChapterTable.id inList chapterIds) and
            notExists(anotherUserKeepsManga) and
            notExists(anotherUserHoldsState) and
            notExists(anotherUserHoldsMeta)
    }
}

private fun clearHistory(
    userId: Int,
    tombstones: List<ChapterTombstone>,
) {
    chaptersByManga(tombstones).forEach { (mangaKey, items) ->
        val ids =
            localChapters(userId, mangaKey, items, inLibraryOnly = false)
                .filter { it.lastReadAt > 0 && !isOlderThan(it.tombstoneAt, it.lastReadAt) }
                .map { it.id }
        ids.chunked(SQL_ID_CHUNK_SIZE).forEach { chunk ->
            transaction {
                ChapterUserTable.update({ (ChapterUserTable.chapter inList chunk) and (ChapterUserTable.user eq userId) }) {
                    it[lastReadAt] = 0
                }
            }
        }
    }
}

private fun deleteCategories(
    userId: Int,
    tombstones: List<CategoryTombstone>,
) {
    if (tombstones.isEmpty()) return
    val local =
        transaction {
            CategoryTable
                .selectAll()
                .where { (CategoryTable.user eq userId) and (CategoryTable.isDefaultCategory eq false) }
                .toList()
        }
    val doomed =
        tombstones
            .mapNotNull { tombstone ->
                local.firstOrNull { row ->
                    when (val identity = tombstone.identity) {
                        is CategoryIdentity.Uid -> row[CategoryTable.uid] == identity.uid
                        is CategoryIdentity.Name -> row[CategoryTable.name] == identity.name
                    } && !isOlderThan(tombstone.at, row[CategoryTable.lastModifiedAt])
                }
            }.map { it[CategoryTable.id].value }
            .distinct()
    removeCategories(userId, doomed, CategoryDeletion.KNOWN_TO_SERVER)
}
