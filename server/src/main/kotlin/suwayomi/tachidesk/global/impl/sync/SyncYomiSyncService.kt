package suwayomi.tachidesk.global.impl.sync

import android.app.Application
import android.content.Context
import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.http.HttpStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.manga.impl.backup.proto.SyncTracking
import suwayomi.tachidesk.manga.impl.backup.proto.models.Backup
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupCategory
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupChapter
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupManga
import suwayomi.tachidesk.manga.impl.backup.proto.models.BackupSource
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.userSettings
import suwayomi.tachidesk.server.settings.value
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.io.IOException
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

object SyncYomiSyncService {
    private val syncPreferences = Injekt.get<Application>().getSharedPreferences("sync", Context.MODE_PRIVATE)

    private val logger = KotlinLogging.logger {}

    private var http = defaultHttp()

    private val json: Json by injectLazy()

    @Serializable
    private data class SyncEvent(
        val event: SyncEventStatus,
        val device_id: String? = null,
        val device_Name: String? = null,
        val message: String? = null,
    )

    data class SyncResult(
        val backup: Backup?,
        val changed: Boolean,
        val protocolV2: Boolean,
        val tracking: SyncTracking = SyncTracking.RECEIVE,
        val namesTrackers: Boolean = false,
        val trackingBaseline: String? = null,
    )

    private const val DEVICE_NAME = "Suwayomi Server"
    private const val PREF_DEVICE_ID = "device_id"
    private const val PREF_CURSOR = "sync_cursor"
    private const val PREF_FULL_REQUESTED = "full_sync_requested"
    private const val PREF_LAST_FULL_SYNC = "last_full_sync"
    private const val PREF_PENDING_DELETED_CATEGORIES = "pending_deleted_category_uids"
    private const val PREF_PENDING_DELETED_CHAPTERS = "pending_deleted_chapter_keys"
    private const val PREF_TRACKING_BASELINE = "tracking_baseline"
    private const val PREF_TRACKING_BASELINE_ASKED = "tracking_baseline_asked"
    private const val PREF_KEPT_KINDS = "known_field_kinds"
    private const val PREF_MERGES_TRACKERS = "server_merges_trackers"
    private const val PREF_KEEPS_UNSTATED_LISTS = "server_keeps_unstated_lists"
    private const val PREF_KEPT_KINDS_HOST = "known_field_kinds_host"
    private const val PREF_V2_PROBED_HOST = "v2_probed_host"
    private const val PREF_V2_SUPPORTED = "server_supports_v2"
    private val fullSyncInterval = 7.days
    private val pendingDeletionsLock = Any()

    @Serializable
    private enum class SyncEventStatus {
        SYNC_STARTED,
        SYNC_SUCCESS,
        SYNC_FAILED,
        SYNC_ERROR,
        SYNC_CANCELLED,
    }

    suspend fun doSync(
        userId: Int,
        syncData: SyncData,
        full: Boolean,
        startDate: Instant,
        setSyncState: (SyncManager.SyncState) -> Unit,
    ): SyncResult {
        reportSyncEvent(userId, SyncEventStatus.SYNC_STARTED)

        return try {
            if (supportsV2(userId)) {
                doSyncV2(userId, syncData, full, startDate, setSyncState)
            } else {
                doSyncV1(userId, syncData, startDate, setSyncState)
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                reportSyncEvent(userId, SyncEventStatus.SYNC_CANCELLED, e.message)
                throw e
            }
            logger.error { "Error syncing: ${e.message}" }
            reportSyncEvent(userId, SyncEventStatus.SYNC_ERROR, e.message)
            throw e
        } catch (e: OutOfMemoryError) {
            logger.error { "Out of memory while syncing" }
            reportSyncEvent(userId, SyncEventStatus.SYNC_ERROR, "OutOfMemoryError")
            throw e
        }
    }

