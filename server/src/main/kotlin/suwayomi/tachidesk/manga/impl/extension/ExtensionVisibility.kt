package suwayomi.tachidesk.manga.impl.extension

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inSubQuery
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.ExtensionUserTable
import suwayomi.tachidesk.manga.model.table.SourceTable
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.hasPermission

object ExtensionVisibility {
    fun extensionOp(userId: Int): Op<Boolean> {
        if (hasPermission(userId, UserPermission.VIEW_PRIVATE_EXTENSIONS)) return Op.TRUE
        val holds = ExtensionUserTable.select(ExtensionUserTable.extension).where { ExtensionUserTable.user eq userId }
        return (ExtensionTable.isPrivate eq false) or (ExtensionTable.id inSubQuery holds)
    }

    fun sourceOp(userId: Int): Op<Boolean> {
        val visible = ExtensionTable.select(ExtensionTable.id).where { extensionOp(userId) }
        return SourceTable.extension inSubQuery visible
    }

    fun canSeeSource(
        userId: Int,
        sourceId: Long,
    ): Boolean =
        transaction {
            val extension =
                SourceTable
                    .select(SourceTable.extension)
                    .where { SourceTable.id eq sourceId }
                    .firstOrNull()
                    ?.get(SourceTable.extension) ?: return@transaction true
            ExtensionTable
                .select(ExtensionTable.id)
                .where { (ExtensionTable.id eq extension.value) and extensionOp(userId) }
                .count() > 0
        }
}
