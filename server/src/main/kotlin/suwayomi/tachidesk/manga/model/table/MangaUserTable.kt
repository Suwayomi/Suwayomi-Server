package suwayomi.tachidesk.manga.model.table

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.leftJoin
import suwayomi.tachidesk.global.model.table.UserAccountTable

object MangaUserTable : IntIdTable() {
    val manga = reference("manga", MangaTable, ReferenceOption.CASCADE)
    val user = reference("user_id", UserAccountTable, ReferenceOption.CASCADE)
    val inLibrary = bool("in_library").default(false)
    val inLibraryAt = long("in_library_at").default(0)

    // Tachiyomi reader/chapter-list bitmasks, passthrough for sync
    val viewer = integer("viewer").default(0)
    val viewerFlags = integer("viewer_flags").nullable()
    val chapterFlags = integer("chapter_flags").default(0)

    // syncyomi
    val version = long("version").default(0)
    val isSyncing = bool("is_syncing").default(false)
    val lastModifiedAt = long("last_modified_at").default(0)

    init {
        uniqueIndex(manga, user)
    }
}

fun MangaTable.getWithUserData(userId: Int) =
    leftJoin(
        MangaUserTable,
        onColumn = { MangaTable.id },
        otherColumn = { MangaUserTable.manga },
        additionalConstraint = { MangaUserTable.user eq userId },
    )

/**
 * The user's library series with their user data, for queries that keep library series only.
 *
 * The join starts from the user's rows and is inner, so H2 reaches the library through them instead of
 * scanning every series ever browsed and checking each one's row. H2 keeps the written join order once
 * an outer join follows, so join further tables after this one, and start from a more selective inner
 * join (such as a category's rows) when there is one.
 */
fun MangaTable.getLibraryWithUserData(userId: Int) =
    MangaUserTable.innerJoin(
        MangaTable,
        onColumn = { MangaUserTable.manga },
        otherColumn = { MangaTable.id },
        additionalConstraint = { (MangaUserTable.user eq userId) and (MangaUserTable.inLibrary eq true) },
    )