    private suspend fun doSyncV1(
        userId: Int,
        syncData: SyncData,
        startDate: Instant,
        setSyncState: (SyncManager.SyncState) -> Unit,
    ): SyncResult {
        setSyncState(SyncManager.SyncState.Downloading(startDate))
        val (remoteData, etag) = pullSyncData(userId)

        val finalSyncData =
            if (remoteData != null) {
                require(etag.isNotEmpty()) { "ETag should never be empty if remote data is not null" }
                logger.debug { "Try update remote data with ETag($etag)" }
                setSyncState(SyncManager.SyncState.Merging(startDate))
                mergeSyncData(userId, syncData, remoteData)
            } else {
                // init or overwrite remote data
                logger.debug { "Try overwrite remote data with ETag($etag)" }
                syncData
            }

        if (finalSyncData.backup != null) {
            setSyncState(SyncManager.SyncState.Uploading(startDate))
        }

        val success = pushSyncData(userId, finalSyncData, etag)
        if (success) {
            reportSyncEvent(userId, SyncEventStatus.SYNC_SUCCESS)
        } else {
            reportSyncEvent(userId, SyncEventStatus.SYNC_FAILED, "Failed to push sync data")
        }

        return SyncResult(finalSyncData.backup, changed = remoteData != null, protocolV2 = false)
    }

    // Protocol v2: the server merges; we upload what changed and restore what comes back.
    private suspend fun doSyncV2(
        userId: Int,
        syncData: SyncData,
        full: Boolean,
        startDate: Instant,
        setSyncState: (SyncManager.SyncState) -> Unit,
    ): SyncResult {
        val backup = syncData.backup ?: return SyncResult(null, changed = false, protocolV2 = true)
        val host = userConfig.syncYomiHost.value(userId)
        val apiKey = userConfig.syncYomiApiKey.value(userId)
        val api = api(userId)

        submitDeletedChapters(userId, api)

        val pendingDeleted = pendingDeletedCategories(userId)
        val features = featuresOfServer(userId, host, api)
        val baseline = trackingBaselineId(host, apiKey)
        val wantsTrackers = features.mergesTrackers && syncData.includesTracking && canNameFields
        val holdsBaseline = wantsTrackers && holdsTrackingBaseline(userId, baseline)
        val namesTrackers = holdsBaseline && !syncData.addsManga
        if (!syncData.includesTracking || (holdsBaseline && syncData.addsManga)) dropTrackingBaseline(userId)
        val pullsBaseline = wantsTrackers && !holdsBaseline && full
        val knownFields = knownFieldsHeader(features.keptKinds, userConfig.syncDataCategories.value(userId), namesTrackers)
        val upload = if (knownFields != null) backup.withServerKeptFields(features.keptKinds, namesTrackers) else backup

        setSyncState(SyncManager.SyncState.Uploading(startDate))
        val answer =
            try {
                api.merge(
                    MergeRequest(
                        upload,
                        syncCursor(userId),
                        full,
                        deletedCategories = pendingDeleted,
                        knownFields = knownFields,
                        knownTrackers = if (namesTrackers) knownTrackersHeader() else null,
                    ),
                    onHeaders = { setSyncState(SyncManager.SyncState.Downloading(startDate)) },
                )
            } catch (e: SyncYomiException) {
                reportSyncEvent(userId, SyncEventStatus.SYNC_FAILED, e.code?.let { "Server answered $it" } ?: e.message)
                throw e
            }

        syncPreferences
            .edit()
            .putLong("${PREF_CURSOR}_$userId", answer.cursor)
            .putBoolean("${PREF_FULL_REQUESTED}_$userId", answer.fullRequested)
            .apply()
        synchronized(pendingDeletionsLock) {
            syncPreferences
                .edit()
                .putStringSet("${PREF_PENDING_DELETED_CATEGORIES}_$userId", pendingDeletedCategories(userId) - pendingDeleted)
                .apply()
        }
        if (full) {
            syncPreferences.edit().putLong("${PREF_LAST_FULL_SYNC}_$userId", startDate.toEpochMilliseconds()).apply()
        }
        logger.debug { "SyncYomi v2 merge done: cursor=${answer.cursor} changed=${answer.changed} fullRequested=${answer.fullRequested}" }

        reportSyncEvent(userId, SyncEventStatus.SYNC_SUCCESS)
        return SyncResult(
            answer.backup,
            changed = answer.changed,
            protocolV2 = true,
            tracking =
                when {
                    pullsBaseline -> SyncTracking.BASELINE
                    namesTrackers && features.keepsUnstatedLists -> SyncTracking.MIRROR
                    else -> SyncTracking.RECEIVE
                },
            namesTrackers = namesTrackers,
            trackingBaseline = baseline.takeIf { pullsBaseline || namesTrackers },
        )
    }

