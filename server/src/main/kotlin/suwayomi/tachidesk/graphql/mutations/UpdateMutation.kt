@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.LibraryUpdateStatus
import suwayomi.tachidesk.graphql.types.UpdateStatus
import suwayomi.tachidesk.graphql.types.mangaIds
import suwayomi.tachidesk.manga.impl.Category
import suwayomi.tachidesk.manga.impl.extension.ExtensionVisibility
import suwayomi.tachidesk.manga.impl.update.IUpdater
import suwayomi.tachidesk.server.JavalinSetup.future
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.CompletableFuture
import kotlin.time.Duration.Companion.seconds
import suwayomi.tachidesk.manga.impl.update.UpdateStatus as UpdateStatusModel

class UpdateMutation {
    private val updater: IUpdater by injectLazy()

    data class UpdateLibraryInput(
        val clientMutationId: String? = null,
        val categories: List<Int>?,
    )

    data class UpdateLibraryPayload(
        val clientMutationId: String? = null,
        val updateStatus: LibraryUpdateStatus,
    )

    @RequireAuth
    fun updateLibrary(
        @GraphQLIgnore
        userId: Int,
        input: UpdateLibraryInput,
    ): CompletableFuture<UpdateLibraryPayload?> {
        updater.addCategoriesToUpdateQueue(
            userId,
            Category.getCategoryList(userId).filter { input.categories?.contains(it.id) ?: true },
            clear = true,
            forceAll = !input.categories.isNullOrEmpty(),
        )

        return future {
            UpdateLibraryPayload(
                input.clientMutationId,
                updateStatus =
                    withTimeout(30.seconds) {
                        val updates = updater.updates.first()
                        LibraryUpdateStatus(updates, ExtensionVisibility.visibleMangaIds(userId, updates.mangaIds()))
                    },
            )
        }
    }

    data class UpdateLibraryMangaInput(
        val clientMutationId: String? = null,
    )

    data class UpdateLibraryMangaPayload(
        val clientMutationId: String?,
        val updateStatus: UpdateStatus,
    )

    @RequireAuth
    fun updateLibraryManga(
        @GraphQLIgnore
        userId: Int,
        input: UpdateLibraryMangaInput,
    ): CompletableFuture<UpdateLibraryMangaPayload?> {
        updateLibrary(
            userId,
            UpdateLibraryInput(
                clientMutationId = input.clientMutationId,
                categories = null,
            ),
        )

        return future {
            UpdateLibraryMangaPayload(
                input.clientMutationId,
                updateStatus =
                    withTimeout(30.seconds) {
                        visibleStatus(userId, updater.status.first())
                    },
            )
        }
    }

    data class UpdateCategoryMangaInput(
        val clientMutationId: String? = null,
        val categories: List<Int>,
    )

    data class UpdateCategoryMangaPayload(
        val clientMutationId: String?,
        val updateStatus: UpdateStatus,
    )

    @RequireAuth
    fun updateCategoryManga(
        @GraphQLIgnore
        userId: Int,
        input: UpdateCategoryMangaInput,
    ): CompletableFuture<UpdateCategoryMangaPayload?> {
        updateLibrary(
            userId,
            UpdateLibraryInput(
                clientMutationId = input.clientMutationId,
                categories = input.categories,
            ),
        )

        return future {
            UpdateCategoryMangaPayload(
                input.clientMutationId,
                updateStatus =
                    withTimeout(30.seconds) {
                        visibleStatus(userId, updater.status.first())
                    },
            )
        }
    }

    private fun visibleStatus(
        userId: Int,
        status: UpdateStatusModel,
    ): UpdateStatus = UpdateStatus(status, ExtensionVisibility.visibleMangaIds(userId, status.mangaIds()))

    data class UpdateStopInput(
        val clientMutationId: String? = null,
    )

    data class UpdateStopPayload(
        val clientMutationId: String?,
    )

    @RequireAuth
    fun updateStop(input: UpdateStopInput): UpdateStopPayload {
        updater.reset()
        return UpdateStopPayload(input.clientMutationId)
    }
}
