package suwayomi.tachidesk.server.database.migration

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import de.neonew.exposed.migrations.helpers.SQLMigration
import suwayomi.tachidesk.server.database.migration.helpers.toSqlName

@Suppress("ClassName", "unused")
class M0072_GrantNsfwAccess : SQLMigration() {
    override val sql: String by lazy {
        val userAccountTable = "USERACCOUNT".toSqlName()
        val userPermissionsTable = "USERPERMISSIONS".toSqlName()
        val userCodeTable = "USERCODE".toSqlName()
        val userCodePermissionsTable = "USERCODEPERMISSIONS".toSqlName()

        """
        INSERT INTO $userPermissionsTable (USER_ID, PERMISSION)
        SELECT A.ID, 'ACCESS_NSFW' FROM $userAccountTable A
        WHERE NOT EXISTS (
            SELECT 1 FROM $userPermissionsTable P WHERE P.USER_ID = A.ID AND P.PERMISSION = 'ACCESS_NSFW'
        );

        INSERT INTO $userCodePermissionsTable (USER_CODE_ID, PERMISSION)
        SELECT C.ID, 'ACCESS_NSFW' FROM $userCodeTable C
        WHERE C.HAS_PERMISSIONS = TRUE AND C.CONSUMED_AT IS NULL
        AND NOT EXISTS (
            SELECT 1 FROM $userCodePermissionsTable P WHERE P.USER_CODE_ID = C.ID AND P.PERMISSION = 'ACCESS_NSFW'
        );
        """.trimIndent()
    }
}