    /**
     * A tracker named in the header and missing from an upload is unlinked for every device, so the trackers are only
     * named while the baseline is held: the whole library of this server and key was pulled with tracking on and
     * restored without an error, for exactly the trackers this build can store.
     */
    private fun holdsTrackingBaseline(
        userId: Int,
        baseline: String,
    ): Boolean = syncPreferences.getString("${PREF_TRACKING_BASELINE}_$userId", null) == baseline

    /** A pull that ends with manga left out is not asked for again at once; the next regular full sync retries it. */
    internal fun settleTrackingBaseline(
        userId: Int,
        baseline: String,
        held: Boolean,
    ) {
        if (!held) logger.warn { "Tracking of user $userId syncs one way until every manga of a full sync is restored" }
        syncPreferences
            .edit()
            .apply {
                if (held) putString("${PREF_TRACKING_BASELINE}_$userId", baseline) else remove("${PREF_TRACKING_BASELINE}_$userId")
                if (held) {
                    remove(
                        "${PREF_TRACKING_BASELINE_ASKED}_$userId",
                    )
                } else {
                    putString("${PREF_TRACKING_BASELINE_ASKED}_$userId", baseline)
                }
            }.apply()
    }

    /** Given up before an answer is restored, and when a backup file brings in manga the server was never asked about. */
    internal fun dropTrackingBaseline(userId: Int) {
        syncPreferences
            .edit()
            .remove("${PREF_TRACKING_BASELINE}_$userId")
            .remove("${PREF_TRACKING_BASELINE_ASKED}_$userId")
            .apply()
    }

    private fun owesTrackingBaseline(userId: Int): Boolean {
        val host = userConfig.syncYomiHost.value(userId)
        if (syncPreferences.getString("${PREF_KEPT_KINDS_HOST}_$userId", null) != host) return false
        if (!syncPreferences.getBoolean("${PREF_MERGES_TRACKERS}_$userId", false) ||
            !userConfig.syncDataTracking.value(userId) ||
            !userConfig.syncDataManga.value(userId)
        ) {
            return false
        }
        val baseline = trackingBaselineId(host, userConfig.syncYomiApiKey.value(userId))
        return !holdsTrackingBaseline(userId, baseline) &&
            syncPreferences.getString("${PREF_TRACKING_BASELINE_ASKED}_$userId", null) != baseline
    }

    /**
     * Read on every sync, since the probe result is kept per host and would miss a server that gained a feature.
     * An answer that cannot be read is not taken for a server without the features: the last one of this host is used.
     */
    private suspend fun featuresOfServer(
        userId: Int,
        host: String,
        api: SyncYomiApi,
    ): ServerFeatures {
        val read =
            try {
                api.features()
            } catch (e: IOException) {
                logger.warn { "SyncYomi capabilities not read: ${e.message}" }
                null
            }
        if (read != null) {
            syncPreferences
                .edit()
                .putString("${PREF_KEPT_KINDS_HOST}_$userId", host)
                .putStringSet("${PREF_KEPT_KINDS}_$userId", read.keptKinds)
                .putBoolean("${PREF_MERGES_TRACKERS}_$userId", read.mergesTrackers)
                .putBoolean("${PREF_KEEPS_UNSTATED_LISTS}_$userId", read.keepsUnstatedLists)
                .apply()
            return read
        }
        if (syncPreferences.getString("${PREF_KEPT_KINDS_HOST}_$userId", null) != host) {
            throw SyncYomiException("Failed to read server capabilities")
        }
        return ServerFeatures(
            syncPreferences.getStringSet("${PREF_KEPT_KINDS}_$userId", emptySet()).orEmpty().toSet(),
            syncPreferences.getBoolean("${PREF_MERGES_TRACKERS}_$userId", false),
            syncPreferences.getBoolean("${PREF_KEEPS_UNSTATED_LISTS}_$userId", false),
        )
    }

