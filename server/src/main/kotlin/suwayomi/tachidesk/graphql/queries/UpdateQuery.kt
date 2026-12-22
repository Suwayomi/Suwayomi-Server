package suwayomi.tachidesk.graphql.queries

import com.expediagroup.graphql.generator.annotations.GraphQLDeprecated
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import kotlinx.coroutines.flow.first
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.LibraryUpdateStatus
import suwayomi.tachidesk.graphql.types.UpdateStatus
import suwayomi.tachidesk.graphql.types.mangaIds
import suwayomi.tachidesk.manga.impl.extension.ExtensionVisibility
import suwayomi.tachidesk.manga.impl.update.IUpdater
import suwayomi.tachidesk.server.JavalinSetup.future
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.CompletableFuture

class UpdateQuery {
    private val updater: IUpdater by injectLazy()

    @GraphQLDeprecated("Replaced with libraryUpdateStatus", ReplaceWith("libraryUpdateStatus"))
    @RequireAuth
    fun updateStatus(
        @GraphQLIgnore
        userId: Int,
    ): CompletableFuture<UpdateStatus> =
        future {
            val status = updater.status.first()
            UpdateStatus(
                status,
                ExtensionVisibility.visibleMangaIds(userId, status.mangaIds()),
            )
        }

    @RequireAuth
    fun libraryUpdateStatus(
        @GraphQLIgnore
        userId: Int,
    ): CompletableFuture<LibraryUpdateStatus> =
        future {
            val updates = updater.getStatus()
            LibraryUpdateStatus(
                updates,
                ExtensionVisibility.visibleMangaIds(userId, updates.mangaIds()),
            )
        }

    data class LastUpdateTimestampPayload(
        val timestamp: Long,
    )

    @RequireAuth
    fun lastUpdateTimestamp(): LastUpdateTimestampPayload = LastUpdateTimestampPayload(updater.getLastUpdateTimestamp())
}
