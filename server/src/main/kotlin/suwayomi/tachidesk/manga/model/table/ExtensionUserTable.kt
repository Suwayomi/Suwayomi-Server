package suwayomi.tachidesk.manga.model.table

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.core.or
import suwayomi.tachidesk.global.model.table.UserAccountTable

object ExtensionUserTable : Table() {
    val extension = reference("extension", ExtensionTable, ReferenceOption.CASCADE)
    val user = reference("user_id", UserAccountTable, ReferenceOption.CASCADE)

    init {
        uniqueIndex(extension, user)
    }
}

fun ExtensionTable.getWithUserData(userId: Int) =
    leftJoin(
        ExtensionUserTable,
        onColumn = { ExtensionTable.id },
        otherColumn = { ExtensionUserTable.extension },
        additionalConstraint = { ExtensionUserTable.user eq userId },
    )

fun ExtensionTable.isVisibleToUser(): Op<Boolean> = (ExtensionTable.isPrivate eq false) or ExtensionUserTable.user.isNotNull()

fun ExtensionTable.hasStoreListing(): Op<Boolean> =
    (
        ExtensionTable.storeIndexUrl.isNotNull() or
            ExtensionTable.apkUrl.isNotNull() or
            ExtensionTable.jarUrl.isNotNull()
    ) and (ExtensionTable.isObsolete eq false)
