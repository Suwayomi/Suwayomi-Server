package suwayomi.tachidesk.global.impl.sync

import kotlinx.serialization.Serializable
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
            "manga=1-9,13-14,16-17,100-101,103-106,109,112;chapter=1-13;history=1-2",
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
        assertEquals("chapter=1-13", knownFieldsHeader(setOf("chapter", "future"), syncsCategories = true))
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
    }

    @Test
    fun `capabilities that cannot be read are not taken for a server without the feature`() {
        assertNull(knownFieldKinds("not json"))
        assertNull(knownFieldKinds("[]"))
        assertNull(knownFieldKinds("""{"features":"known-fields"}"""))
        assertNull(knownFieldKinds(""))
    }

    @Test
    fun `no header is sent when a model field has no number to list`() {
        assertNull(protoNumbersOf(Unnumbered.serializer().descriptor))
        assertNull(knownFieldsHeader(allKinds, syncsCategories = true, modelled = null))
    }

    @Test
    fun `tracking is left to the server, which may hold services this server cannot keep`() {
        val tracked = BackupManga(url = "/m", tracking = listOf(BackupTracking(syncId = 1, mediaId = 2)))
        val backup = Backup(backupManga = listOf(tracked))

        assertEquals(
            emptyList(),
            backup
                .withServerKeptFields(allKinds)
                .backupManga
                .single()
                .tracking,
        )
        assertEquals(backup, backup.withServerKeptFields(setOf("chapter")))
    }

    @Test
    fun `every date goes up, also for what the server has never stored`() {
        val chapter = BackupChapter(url = "/c", dateFetch = 1_600_000_000_000, dateUpload = 1_500_000_000_000)
        val backup = Backup(backupManga = listOf(BackupManga(url = "/m", dateAdded = 1_650_000_000_000, chapters = listOf(chapter))))

        assertEquals(backup, backup.withServerKeptFields(allKinds))
    }

    @Serializable
    private class Unnumbered(
        val field: Int = 0,
    )
}