    internal fun forgetServerFeatures(userId: Int) {
        syncPreferences
            .edit()
            .remove("${PREF_KEPT_KINDS_HOST}_$userId")
            .remove("${PREF_KEPT_KINDS}_$userId")
            .remove("${PREF_MERGES_TRACKERS}_$userId")
            .remove("${PREF_KEEPS_UNSTATED_LISTS}_$userId")
            .remove("${PREF_TRACKING_BASELINE}_$userId")
            .remove("${PREF_TRACKING_BASELINE_ASKED}_$userId")
            .apply()
    }

    suspend fun needsFullSync(userId: Int): Boolean {
        if (!supportsV2(userId)) return true
        if (owesTrackingBaseline(userId)) return true
        if (syncCursor(userId) == 0L || syncPreferences.getBoolean("${PREF_FULL_REQUESTED}_$userId", false)) return true
        val lastFull = syncPreferences.getLong("${PREF_LAST_FULL_SYNC}_$userId", 0L)
        return lastFull == 0L || Clock.System.now() - Instant.fromEpochMilliseconds(lastFull) > fullSyncInterval
    }

    suspend fun supportsV2(userId: Int): Boolean {
        val host = userConfig.syncYomiHost.value(userId)
        if (syncPreferences.getString("${PREF_V2_PROBED_HOST}_$userId", null) == host) {
            return syncPreferences.getBoolean("${PREF_V2_SUPPORTED}_$userId", false)
        }

        val supported = api(userId).capabilities().supportsV2
        syncPreferences
            .edit()
            .putString("${PREF_V2_PROBED_HOST}_$userId", host)
            .putBoolean("${PREF_V2_SUPPORTED}_$userId", supported)
            .apply()
        logger.info { "SyncYomi server supports protocol v2: $supported" }
        return supported
    }

    fun syncCursor(userId: Int): Long = syncPreferences.getLong("${PREF_CURSOR}_$userId", 0L)

    fun deviceId(userId: Int): String {
        syncPreferences.getString("${PREF_DEVICE_ID}_$userId", null)?.let { return it }
        val id = UUID.randomUUID().toString()
        syncPreferences.edit().putString("${PREF_DEVICE_ID}_$userId", id).apply()
        return id
    }

    fun rememberDeletedCategory(
        userId: Int,
        uid: Long,
    ) {
        if (uid == 0L || !userConfig.syncYomiEnabled.value(userId)) return
        synchronized(pendingDeletionsLock) {
            syncPreferences
                .edit()
                .putStringSet("${PREF_PENDING_DELETED_CATEGORIES}_$userId", pendingDeletedCategories(userId) + uid.toString())
                .apply()
        }
    }

    internal fun pendingDeletedCategories(userId: Int): Set<String> =
        syncPreferences.getStringSet("${PREF_PENDING_DELETED_CATEGORIES}_$userId", emptySet()).orEmpty().toSet()

    fun recordChapterListChange(
        removedKeys: Collection<String>,
        addedKeys: Collection<String>,
    ) {
        if (removedKeys.isEmpty() && addedKeys.isEmpty()) return
        val userIds = transaction { UserAccountTable.selectAll().map { it[UserAccountTable.id].value } }
        synchronized(pendingDeletionsLock) {
            val editor = syncPreferences.edit()
            userIds.forEach { userId ->
                val pending = pendingDeletedChapters(userId)
                val tracked = if (userConfig.syncYomiEnabled.value(userId)) pending + removedKeys else pending
                val updated = tracked - addedKeys.toSet()
                if (updated != pending) editor.putStringSet("${PREF_PENDING_DELETED_CHAPTERS}_$userId", updated)
            }
            editor.apply()
        }
    }

    internal fun pendingDeletedChapters(userId: Int): Set<String> =
        syncPreferences.getStringSet("${PREF_PENDING_DELETED_CHAPTERS}_$userId", emptySet()).orEmpty().toSet()

