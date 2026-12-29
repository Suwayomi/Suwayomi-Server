package suwayomi.tachidesk.server.database.migration

import de.neonew.exposed.migrations.helpers.SQLMigration

@Suppress("ClassName", "unused")
class M0070_UserCodeUsernames : SQLMigration() {
    override val sql =
        """
        ALTER TABLE USERCODE DROP CONSTRAINT IF EXISTS FK_USERCODE_USER_ID__ID;
        ALTER TABLE USERCODE DROP CONSTRAINT IF EXISTS FK_USERCODE_CREATED_BY__ID;
        ALTER TABLE USERCODE ADD COLUMN IF NOT EXISTS CREATED_BY_USERNAME VARCHAR(64);
        UPDATE USERCODE SET CREATED_BY_USERNAME = (SELECT USERNAME FROM USERACCOUNT WHERE USERACCOUNT.ID = USERCODE.CREATED_BY) WHERE CREATED_BY_USERNAME IS NULL;
        """.trimIndent()
}
