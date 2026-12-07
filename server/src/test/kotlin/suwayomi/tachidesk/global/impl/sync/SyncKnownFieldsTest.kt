package suwayomi.tachidesk.global.impl.sync

import kotlinx.serialization.Serializable
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupTracking
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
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

        assertEquals(setOf("manga", "chapter"), serverFeatures(capabilities)?.keptKinds)
        assertEquals(emptySet(), serverFeatures("""{"features":["parts"],"knownFields":{"kinds":["manga"]}}""")?.keptKinds)
        assertEquals(emptySet(), serverFeatures("""{"features":["known-fields"]}""")?.keptKinds)
        assertEquals(emptySet(), serverFeatures("{}")?.keptKinds)
    }

    @Test
    fun `capabilities that cannot be read are not taken for a server without the feature`() {
        assertNull(serverFeatures("not json")?.keptKinds)
        assertNull(serverFeatures("[]")?.keptKinds)
        assertNull(serverFeatures("""{"features":"known-fields"}""")?.keptKinds)
        assertNull(serverFeatures("")?.keptKinds)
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

    @Test
    fun `the trackers header lists every tracker this server can store`() {
        assertEquals("1-5,7,11", knownTrackersHeader())
        assertEquals("2,4-5", knownTrackersHeader(listOf(5, 2, 4)))
        assertEquals(TrackerManager.services.map { it.id }.sorted(), listOf(1, 2, 3, 4, 5, 7, 11))
    }

    @Test
    fun `a server that merges tracking per tracker is read from its capabilities`() {
        val both = serverFeatures("""{"features":["known-fields","known-trackers"],"knownFields":{"kinds":["manga"]}}""")
        val fieldsOnly = serverFeatures("""{"features":["known-fields"],"knownFields":{"kinds":["manga"]}}""")

        assertEquals(setOf("manga") to true, both?.let { it.keptKinds to it.mergesTrackers })
        assertEquals(setOf("manga") to false, fieldsOnly?.let { it.keptKinds to it.mergesTrackers })
        assertEquals(emptySet<String>() to false, serverFeatures("{}")?.let { it.keptKinds to it.mergesTrackers })
        assertNull(serverFeatures("not json"))
    }

    @Test
    fun `tracking is listed as known only when the trackers are named, so unlinking the last one is seen`() {
        assertEquals(
            "manga=1-9,13-14,16-18,100-101,103-106,109,112;chapter=1-13;history=1-2",
            knownFieldsHeader(allKinds, syncsCategories = true, namesTrackers = true),
        )
        assertEquals(false, knownFieldsHeader(allKinds, syncsCategories = true).orEmpty().contains("16-18"))
    }

    @Test
    fun `tracking goes up whole to a server that merges it per tracker`() {
        val tracked = BackupManga(url = "/m", tracking = listOf(BackupTracking(syncId = 1, mediaId = 2)))
        val backup = Backup(backupManga = listOf(tracked))

        assertEquals(backup, backup.withServerKeptFields(allKinds, sendsTracking = true))
    }

    @Serializable
    private class Unnumbered(
        val field: Int = 0,
    )
}