    private suspend fun submitDeletedChapters(
        userId: Int,
        api: SyncYomiApi,
    ) {
        val sent = pendingDeletedChapters(userId)
        if (sent.isEmpty()) return

        val answer =
            try {
                api.postDeletedChapters(sent)
            } catch (e: IOException) {
                logger.warn { "SyncYomi v2 chapter deletions not sent: ${e.message}" }
                return
            }
        if (!answer.isSuccessful) {
            logger.warn { "SyncYomi v2 chapter deletions not applied: ${answer.code}" }
            return
        }
        synchronized(pendingDeletionsLock) {
            syncPreferences
                .edit()
                .putStringSet("${PREF_PENDING_DELETED_CHAPTERS}_$userId", pendingDeletedChapters(userId) - sent)
                .apply()
        }
        logger.debug { "SyncYomi v2 chapter deletions applied: ${sent.size} keys" }
    }

    private fun defaultHttp() = RetryingHttp(SyncHttpClient.shared)

    internal fun useHttp(http: RetryingHttp) {
        this.http = http
    }

    internal fun resetHttp() {
        http = defaultHttp()
    }

    private fun api(userId: Int): SyncYomiApi =
        SyncYomiApi(
            http = http,
            host = userConfig.syncYomiHost.value(userId),
            apiKey = userConfig.syncYomiApiKey.value(userId),
            deviceId = deviceId(userId),
            deviceName = DEVICE_NAME,
            json = json,
        )

    private suspend fun pullSyncData(userId: Int): Pair<SyncData?, String> {
        val lastETag = syncPreferences.getString("last_sync_etag_$userId", "") ?: ""
        val answer = api(userId).pullContent(lastETag)

        if (answer.code == HttpStatus.NOT_MODIFIED.code) {
            // not modified
            require(lastETag.isNotEmpty())
            logger.info { "Remote server not modified" }
            return Pair(null, lastETag)
        } else if (answer.code == HttpStatus.NOT_FOUND.code) {
            // maybe got deleted from remote
            return Pair(null, "")
        }

        if (answer.isSuccessful) {
            val newETag =
                answer.headers["ETag"]
                    ?.takeIf { it.isNotEmpty() } ?: throw SyncYomiException("Missing ETag")

            return try {
                val backup = ProtoBuf.decodeFromByteArray(Backup.serializer(), answer.body)
                return Pair(SyncData(backup = backup), newETag)
            } catch (_: SerializationException) {
                logger.info { "Bad content responsed from server" }
                // the body is invalid
                // return default value so we can overwrite it
                Pair(null, "")
            }
        } else {
            logger.error { "SyncError: ${answer.text()}" }
            throw SyncYomiException("Failed to download sync data: ${answer.preview()}", answer.code)
        }
    }

    private suspend fun pushSyncData(
        userId: Int,
        syncData: SyncData,
        eTag: String,
    ): Boolean {
        val backup = syncData.backup ?: return true

        val body = BackupRequestBody(backup, ProtoBuf, gzip = true)
        if (body.metaBytes.isEmpty() && backup.backupManga.isEmpty()) {
            throw IllegalStateException("Empty backup error")
        }

        val answer = api(userId).pushContent(body, eTag)

        return if (answer.isSuccessful) {
            val newETag =
                answer.headers["ETag"]
                    ?.takeIf { it.isNotEmpty() } ?: throw SyncYomiException("Missing ETag")
            syncPreferences
                .edit()
                .putString("last_sync_etag_$userId", newETag)
                .apply()
            logger.debug { "SyncYomi sync completed for user $userId" }
            true
        } else if (answer.code == HttpStatus.PRECONDITION_FAILED.code) {
            // other clients updated remote data, will try next time
            logger.debug { "SyncYomi sync failed with 412" }
            false
        } else {
            logger.error { "SyncError: ${answer.text()}" }
            false
        }
    }

    private suspend fun reportSyncEvent(
        userId: Int,
        event: SyncEventStatus,
        message: String? = null,
    ) {
        withContext(NonCancellable) {
            try {
                val bodyObj =
                    SyncEvent(
                        event = event,
                        device_id = deviceId(userId),
                        device_Name = DEVICE_NAME,
                        message = message,
                    )

                api(userId).postEvent(json.encodeToString(SyncEvent.serializer(), bodyObj))
            } catch (e: Exception) {
                logger.error { "Failed to report sync event: ${e.message}" }
            }
        }
    }

