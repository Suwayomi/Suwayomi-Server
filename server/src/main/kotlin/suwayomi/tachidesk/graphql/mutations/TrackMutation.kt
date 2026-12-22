@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

import com.expediagroup.graphql.generator.annotations.GraphQLDeprecated
import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.TrackRecordType
import suwayomi.tachidesk.graphql.types.TrackerType
import suwayomi.tachidesk.manga.impl.extension.ExtensionVisibility
import suwayomi.tachidesk.manga.impl.track.Track
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.model.table.TrackRecordTable
import suwayomi.tachidesk.server.JavalinSetup.future
import java.util.concurrent.CompletableFuture

class TrackMutation {
    data class LoginTrackerOAuthInput(
        val clientMutationId: String? = null,
        val trackerId: Int,
        val callbackUrl: String,
    )

    data class LoginTrackerOAuthPayload(
        val clientMutationId: String?,
        val isLoggedIn: Boolean,
        val tracker: TrackerType,
    )

    @RequireAuth
    fun loginTrackerOAuth(
        @GraphQLIgnore
        userId: Int,
        input: LoginTrackerOAuthInput,
    ): CompletableFuture<LoginTrackerOAuthPayload> {
        val tracker =
            requireNotNull(TrackerManager.getTracker(input.trackerId)) {
                "Could not find tracker"
            }
        return future {
            tracker.authCallback(userId, input.callbackUrl)
            val trackerType = TrackerType(tracker, userId)
            LoginTrackerOAuthPayload(
                input.clientMutationId,
                trackerType.isLoggedIn,
                trackerType,
            )
        }
    }

    data class LoginTrackerCredentialsInput(
        val clientMutationId: String? = null,
        val trackerId: Int,
        val username: String,
        val password: String,
    )

    data class LoginTrackerCredentialsPayload(
        val clientMutationId: String?,
        val isLoggedIn: Boolean,
        val tracker: TrackerType,
    )

    @RequireAuth
    fun loginTrackerCredentials(
        @GraphQLIgnore
        userId: Int,
        input: LoginTrackerCredentialsInput,
    ): CompletableFuture<LoginTrackerCredentialsPayload> {
        val tracker =
            requireNotNull(TrackerManager.getTracker(input.trackerId)) {
                "Could not find tracker"
            }
        return future {
            tracker.loginImpl(userId, input.username, input.password)
            val trackerType = TrackerType(tracker, userId)
            LoginTrackerCredentialsPayload(
                input.clientMutationId,
                trackerType.isLoggedIn,
                trackerType,
            )
        }
    }

    data class LogoutTrackerInput(
        val clientMutationId: String? = null,
        val trackerId: Int,
    )

    data class LogoutTrackerPayload(
        val clientMutationId: String?,
        val isLoggedIn: Boolean,
        val tracker: TrackerType,
    )

    @RequireAuth
    fun logoutTracker(
        @GraphQLIgnore
        userId: Int,
        input: LogoutTrackerInput,
    ): CompletableFuture<LogoutTrackerPayload> {
        val tracker =
            requireNotNull(TrackerManager.getTracker(input.trackerId)) {
                "Could not find tracker"
            }
        return future {
            require(tracker.isLoggedIn(userId)) {
                "Cannot logout of a tracker that is not logged-in"
            }
            tracker.logout(userId)
            val trackerType = TrackerType(tracker, userId)
            LogoutTrackerPayload(
                input.clientMutationId,
                trackerType.isLoggedIn,
                trackerType,
            )
        }
    }

    data class BindTrackInput(
        val clientMutationId: String? = null,
        val mangaId: Int,
        val trackerId: Int,
        val remoteId: Long,
        @GraphQLDescription("This will only work if the tracker of the track record supports private tracking")
        val private: Boolean? = null,
    )

    data class BindTrackPayload(
        val clientMutationId: String?,
        val trackRecord: TrackRecordType,
    )

    @RequireAuth
    fun bindTrack(
        @GraphQLIgnore
        userId: Int,
        input: BindTrackInput,
    ): CompletableFuture<BindTrackPayload> {
        val (clientMutationId, mangaId, trackerId, remoteId, private) = input

        return future {
            ExtensionVisibility.requireManga(userId, listOf(mangaId))
            Track.bind(
                userId,
                mangaId,
                trackerId,
                remoteId,
                private ?: false,
            )
            val trackRecord =
                transaction {
                    TrackRecordTable
                        .selectAll()
                        .where {
                            TrackRecordTable.mangaId eq mangaId and
                                (TrackRecordTable.trackerId eq trackerId) and
                                (TrackRecordTable.user eq userId)
                        }.first()
                }
            BindTrackPayload(
                clientMutationId,
                TrackRecordType(trackRecord),
            )
        }
    }

    data class BindTrackRecordInput(
        val clientMutationId: String? = null,
        val mangaId: Int,
        val trackRecordId: Int,
    )

    data class BindTrackRecordPayload(
        val clientMutationId: String?,
        val trackRecord: TrackRecordType,
    )

