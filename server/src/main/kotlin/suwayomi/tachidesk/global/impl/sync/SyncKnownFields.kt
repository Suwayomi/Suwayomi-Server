package suwayomi.tachidesk.global.impl.sync

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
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
 * so these are the fields an upload from here cannot speak for: tracking, of which this server holds only the
 * services it supports, the initialized flag, which it only ever sends when set, and its own meta, which a sync
 * never carries.
 */
private val fieldsLeftToTheServer =
    mapOf(
        "manga" to setOf(18, 111, 9000),
        "chapter" to setOf(9000),
        "history" to emptySet(),
    )

private val modelledFields: Map<String, Set<Int>>? =
    mapOf(
        "manga" to protoNumbersOf(BackupManga.serializer().descriptor),
        "chapter" to protoNumbersOf(BackupChapter.serializer().descriptor),
        "history" to protoNumbersOf(BackupHistory.serializer().descriptor),
    ).takeIf { null !in it.values }?.mapValues { it.value.orEmpty() }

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

/** Null when the answer cannot be read, which is not the same as a server without the feature. */
internal fun knownFieldKinds(capabilities: String): Set<String>? {
    val parsed =
        try {
            capabilitiesJson.decodeFromString(CapabilitiesAnswer.serializer(), capabilities)
        } catch (_: IllegalArgumentException) {
            return null
        }
    return if (KNOWN_FIELDS_FEATURE in parsed.features) parsed.knownFields.kinds.toSet() else emptySet()
}

internal fun knownFieldsHeader(
    kinds: Set<String>,
    syncsCategories: Boolean,
    modelled: Map<String, Set<Int>>? = modelledFields,
): String? =
    modelled
        .orEmpty()
        .filterKeys { it in kinds }
        .map { (kind, fields) ->
            val left = fieldsLeftToTheServer.getValue(kind) + if (syncsCategories) emptySet() else setOf(MANGA_CATEGORIES_FIELD)
            "$kind=${(fields - left).toRanges()}"
        }.joinToString(";")
        .ifEmpty { null }

/** The server replaces tracking whole, so sending the part this server holds would drop the rest. */
internal fun Backup.withServerKeptFields(kinds: Set<String>): Backup =
    if ("manga" in kinds) copy(backupManga = backupManga.map { it.copy(tracking = emptyList()) }) else this

@OptIn(ExperimentalSerializationApi::class)
internal fun protoNumbersOf(descriptor: SerialDescriptor): Set<Int>? {
    val numbers =
        (0 until descriptor.elementsCount).map { index ->
            descriptor
                .getElementAnnotations(index)
                .filterIsInstance<ProtoNumber>()
                .singleOrNull()
                ?.number ?: return null
        }
    return numbers.toSortedSet()
}

private fun Set<Int>.toRanges(): String =
    sorted()
        .fold(mutableListOf<IntRange>()) { ranges, field ->
            val last = ranges.lastOrNull()
            if (last != null && last.last + 1 == field) ranges[ranges.lastIndex] = last.first..field else ranges += field..field
            ranges
        }.joinToString(",") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }
