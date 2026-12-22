package suwayomi.tachidesk.manga.impl.extension

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.server.primitives.inIds
import suwayomi.tachidesk.manga.model.dataclass.ContentWarning
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.ExtensionUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.server.user.ForbiddenException
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.hasPermission

object ExtensionVisibility {
    private fun isRestricted(userId: Int): Boolean = !hasPermission(userId, UserPermission.ACCESS_NSFW)

    private fun visibleSourceIds() =
        SourceTable.select(SourceTable.id).where { SourceTable.contentWarning less ContentWarning.MIXED.ordinal }

    fun extensionOp(userId: Int): Op<Boolean> {
        if (hasPermission(userId, UserPermission.VIEW_PRIVATE_EXTENSIONS)) return Op.TRUE
        val holds = ExtensionUserTable.select(ExtensionUserTable.extension).where { ExtensionUserTable.user eq userId }
        return (ExtensionTable.isPrivate eq false) or (ExtensionTable.id inSubQuery holds)
    }

    fun ratingOp(userId: Int): Op<Boolean> =
        if (isRestricted(userId)) ExtensionTable.contentWarning less ContentWarning.MIXED.ordinal else Op.TRUE

    fun sourceRatingOp(userId: Int): Op<Boolean> =
        if (isRestricted(userId)) SourceTable.contentWarning less ContentWarning.MIXED.ordinal else Op.TRUE

    fun sourceOp(userId: Int): Op<Boolean> {
        val visible = ExtensionTable.select(ExtensionTable.id).where { extensionOp(userId) }
        return (SourceTable.extension inSubQuery visible) and sourceRatingOp(userId)
    }

    // Uninstalled sources have no rating, so restricted accounts cannot see their series.
    fun mangaOp(userId: Int): Op<Boolean> =
        if (isRestricted(userId)) {
            MangaTable.sourceReference inSubQuery visibleSourceIds()
        } else {
            Op.TRUE
        }

    fun visibleMangaIds(
        userId: Int,
        mangaIds: Collection<Int>,
    ): Set<Int> {
        if (!isRestricted(userId)) return mangaIds.toSet()
        return transaction {
            MangaTable
                .select(MangaTable.id)
                .where { (MangaTable.id inIds mangaIds) and (MangaTable.sourceReference inSubQuery visibleSourceIds()) }
                .map { it[MangaTable.id].value }
                .toSet()
        }
    }

    fun canSeeSource(
        userId: Int,
        sourceId: Long,
    ): Boolean =
        transaction {
            val restricted = isRestricted(userId)
            val source =
                SourceTable
                    .select(SourceTable.extension, SourceTable.contentWarning)
                    .where { SourceTable.id eq sourceId }
                    .firstOrNull() ?: return@transaction !restricted
            if (restricted && source[SourceTable.contentWarning] >= ContentWarning.MIXED.ordinal) return@transaction false
            ExtensionTable
                .select(ExtensionTable.id)
                .where { (ExtensionTable.id eq source[SourceTable.extension].value) and extensionOp(userId) }
                .count() > 0
        }

    fun canSeeExtensionRating(
        userId: Int,
        pkgName: String,
    ): Boolean =
        transaction {
            !ExtensionTable
                .selectAll()
                .where { (ExtensionTable.pkgName eq pkgName) and not(ratingOp(userId)) }
                .any()
        }

    private fun requireVisible(
        userId: Int,
        ids: Collection<Int>,
        table: IdTable<Int>,
        visibleOp: () -> Op<Boolean>,
    ) {
        if (ids.isEmpty() || !isRestricted(userId)) return
        transaction {
            val hidden =
                table
                    .selectAll()
                    .where { table.id inIds ids }
                    .andWhere { not(visibleOp()) }
                    .any()
            if (hidden) throw ForbiddenException()
        }
    }

    fun requireManga(
        userId: Int,
        mangaIds: Collection<Int>,
    ) = requireVisible(userId, mangaIds, MangaTable) { mangaOp(userId) }

    private fun seriesVisibleOp(
        userId: Int,
        seriesId: Column<EntityID<Int>>,
    ): Op<Boolean> =
        if (isRestricted(userId)) {
            exists(
                MangaTable
                    .select(MangaTable.id)
                    .where { (MangaTable.id eq seriesId) and (MangaTable.sourceReference inSubQuery visibleSourceIds()) },
            )
        } else {
            Op.TRUE
        }

    fun chapterOp(userId: Int): Op<Boolean> = seriesVisibleOp(userId, ChapterTable.manga)

    fun requireChapters(
        userId: Int,
        chapterIds: Collection<Int>,
    ) = requireVisible(userId, chapterIds, ChapterTable) { chapterOp(userId) }

    fun trackRecordOp(userId: Int): Op<Boolean> = seriesVisibleOp(userId, TrackRecordTable.mangaId)

    fun requireTrackRecords(
        userId: Int,
        recordIds: Collection<Int>,
    ) = requireVisible(userId, recordIds, TrackRecordTable) { trackRecordOp(userId) }
}
