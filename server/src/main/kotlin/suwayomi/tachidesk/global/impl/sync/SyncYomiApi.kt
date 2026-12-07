package suwayomi.tachidesk.global.impl.sync

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.PUT
import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.http.HttpStatus
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import kotlin.time.Duration.Companion.seconds

internal const val PAYLOAD_TOO_LARGE_MESSAGE =
    "The upload is larger than the server's limit. Raise syncMaxBodySizeMB on the server."
internal const val ANSWER_TOO_LARGE_MESSAGE =
    "The answer of the sync server is too large to read."
internal const val REDIRECT_MESSAGE =
    "The sync server address redirects elsewhere. Enter the final address of the server in the sync settings."
internal const val INVALID_HEADER_MESSAGE =
    "The sync API key has a character that cannot be sent. Enter the API key again."

private val CAPABILITIES_CALL_TIMEOUT = 60.seconds
private val EVENT_CALL_TIMEOUT = 10.seconds
private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

internal class SyncYomiException(
    message: String?,
    val code: Int? = null,
) : Exception(message)

internal class MergeRequest(
    val backup: Backup,
    val cursor: Long,
    val full: Boolean,
    val deletedCategories: Set<String> = emptySet(),
    val knownFields: String? = null,
    val knownTrackers: String? = null,
)

internal class MergeAnswer(
    val backup: Backup,
    val cursor: Long,
    val changed: Boolean,
    val fullRequested: Boolean,
)

internal data class Capabilities(
    val supportsV2: Boolean,
)

@Serializable
private data class DeletedChapters(
    val deletedChapters: List<String>,
)

