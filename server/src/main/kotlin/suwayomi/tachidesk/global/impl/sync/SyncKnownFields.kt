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
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import java.security.MessageDigest

internal const val KNOWN_FIELDS_HEADER = "X-Sync-Known-Fields"
internal const val KNOWN_TRACKERS_HEADER = "X-Sync-Known-Trackers"

private const val KNOWN_FIELDS_FEATURE = "known-fields"
private const val KNOWN_TRACKERS_FEATURE = "known-trackers"
private const val KEEPS_UNSTATED_LISTS_FEATURE = "keeps-unstated-lists"
private const val MANGA_CATEGORIES_FIELD = 17
private const val MANGA_TRACKING_FIELD = 18

/**
 * A SyncYomi server keeps the stored value of a field this header leaves out whenever the upload leaves it out too,
 * so these are the fields an upload from here cannot speak for: tracking, of which this server holds only the
 * services it supports and which is listed only together with the trackers header, the initialized flag, which
 * it only ever sends when set, and its own meta, which a sync never carries.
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

/** Without the field numbers of the models no header can say what an upload stands for, so none is sent. */
internal val canNameFields: Boolean = modelledFields != null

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

internal class ServerFeatures(
    val keptKinds: Set<String>,
    val mergesTrackers: Boolean,
    val keepsUnstatedLists: Boolean = false,
)

/** Null when the answer cannot be read, which is not the same as a server without the features. */
internal fun serverFeatures(capabilities: String): ServerFeatures? {
    val parsed =
        try {
            capabilitiesJson.decodeFromString(CapabilitiesAnswer.serializer(), capabilities)
        } catch (_: IllegalArgumentException) {
            return null
        }
    return ServerFeatures(
        keptKinds = if (KNOWN_FIELDS_FEATURE in parsed.features) parsed.knownFields.kinds.toSet() else emptySet(),
        mergesTrackers = KNOWN_TRACKERS_FEATURE in parsed.features,
        keepsUnstatedLists = KEEPS_UNSTATED_LISTS_FEATURE in parsed.features,
    )
}

internal fun trackingBaselineId(
    host: String,
    apiKey: String,
    trackerIds: List<Int> = TrackerManager.services.map { it.id },
): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest("$host\n$apiKey\n${trackerIds.sorted().joinToString(",")}".toByteArray())
        .joinToString("") { "%02x".format(it) }

/** A tracker is listed whether or not the user is signed in to it, since its entries are stored either way. */
internal fun knownTrackersHeader(trackerIds: List<Int> = TrackerManager.services.map { it.id }): String = trackerIds.toSet().toRanges()

internal fun knownFieldsHeader(
    kinds: Set<String>,
    syncsCategories: Boolean,
    namesTrackers: Boolean = false,
    modelled: Map<String, Set<Int>>? = modelledFields,
): String? =
    modelled
        .orEmpty()
        .filterKeys { it in kinds }
        .map { (kind, fields) ->
            val left = fieldsLeftToTheServer.getValue(kind) + if (syncsCategories) emptySet() else setOf(MANGA_CATEGORIES_FIELD)
            val spokenFor = if (namesTrackers) setOf(MANGA_TRACKING_FIELD) else emptySet()
            "$kind=${(fields - (left - spokenFor)).toRanges()}"
        }.joinToString(";")
        .ifEmpty { null }

/** A server that does not merge tracking per tracker replaces it whole, so sending the part this server holds would drop the rest. */
internal fun Backup.withServerKeptFields(
    kinds: Set<String>,
    sendsTracking: Boolean = false,
): Backup = if ("manga" in kinds && !sendsTracking) copy(backupManga = backupManga.map { it.copy(tracking = emptyList()) }) else this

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