    @RequireAuth
    fun bindTrackRecord(
        @GraphQLIgnore
        userId: Int,
        input: BindTrackRecordInput,
    ): CompletableFuture<BindTrackRecordPayload?> {
        val (clientMutationId, mangaId, trackRecordId) = input

        return future {
            ExtensionVisibility.requireManga(userId, listOf(mangaId))
            ExtensionVisibility.requireTrackRecords(userId, listOf(trackRecordId))
            val boundTrackRecordId = Track.bindTrackRecord(userId, mangaId, trackRecordId)

            val trackRecord =
                transaction {
                    TrackRecordTable.selectAll().where { TrackRecordTable.id eq boundTrackRecordId }.first()
                }

            BindTrackRecordPayload(
                clientMutationId,
                TrackRecordType(trackRecord),
            )
        }
    }

    data class FetchTrackInput(
        val clientMutationId: String? = null,
        val recordId: Int,
    )

    data class FetchTrackPayload(
        val clientMutationId: String?,
        val trackRecord: TrackRecordType,
    )

    @RequireAuth
    fun fetchTrack(
        @GraphQLIgnore
        userId: Int,
        input: FetchTrackInput,
    ): CompletableFuture<FetchTrackPayload> {
        val (clientMutationId, recordId) = input

        return future {
            ExtensionVisibility.requireTrackRecords(userId, listOf(recordId))
            Track.refresh(userId, recordId)
            val trackRecord =
                transaction {
                    TrackRecordTable
                        .selectAll()
                        .where {
                            TrackRecordTable.id eq recordId and
                                (TrackRecordTable.user eq userId)
                        }.first()
                }
            FetchTrackPayload(
                clientMutationId,
                TrackRecordType(trackRecord),
            )
        }
    }

    data class UnbindTrackInput(
        val clientMutationId: String? = null,
        val recordId: Int,
        @GraphQLDescription("This will only work if the tracker of the track record supports deleting tracks")
        val deleteRemoteTrack: Boolean? = null,
    )

    data class UnbindTrackPayload(
        val clientMutationId: String?,
        val trackRecord: TrackRecordType?,
    )

    @RequireAuth
    fun unbindTrack(
        @GraphQLIgnore
        userId: Int,
        input: UnbindTrackInput,
    ): CompletableFuture<UnbindTrackPayload> {
        val (clientMutationId, recordId, deleteRemoteTrack) = input

        return future {
            ExtensionVisibility.requireTrackRecords(userId, listOf(recordId))
            Track.unbind(userId, recordId, deleteRemoteTrack)
            val trackRecord =
                transaction {
                    TrackRecordTable
                        .selectAll()
                        .where {
                            TrackRecordTable.id eq recordId and
                                (TrackRecordTable.user eq userId)
                        }.firstOrNull()
                }
            UnbindTrackPayload(
                clientMutationId,
                trackRecord?.let { TrackRecordType(it) },
            )
        }
    }

    data class TrackProgressInput(
        val clientMutationId: String? = null,
        val mangaId: Int,
    )

    data class TrackProgressPayload(
        val clientMutationId: String?,
        val trackRecords: List<TrackRecordType>,
    )

    @RequireAuth
    fun trackProgress(
        @GraphQLIgnore
        userId: Int,
        input: TrackProgressInput,
    ): CompletableFuture<TrackProgressPayload?> {
        val (clientMutationId, mangaId) = input

        return future {
            ExtensionVisibility.requireManga(userId, listOf(mangaId))
            Track.trackChapter(userId, mangaId)
            val trackRecords =
                transaction {
                    TrackRecordTable
                        .selectAll()
                        .where {
                            TrackRecordTable.mangaId eq mangaId and
                                (TrackRecordTable.user eq userId)
                        }.toList()
                }
            TrackProgressPayload(
                clientMutationId,
                trackRecords.map { TrackRecordType(it) },
            )
        }
    }

    data class UpdateTrackInput(
        val clientMutationId: String? = null,
        val recordId: Int,
        val status: Int? = null,
        val lastChapterRead: Double? = null,
        val scoreString: String? = null,
        @GraphQLDescription("This will only work if the tracker of the track record supports reading dates")
        val startDate: Long? = null,
        @GraphQLDescription("This will only work if the tracker of the track record supports reading dates")
        val finishDate: Long? = null,
        @GraphQLDescription("This will only work if the tracker of the track record supports private tracking")
        val private: Boolean? = null,
        @GraphQLDeprecated("Replaced with \"unbindTrack\" mutation", replaceWith = ReplaceWith("unbindTrack"))
        val unbind: Boolean? = null,
    )

    data class UpdateTrackPayload(
        val clientMutationId: String?,
        val trackRecord: TrackRecordType?,
    )

    @RequireAuth
    fun updateTrack(
        @GraphQLIgnore
        userId: Int,
        input: UpdateTrackInput,
    ): CompletableFuture<UpdateTrackPayload> =
        future {
            ExtensionVisibility.requireTrackRecords(userId, listOf(input.recordId))
            Track.update(
                userId,
                Track.UpdateInput(
                    input.recordId,
                    input.status,
                    input.lastChapterRead,
                    input.scoreString,
                    input.startDate,
                    input.finishDate,
                    input.unbind,
                    input.private,
                ),
            )

            val trackRecord =
                transaction {
                    TrackRecordTable
                        .selectAll()
                        .where {
                            TrackRecordTable.id eq input.recordId and
                                (TrackRecordTable.user eq userId)
                        }.firstOrNull()
                }
            UpdateTrackPayload(
                input.clientMutationId,
                trackRecord?.let { TrackRecordType(it) },
            )
        }
}