internal class SyncYomiApi(
    private val http: RetryingHttp,
    private val host: String,
    apiKey: String,
    private val deviceId: String,
    private val deviceName: String,
    private val json: Json,
    private val protoBuf: ProtoBuf = ProtoBuf,
) {
    private val logger = KotlinLogging.logger {}

    private val apiKey = apiKey.trim()

    suspend fun capabilities(): Capabilities {
        val answer =
            http.send(
                GET(url = "$host/api/sync/v2/capabilities", headers = baseHeaders().build()),
                CAPABILITIES_CALL_TIMEOUT,
                truncateAt = BODY_LIMIT_BYTES,
            )
        return when {
            answer.code == HttpStatus.OK.code -> Capabilities(supportsV2 = true)
            answer.code == HttpStatus.NOT_FOUND.code -> Capabilities(supportsV2 = false)
            answer.isRedirect -> throw SyncYomiException(REDIRECT_MESSAGE, answer.code)
            else -> throw SyncYomiException("Failed to probe server capabilities: ${answer.code}", answer.code)
        }
    }

    /** Null when the answer cannot be read, which is not the same as a server without the features. */
    suspend fun features(): ServerFeatures? {
        val answer =
            http.send(
                GET(url = "$host/api/sync/v2/capabilities", headers = baseHeaders().build()),
                CAPABILITIES_CALL_TIMEOUT,
                truncateAt = BODY_LIMIT_BYTES + 1,
            )
        return when (answer.code) {
            HttpStatus.OK.code -> answer.takeUnless { it.body.size > BODY_LIMIT_BYTES }?.text()?.let(::serverFeatures)
            HttpStatus.NOT_FOUND.code -> ServerFeatures(emptySet(), mergesTrackers = false)
            else -> null
        }
    }

    suspend fun postDeletedChapters(keys: Collection<String>): HttpAnswer {
        val body = json.encodeToString(DeletedChapters.serializer(), DeletedChapters(keys.toList()))
        return http.send(
            POST(
                url = "$host/api/sync/v2/deletions",
                headers = baseHeaders().build(),
                body = body.toRequestBody(JSON_MEDIA_TYPE),
            ),
            truncateAt = BODY_LIMIT_BYTES,
        )
    }

    suspend fun pullContent(ifNoneMatch: String): HttpAnswer {
        val headers = baseHeaders()
        if (ifNoneMatch.isNotEmpty()) headers.add("If-None-Match", ifNoneMatch)
        return notRedirected(http.sendOnce(GET(url = "$host/api/sync/content", headers = headers.build())))
    }

    suspend fun pushContent(
        body: BackupRequestBody,
        ifMatch: String,
    ): HttpAnswer {
        val headers = baseHeaders().add("Content-Encoding", "gzip")
        if (ifMatch.isNotEmpty()) headers.add("If-Match", ifMatch)
        return notRedirected(http.sendOnce(PUT(url = "$host/api/sync/content", headers = headers.build(), body = body)))
    }

    suspend fun postEvent(jsonBody: String) {
        http.sendOnce(
            POST(
                url = "$host/api/sync/event",
                headers = baseHeaders().build(),
                body = jsonBody.toRequestBody(JSON_MEDIA_TYPE),
            ),
            EVENT_CALL_TIMEOUT,
            truncateAt = BODY_LIMIT_BYTES,
        )
    }

    suspend fun merge(
        request: MergeRequest,
        onHeaders: (() -> Unit)? = null,
    ): MergeAnswer {
        val headers =
            baseHeaders()
                .add("X-Sync-Cursor", request.cursor.toString())
                .add("X-Sync-Full", request.full.toString())
                .add("Content-Encoding", "gzip")
        if (request.deletedCategories.isNotEmpty()) {
            headers.add("X-Sync-Deleted-Categories", request.deletedCategories.joinToString(","))
        }
        request.knownFields?.let { headers.add(KNOWN_FIELDS_HEADER, it) }
        request.knownTrackers?.let { headers.add(KNOWN_TRACKERS_HEADER, it) }

        val answer =
            http.send(
                POST(
                    url = "$host/api/sync/v2/merge",
                    headers = headers.build(),
                    body = BackupRequestBody(request.backup, protoBuf, gzip = true),
                ),
                onHeaders = onHeaders,
            )
        if (!answer.isSuccessful) throw rejection(answer)

        return MergeAnswer(
            backup = decodeAnswer(answer.body),
            cursor = answer.headers["X-Sync-Cursor"]?.toLongOrNull() ?: throw SyncYomiException("Missing X-Sync-Cursor"),
            changed = answer.headers["X-Sync-Changed"]?.toBoolean() ?: true,
            fullRequested = answer.headers["X-Sync-Full-Requested"]?.toBoolean() ?: false,
        )
    }

    private fun decodeAnswer(bytes: ByteArray): Backup =
        try {
            protoBuf.decodeFromByteArray(Backup.serializer(), bytes)
        } catch (e: SerializationException) {
            logger.error(e) { "Bad content responded from server" }
            throw SyncYomiException("Bad content responded from server")
        }

    private fun rejection(answer: HttpAnswer): SyncYomiException {
        logger.error { "SyncError (${answer.code}): ${answer.text()}" }
        return when {
            answer.code == HttpStatus.CONTENT_TOO_LARGE.code -> {
                SyncYomiException(
                    PAYLOAD_TOO_LARGE_MESSAGE,
                    HttpStatus.CONTENT_TOO_LARGE.code,
                )
            }

            answer.isRedirect -> {
                SyncYomiException(REDIRECT_MESSAGE, answer.code)
            }

            else -> {
                SyncYomiException("Failed to sync: ${answer.code} ${answer.preview()}", answer.code)
            }
        }
    }

    private fun notRedirected(answer: HttpAnswer): HttpAnswer {
        if (answer.isRedirect) throw SyncYomiException(REDIRECT_MESSAGE, answer.code)
        return answer
    }

    private fun baseHeaders(): Headers.Builder =
        try {
            Headers
                .Builder()
                .add("X-API-Token", apiKey)
                .add("X-Device-ID", deviceId)
                .add("X-Device-Name", deviceName)
        } catch (_: IllegalArgumentException) {
            throw SyncYomiException(INVALID_HEADER_MESSAGE)
        }
}