    fun mergeSyncData(
        userId: Int,
        localSyncData: SyncData,
        remoteSyncData: SyncData,
    ): SyncData {
        val mergedCategoriesList =
            mergeCategoriesLists(userId, localSyncData.backup?.backupCategories, remoteSyncData.backup?.backupCategories)

        val mergedMangaList =
            mergeMangaLists(
                userId,
                localSyncData.backup?.backupManga,
                remoteSyncData.backup?.backupManga,
                localSyncData.backup?.backupCategories ?: emptyList(),
                remoteSyncData.backup?.backupCategories ?: emptyList(),
                mergedCategoriesList,
            )

        val mergedSourcesList =
            mergeSourcesLists(localSyncData.backup?.backupSources, remoteSyncData.backup?.backupSources)

        // Create the merged Backup object
        val mergedBackup =
            Backup(
                backupManga = mergedMangaList,
                backupCategories = mergedCategoriesList,
                backupSources = mergedSourcesList,
                meta = emptyMap(),
                serverSettings = null,
                userSettings = null,
            )

        // Create the merged SData object
        return SyncData(
            backup = mergedBackup,
        )
    }

    private fun mergeMangaLists(
        userId: Int,
        localMangaList: List<BackupManga>?,
        remoteMangaList: List<BackupManga>?,
        localCategories: List<BackupCategory>,
        remoteCategories: List<BackupCategory>,
        mergedCategories: List<BackupCategory>,
    ): List<BackupManga> {
        val localMangaListSafe = localMangaList.orEmpty()
        val remoteMangaListSafe = remoteMangaList.orEmpty()

        logger.debug { "Starting merge. Local list size: ${localMangaListSafe.size}, Remote list size: ${remoteMangaListSafe.size}" }

        fun mangaCompositeKey(manga: BackupManga): String = "${manga.source}|${manga.url}"

        // Create maps using composite keys
        val localMangaMap = localMangaListSafe.associateBy { mangaCompositeKey(it) }
        val remoteMangaMap = remoteMangaListSafe.associateBy { mangaCompositeKey(it) }

        val localCategoriesMapByOrder = localCategories.associateBy { it.order }
        val remoteCategoriesMapByOrder = remoteCategories.associateBy { it.order }
        val mergedCategoriesMapByName = mergedCategories.associateBy { it.name }

        fun updateCategories(
            theManga: BackupManga,
            theMap: Map<Int, BackupCategory>,
        ): BackupManga =
            theManga.copy(
                categories =
                    theManga.categories.mapNotNull {
                        theMap[it]?.let { category ->
                            mergedCategoriesMapByName[category.name]?.order
                        }
                    },
            )

        val lastSyncTime = syncPreferences.getLong("last_sync_timestamp_$userId", 0).milliseconds.inWholeSeconds
        val syncingChapters = userConfig.syncDataChapters.value(userId)

        val mergedList =
            (localMangaMap.keys + remoteMangaMap.keys).distinct().mapNotNull { compositeKey ->
                val local = localMangaMap[compositeKey]
                val remote = remoteMangaMap[compositeKey]

                // New version comparison logic
                when {
                    local != null && remote == null -> {
                        if (lastSyncTime == 0L || local.lastModifiedAt > lastSyncTime) {
                            updateCategories(local, localCategoriesMapByOrder)
                        } else {
                            logger.debug { "Dropping local manga deleted on remote: ${local.title}." }
                            null
                        }
                    }

                    local == null && remote != null -> {
                        if (lastSyncTime == 0L || remote.lastModifiedAt > lastSyncTime) {
                            updateCategories(remote, remoteCategoriesMapByOrder)
                        } else {
                            logger.debug { "Dropping deleted remote manga: ${remote.title}." }
                            null
                        }
                    }

                    local != null && remote != null -> {
                        // Compare versions to decide which manga to keep
                        if (local.version >= remote.version) {
                            logger.debug { "Keeping local version of ${local.title} with merged chapters." }
                            updateCategories(
                                local.copy(
                                    chapters =
                                        mergeChapters(
                                            local.chapters,
                                            remote.chapters,
                                            lastSyncTime,
                                            syncingChapters,
                                        ),
                                ),
                                localCategoriesMapByOrder,
                            )
                        } else {
                            logger.debug { "Keeping remote version of ${remote.title} with merged chapters." }
                            updateCategories(
                                remote.copy(
                                    chapters =
                                        mergeChapters(
                                            local.chapters,
                                            remote.chapters,
                                            lastSyncTime,
                                            syncingChapters,
                                        ),
                                ),
                                remoteCategoriesMapByOrder,
                            )
                        }
                    }

                    else -> {
                        null
                    } // No manga found for key
                }
            }

        // Counting favorites and non-favorites
        val (favorites, nonFavorites) = mergedList.partition { it.favorite }

        logger.debug {
            "Merge completed. Total merged manga: ${mergedList.size}, Favorites: ${favorites.size}, Non-Favorites: ${nonFavorites.size}"
        }

        return mergedList
    }

