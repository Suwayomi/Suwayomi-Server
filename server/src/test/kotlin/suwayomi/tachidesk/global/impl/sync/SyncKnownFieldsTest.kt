package suwayomi.tachidesk.global.impl.sync

import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupTracking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncKnownFieldsTest {
    private val allKinds = setOf("manga", "chapter", "history")

    private fun listed(
        header: String,
        kind: String,
    ): Set<Int> =
        header
            .split(";")
            .single { it.startsWith("$kind=") }
            .substringAfter("=")
            .split(",")
            .flatMap { range -> (range.substringBefore("-").toInt()..range.substringAfter("-").toInt()) }
            .toSet()

    @Test
    fun `the header lists every modelled field except the ones an upload may leave to the server`() {
        assertEquals(
            "manga=1-9,14,16-17,100-101,103-106,109,112;chapter=1-6,9-13;history=1-2",
            knownFieldsHeader(allKinds, syncsCategories = true),
        )
    }

    @Test
    fun `the fields the server decides by are always listed`() {
        val header = knownFieldsHeader(allKinds, syncsCategories = false).orEmpty()

        assertTrue(listed(header, "manga").containsAll(setOf(1, 2, 106, 109)))
        assertTrue(listed(header, "chapter").containsAll(setOf(1, 11, 12)))
        assertTrue(listed(header, "history").containsAll(setOf(1, 2)))
    }

    @Test
    fun `categories are left to the server when they are not synced`() {
        val header = knownFieldsHeader(allKinds, syncsCategories = false).orEmpty()

        assertEquals(false, 17 in listed(header, "manga"))
    }

    @Test
    fun `only the kinds the server accepts are sent`() {
        assertEquals("chapter=1-6,9-13", knownFieldsHeader(setOf("chapter", "future"), syncsCategories = true))
        assertNull(knownFieldsHeader(emptySet(), syncsCategories = true))
        assertNull(knownFieldsHeader(setOf("future"), syncsCategories = true))
    }

    @Test
    fun `the kinds are read from the capabilities of a server with the feature`() {
        val capabilities = """{"version":2,"features":["parts","known-fields"],"knownFields":{"kinds":["manga","chapter"]},"more":1}"""

        assertEquals(setOf("manga", "chapter"), knownFieldKinds(capabilities))
        assertEquals(emptySet(), knownFieldKinds("""{"features":["parts"],"knownFields":{"kinds":["manga"]}}"""))
        assertEquals(emptySet(), knownFieldKinds("""{"features":["known-fields"]}"""))
        assertEquals(emptySet(), knownFieldKinds("{}"))
        assertEquals(emptySet(), knownFieldKinds("not json"))
    }

    @Test
    fun `dates stored in seconds are only uploaded for what was added or fetched here since the last upload`() {
        val lastPushedAt = 1_700_000_000L
        val old = BackupChapter(url = "/old", dateFetch = 1_600_000_000_000, dateUpload = 1_500_000_000_000)
        val new = BackupChapter(url = "/new", dateFetch = 1_700_000_005_000, dateUpload = 1_700_000_001_000)
        val backup =
            Backup(
                backupManga =
                    listOf(
                        BackupManga(url = "/synced", dateAdded = 1_650_000_000_000, chapters = listOf(old, new)),
                        BackupManga(url = "/added", dateAdded = 1_700_000_000_000),
                    ),
            )

        val upload = backup.withServerKeptFields(allKinds, lastPushedAt).backupManga

        assertEquals(listOf(0L, 1_700_000_000_000), upload.map { it.dateAdded })
        assertEquals(listOf(old.copy(dateFetch = 0, dateUpload = 0), new), upload.first().chapters)
        assertEquals(1_650_000_000_000, backup.backupManga.first().dateAdded)
        assertEquals(backup, backup.withServerKeptFields(setOf("history"), lastPushedAt))
        assertEquals(
            listOf(old, new),
            backup
                .withServerKeptFields(setOf("manga"), lastPushedAt)
                .backupManga
                .first()
                .chapters,
        )
    }

    @Test
    fun `tracking is left to the server, which may hold services this server cannot keep`() {
        val tracked = BackupManga(url = "/m", tracking = listOf(BackupTracking(syncId = 1, mediaId = 2)))
        val backup = Backup(backupManga = listOf(tracked))

        assertEquals(
            emptyList(),
            backup
                .withServerKeptFields(allKinds, lastPushedAt = 0)
                .backupManga
                .single()
                .tracking,
        )
        assertEquals(backup, backup.withServerKeptFields(setOf("chapter"), lastPushedAt = 0))
    }

    @Test
    fun `a first upload carries every date`() {
        val backup =
            Backup(backupManga = listOf(BackupManga(url = "/m", dateAdded = 5_000, chapters = listOf(BackupChapter(dateFetch = 7_000)))))

        assertEquals(backup, backup.withServerKeptFields(allKinds, lastPushedAt = 0))
    }
}
