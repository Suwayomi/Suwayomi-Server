package suwayomi.tachidesk.global.impl.sync

import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import kotlin.time.Duration.Companion.milliseconds

/**
 * Keeps only manga (and their chapters) modified at or after the last successful upload, which
 * is all a protocol v2 server needs. `last_modified_at` is in epoch seconds, set by the database
 * triggers.
 */
internal fun changedSince(
    mangas: List<BackupManga>,
    since: Long,
): List<BackupManga> =
    mangas
        .filter { it.lastModifiedAt >= since || it.chapters.any { c -> c.lastModifiedAt >= since } }
        .onEach { manga -> manga.chapters = manga.chapters.filter { it.lastModifiedAt >= since } }

internal fun hasNewerHistory(
    localLastReadAt: Map<String, Long>,
    remote: BackupManga,
): Boolean = remote.history.any { it.lastRead.milliseconds.inWholeSeconds > (localLastReadAt[it.url] ?: 0L) }

internal const val MANGA_KEY_SEPARATOR = '|'
internal const val CHAPTER_KEY_SEPARATOR = '\u001f'

internal fun mangaTombstoneKey(
    sourceId: Long,
    mangaUrl: String,
): String = "$sourceId$MANGA_KEY_SEPARATOR$mangaUrl"

/** Must match the SyncYomi server's chapter key byte for byte, or the server tombstones nothing. */
internal fun chapterTombstoneKey(
    sourceId: Long,
    mangaUrl: String,
    chapterUrl: String,
): String = "${mangaTombstoneKey(sourceId, mangaUrl)}$CHAPTER_KEY_SEPARATOR$chapterUrl"
