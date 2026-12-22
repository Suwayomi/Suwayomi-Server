package suwayomi.tachidesk.server.database.migration

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import de.neonew.exposed.migrations.Migration
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.vendors.currentDialectMetadata
import suwayomi.tachidesk.server.database.migration.helpers.toSqlName

@Suppress("ClassName", "unused")
class M0071_AddPrivateExtensions : Migration() {
    private object ExtensionTable : IntIdTable()

    private object UserAccountTable : IntIdTable()

    private object ExtensionUserTable : Table() {
        val extension = reference("extension", ExtensionTable, ReferenceOption.CASCADE)
        val user = reference("user_id", UserAccountTable, ReferenceOption.CASCADE)

        init {
            uniqueIndex(extension, user)
        }
    }

    override fun run() {
        with(TransactionManager.current()) {
            SchemaUtils.createStatements(ExtensionUserTable).forEach { exec(it) }
            exec(
                "ALTER TABLE ${"Extension".toSqlName()} " +
                    "ADD COLUMN IF NOT EXISTS ${"is_private".toSqlName()} BOOLEAN NOT NULL DEFAULT FALSE",
            )
            currentDialectMetadata.resetCaches()
        }
    }
}