    private fun mergeChapters(
        localChapters: List<BackupChapter>,
        remoteChapters: List<BackupChapter>,
        lastSyncTime: Long,
        syncingChapters: Boolean,
    ): List<BackupChapter> {
        if (!syncingChapters) {
            return remoteChapters // If not syncing chapters, keep remote untouched
        }

        fun chapterCompositeKey(chapter: BackupChapter): String = chapter.url

        val localChapterMap = localChapters.associateBy { chapterCompositeKey(it) }
        val remoteChapterMap = remoteChapters.associateBy { chapterCompositeKey(it) }

        logger.debug { "Starting chapter merge. Local chapters: ${localChapters.size}, Remote chapters: ${remoteChapters.size}" }

        // Merge both chapter maps based on version numbers
        val mergedChapters =
            (localChapterMap.keys + remoteChapterMap.keys).distinct().mapNotNull { compositeKey ->
                val localChapter = localChapterMap[compositeKey]
                val remoteChapter = remoteChapterMap[compositeKey]

                logger.debug {
                    "Processing chapter key: $compositeKey. Local chapter: ${localChapter != null}, Remote chapter: ${remoteChapter != null}"
                }

                when {
                    localChapter != null && remoteChapter == null -> {
                        if (lastSyncTime == 0L || localChapter.lastModifiedAt > lastSyncTime) {
                            logger.debug { "Keeping local chapter: ${localChapter.name}." }
                            localChapter
                        } else {
                            logger.debug { "Dropping local chapter deleted on remote: ${localChapter.name}." }
                            null
                        }
                    }

                    localChapter == null && remoteChapter != null -> {
                        if (lastSyncTime == 0L || remoteChapter.lastModifiedAt > lastSyncTime) {
                            logger.debug { "Taking remote chapter: ${remoteChapter.name}." }
                            remoteChapter
                        } else {
                            logger.debug { "Dropping deleted remote chapter: ${remoteChapter.name}." }
                            null
                        }
                    }

                    localChapter != null && remoteChapter != null -> {
                        // Use version number to decide which chapter to keep
                        val chosenChapter =
                            if (localChapter.version >= remoteChapter.version) {
                                // If there are more chapter on remote, local sourceOrder will need to be updated to maintain correct source order.
                                if (localChapters.size < remoteChapters.size) {
                                    localChapter.copy(sourceOrder = remoteChapter.sourceOrder)
                                } else {
                                    localChapter
                                }
                            } else {
                                remoteChapter
                            }
                        logger.debug {
                            "Merging chapter: ${chosenChapter.name}. Chosen version from: ${if (localChapter.version >= remoteChapter.version) "Local" else "Remote"}, Local version: ${localChapter.version}, Remote version: ${remoteChapter.version}."
                        }
                        chosenChapter
                    }

                    else -> {
                        logger.debug { "No chapter found for composite key: $compositeKey. Skipping." }
                        null
                    }
                }
            }

        logger.debug { "Chapter merge completed. Total merged chapters: ${mergedChapters.size}" }

        return mergedChapters
    }

