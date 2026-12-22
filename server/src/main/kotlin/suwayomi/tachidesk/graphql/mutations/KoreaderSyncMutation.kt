@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.ChapterType
import suwayomi.tachidesk.graphql.types.KoSyncConnectPayload
import suwayomi.tachidesk.graphql.types.KoSyncStatusPayload
import suwayomi.tachidesk.graphql.types.LogoutKoSyncAccountPayload
import suwayomi.tachidesk.graphql.types.SyncConflictInfoType
import suwayomi.tachidesk.manga.impl.extension.ExtensionVisibility
import suwayomi.tachidesk.manga.impl.sync.KoreaderSyncService
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.server.JavalinSetup.future
import java.util.concurrent.CompletableFuture

class KoreaderSyncMutation {
    data class ConnectKoSyncAccountInput(
        val clientMutationId: String? = null,
        val serverAddress: String,
        val username: String,
        val password: String,
    )

    @RequireAuth
    fun connectKoSyncAccount(
        @GraphQLIgnore
        userId: Int,
        input: ConnectKoSyncAccountInput,
    ): CompletableFuture<KoSyncConnectPayload> =
        future {
            val (message, status) = KoreaderSyncService.connect(userId, input.serverAddress, input.username, input.password)

            KoSyncConnectPayload(
                clientMutationId = input.clientMutationId,
                message = message,
                status = status,
            )
        }

    data class LogoutKoSyncAccountInput(
        val clientMutationId: String? = null,
    )

    @RequireAuth
    fun logoutKoSyncAccount(
        @GraphQLIgnore
        userId: Int,
        input: LogoutKoSyncAccountInput,
    ): CompletableFuture<LogoutKoSyncAccountPayload> =
        future {
            KoreaderSyncService.logout(userId)
            LogoutKoSyncAccountPayload(
                clientMutationId = input.clientMutationId,
                status = KoSyncStatusPayload(isLoggedIn = false, serverAddress = null, username = null),
            )
        }

    data class PushKoSyncProgressInput(
        val clientMutationId: String? = null,
        val chapterId: Int,
    )

    data class PushKoSyncProgressPayload(
        val clientMutationId: String?,
        val success: Boolean,
        val chapter: ChapterType?,
    )

    @RequireAuth
    fun pushKoSyncProgress(
        @GraphQLIgnore
        userId: Int,
        input: PushKoSyncProgressInput,
    ): CompletableFuture<PushKoSyncProgressPayload?> =
        future {
            ExtensionVisibility.requireChapters(userId, listOf(input.chapterId))
            KoreaderSyncService.pushProgress(userId, input.chapterId)

            val chapter =
                transaction {
                    ChapterTable
                        .getWithUserData(userId)
                        .selectAll()
                        .where { ChapterTable.id eq input.chapterId }
                        .firstOrNull()
                        ?.let { ChapterType(it) }
                }

            PushKoSyncProgressPayload(
                clientMutationId = input.clientMutationId,
                success = true,
                chapter = chapter,
            )
        }

    data class PullKoSyncProgressInput(
        val clientMutationId: String? = null,
        val chapterId: Int,
    )

    data class PullKoSyncProgressPayload(
        val clientMutationId: String?,
        val chapter: ChapterType?,
        val syncConflict: SyncConflictInfoType?,
    )

    @RequireAuth
    fun pullKoSyncProgress(
        @GraphQLIgnore
        userId: Int,
        input: PullKoSyncProgressInput,
    ): CompletableFuture<PullKoSyncProgressPayload?> =
        future {
            ExtensionVisibility.requireChapters(userId, listOf(input.chapterId))
            val syncResult = KoreaderSyncService.checkAndPullProgress(userId, input.chapterId)
            var syncConflictInfo: SyncConflictInfoType? = null

            if (syncResult != null) {
                if (syncResult.isConflict) {
                    syncConflictInfo =
                        SyncConflictInfoType(
                            deviceName = syncResult.device,
                            remotePage = syncResult.pageRead,
                        )
                }

                if (syncResult.shouldUpdate) {
                    transaction {
                        ChapterUserTable.upsert(ChapterUserTable.user, ChapterUserTable.chapter) {
                            it[user] = userId
                            it[chapter] = input.chapterId
                            it[lastPageRead] = syncResult.pageRead
                            it[lastReadAt] = syncResult.timestamp
                        }
                    }
                }
            }

            val chapter =
                transaction {
                    ChapterTable
                        .getWithUserData(userId)
                        .selectAll()
                        .where { ChapterTable.id eq input.chapterId }
                        .firstOrNull()
                        ?.let { ChapterType(it) }
                }

            PullKoSyncProgressPayload(
                clientMutationId = input.clientMutationId,
                chapter = chapter,
                syncConflict = syncConflictInfo,
            )
        }
}
