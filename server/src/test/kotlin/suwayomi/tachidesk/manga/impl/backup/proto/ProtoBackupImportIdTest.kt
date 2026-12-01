package suwayomi.tachidesk.manga.impl.backup.proto

import suwayomi.tachidesk.manga.impl.backup.BackupFlags
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProtoBackupImportIdTest : ApplicationTest() {
    private val nothing =
        BackupFlags(
            includeManga = false,
            includeCategories = false,
            includeChapters = false,
            includeTracking = false,
            includeHistory = false,
            includeClientData = false,
            includeServerSettings = false,
            includeUserSettings = false,
        )

    private fun isFinished(id: String) =
        ProtoBackupImport.getRestoreState(id).let {
            it == ProtoBackupImport.BackupRestoreState.Success || it == ProtoBackupImport.BackupRestoreState.Failure
        }

    @Test
    fun `restores queued back to back get different ids`() {
        val ids = (1..20).map { ProtoBackupImport.restore(1, Backup(), nothing) }

        val deadline = System.currentTimeMillis() + 20_000
        while (!ids.all(::isFinished) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }

        assertEquals(20, ids.toSet().size)
        assertTrue(ids.all(::isFinished))
    }
}