    private fun mergeCategoriesLists(
        userId: Int,
        localCategoriesList: List<BackupCategory>?,
        remoteCategoriesList: List<BackupCategory>?,
    ): List<BackupCategory> {
        if (localCategoriesList == null) return remoteCategoriesList ?: emptyList()
        if (remoteCategoriesList == null) return localCategoriesList
        val result = mutableListOf<BackupCategory>()
        val processedLocals = mutableSetOf<BackupCategory>()

        val localMapByUid = localCategoriesList.filter { it.uid != 0L }.associateBy { it.uid }
        val localMapByName = localCategoriesList.associateBy { it.name }

        val lastSyncTime = syncPreferences.getLong("last_sync_timestamp_$userId", 0)

        remoteCategoriesList.forEach { remote ->
            var localMatch: BackupCategory? = null

            // 1. Try match by UID
            if (remote.uid != 0L) {
                localMatch = localMapByUid[remote.uid]
            }

            // 2. Try match by Name (fallback)
            if (localMatch == null) {
                localMatch = localMapByName[remote.name]
            }

            if (localMatch != null) {
                processedLocals.add(localMatch)
                // Conflict resolution
                if (localMatch.version >= remote.version) {
                    logger.debug { "Keeping local category: ${localMatch.name} (UID: ${localMatch.uid})" }
                    result.add(localMatch)
                } else {
                    logger.debug { "Keeping remote category: ${remote.name} (UID: ${remote.uid})" }
                    // Preserve Local UID if Remote was 0
                    if (remote.uid == 0L) {
                        remote.uid = localMatch.uid
                    }
                    result.add(remote)
                }
            } else {
                val remoteModifiedTimeMillis = remote.lastModifiedAt.seconds.inWholeMilliseconds
                if (lastSyncTime == 0L || remoteModifiedTimeMillis > lastSyncTime) {
                    logger.debug { "Adding new remote category: ${remote.name} (UID: ${remote.uid})" }
                    result.add(remote)
                } else {
                    logger.debug { "Dropping deleted remote category: ${remote.name} (UID: ${remote.uid})" }
                }
            }
        }

        // Add remaining Local Categories
        localCategoriesList.forEach { local ->
            if (local !in processedLocals) {
                val localModifiedTimeMillis = local.lastModifiedAt.seconds.inWholeMilliseconds
                if (lastSyncTime == 0L || localModifiedTimeMillis > lastSyncTime) {
                    logger.debug { "Keeping local only category: ${local.name} (UID: ${local.uid})" }
                    result.add(local)
                } else {
                    logger.debug { "Dropping local category deleted on remote: ${local.name} (UID: ${local.uid})" }
                }
            }
        }

        return result.sortedBy { it.order }
    }

    private fun mergeSourcesLists(
        localSources: List<BackupSource>?,
        remoteSources: List<BackupSource>?,
    ): List<BackupSource> {
        // Create maps using sourceId as key
        val localSourceMap = localSources?.associateBy { it.sourceId } ?: emptyMap()
        val remoteSourceMap = remoteSources?.associateBy { it.sourceId } ?: emptyMap()

        logger.debug { "Starting source merge. Local sources: ${localSources?.size}, Remote sources: ${remoteSources?.size}" }

        // Merge both source maps
        val mergedSources =
            (localSourceMap.keys + remoteSourceMap.keys).distinct().mapNotNull { sourceId ->
                val localSource = localSourceMap[sourceId]
                val remoteSource = remoteSourceMap[sourceId]

                logger.debug {
                    "Processing source ID: $sourceId. Local source: ${localSource != null}, Remote source: ${remoteSource != null}"
                }

                when {
                    localSource != null && remoteSource == null -> {
                        logger.debug { "Using local source: ${localSource.name}." }
                        localSource
                    }

                    remoteSource != null && localSource == null -> {
                        logger.debug { "Using remote source: ${remoteSource.name}." }
                        remoteSource
                    }

                    else -> {
                        logger.debug { "Remote and local have the same source ID: $sourceId. Keeping local." }
                        localSource
                    }
                }
            }

        logger.debug { "Source merge completed. Total merged sources: ${mergedSources.size}" }

        return mergedSources
    }
}
