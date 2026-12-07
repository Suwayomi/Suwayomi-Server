package suwayomi.tachidesk.global.impl.sync

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoNumber
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupHistory
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga

internal const val KNOWN_FIELDS_HEADER = "X-Sync-Known-Fields"

private const val KNOWN_FIELDS_FEATURE = "known-fields"
private const val MANGA_CATEGORIES_FIELD = 17

/**
 * A SyncYomi server keeps the stored value of a field this header leaves out whenever the upload leaves it out too,
 * so these are the fields this server holds only in part: dates it stores in seconds, tracking of services it does
 * not support, the initialized flag it derives itself, and its own meta that a sync never carries.
 */
private val fieldsLeftToTheServer =
    mapOf(
        "manga" to setOf(13, 18, 111, 9000),
        "chapter" to setOf(7, 8, 9000),
        "history" to emptySet(),
    )

private val modelledFields =
    mapOf(
        "manga" to BackupManga.serializer().descriptor.protoNumbers(),
        "chapter" to BackupChapter.serializer().descriptor.protoNumbers(),
        "history" to BackupHistory.serializer().descriptor.protoNumbers(),
    )

private val capabilitiesJson = Json { ignoreUnknownKeys = true }

@Serializable
private class CapabilitiesAnswer(
    val features: List<String> = emptyList(),
    val knownFields: KnownFields = KnownFields(),
)

@Serializable
private class KnownFields(
    val kinds: List<String> = emptyList(),
)

internal fun knownFieldKinds(capabilities: String): Set<String> {
    val parsed =
        try {
            capabilitiesJson.decodeFromString(CapabilitiesAnswer.serializer(), capabilities)
        } catch (_: SerializationException) {
            return emptySet()
        }
    return if (KNOWN_FIELDS_FEATURE in parsed.features) parsed.knownFields.kinds.toSet() else emptySet()
}

internal fun knownFieldsHeader(
    kinds: Set<String>,
    syncsCategories: Boolean,
): String? =
    modelledFields
        .filterKeys { it in kinds }
        .map { (kind, fields) ->
            val left = fieldsLeftToTheServer.getValue(kind) + if (syncsCategories) emptySet() else setOf(MANGA_CATEGORIES_FIELD)
            "$kind=${(fields - left).toRanges()}"
        }.joinToString(";")
        .ifEmpty { null }

/**
 * A date this server stores in seconds is the server's own unless the manga was added, or the chapter fetched, here
 * since the last upload, and the server replaces tracking whole, so sending the part this server holds would drop the rest.
 */
internal fun Backup.withServerKeptFields(
    kinds: Set<String>,
    lastPushedAt: Long,
): Backup {
    fun isFromHere(millis: Long) = millis / 1000 >= lastPushedAt
    val keepsManga = "manga" in kinds
    return copy(
        backupManga =
            backupManga.map { manga ->
                manga.copy(
                    dateAdded = if (!keepsManga || isFromHere(manga.dateAdded)) manga.dateAdded else 0,
                    tracking = if (keepsManga) emptyList() else manga.tracking,
                    chapters =
                        manga.chapters.map { chapter ->
                            if ("chapter" !in kinds ||
                                isFromHere(chapter.dateFetch)
                            ) {
                                chapter
                            } else {
                                chapter.copy(dateFetch = 0, dateUpload = 0)
                            }
                        },
                )
            },
    )
}

@OptIn(ExperimentalSerializationApi::class)
private fun SerialDescriptor.protoNumbers(): Set<Int> =
    (0 until elementsCount).mapTo(sortedSetOf()) { index ->
        getElementAnnotations(index).filterIsInstance<ProtoNumber>().single().number
    }

private fun Set<Int>.toRanges(): String =
    sorted()
        .fold(mutableListOf<IntRange>()) { ranges, field ->
            val last = ranges.lastOrNull()
            if (last != null && last.last + 1 == field) ranges[ranges.lastIndex] = last.first..field else ranges += field..field
            ranges
        }.joinToString(",") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }
