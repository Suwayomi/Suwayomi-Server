package suwayomi.tachidesk.global.impl.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupCategory
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupDeletedItem
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyncDeletionsProtoTest {
    @Serializable
    private class ServerItem(
        @ProtoNumber(1) val kind: String,
        @ProtoNumber(2) val key: String,
        @ProtoNumber(3) val seq: Long,
        @ProtoNumber(4) val at: Long,
    )

    @Serializable
    private class ServerAnswer(
        @ProtoNumber(2) val categories: List<BackupCategory>,
        @ProtoNumber(11000) val deletions: List<ServerItem>,
    )

    @Serializable
    private class BackupBeforeDeletions(
        @ProtoNumber(2) val categories: List<BackupCategory>,
    )

    @Test
    fun decodesTheDeletionsListOfAnAnswer() {
        val bytes =
            ProtoBuf.encodeToByteArray(
                ServerAnswer.serializer(),
                ServerAnswer(
                    categories = emptyList(),
                    deletions =
                        listOf(
                            ServerItem("manga", "1|/m", seq = 7, at = 1_700_000_000),
                            ServerItem("category", "uid:42", seq = 8, at = 0),
                        ),
                ),
            )

        val decoded = ProtoBuf.decodeFromByteArray(Backup.serializer(), bytes)

        assertEquals(
            listOf(
                BackupDeletedItem("manga", "1|/m", seq = 7, at = 1_700_000_000),
                BackupDeletedItem("category", "uid:42", seq = 8, at = 0),
            ),
            decoded.deletions,
        )
    }

    @Test
    fun anExportedBackupCarriesNoDeletionsField() {
        val categories = listOf(BackupCategory(name = "Reading", uid = 7))

        val exported = ProtoBuf.encodeToByteArray(Backup.serializer(), Backup(backupCategories = categories))

        assertContentEquals(
            ProtoBuf.encodeToByteArray(BackupBeforeDeletions.serializer(), BackupBeforeDeletions(categories)),
            exported,
        )
        assertTrue(Backup().deletions.isEmpty())
    }
}
