@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import eu.kanade.tachiyomi.source.local.LocalSource
import io.javalin.http.UploadedFile
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.andWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.directives.RequirePermissions
import suwayomi.tachidesk.graphql.types.ExtensionStoreType
import suwayomi.tachidesk.graphql.types.ExtensionType
import suwayomi.tachidesk.manga.impl.extension.Extension
import suwayomi.tachidesk.manga.impl.extension.ExtensionsList
import suwayomi.tachidesk.manga.model.table.ExtensionStoreTable
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.getWithUserData
import suwayomi.tachidesk.manga.model.table.hasStoreListing
import suwayomi.tachidesk.manga.model.table.isVisibleToUser
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.user.ForbiddenException
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.UserRole
import suwayomi.tachidesk.server.user.hasPermission
import java.util.concurrent.CompletableFuture

class ExtensionMutation {
    data class UpdateExtensionPatch(
        val install: Boolean? = null,
        val update: Boolean? = null,
        val uninstall: Boolean? = null,
        val installPrivately: Boolean? = null,
    )

    data class UpdateExtensionPayload(
        val clientMutationId: String?,
        val extension: ExtensionType?,
    )

    data class UpdateExtensionInput(
        val clientMutationId: String? = null,
        val id: String,
        val patch: UpdateExtensionPatch,
    )

    data class UpdateExtensionsPayload(
        val clientMutationId: String?,
        val extensions: List<ExtensionType>,
    )

    data class UpdateExtensionsInput(
        val clientMutationId: String? = null,
        val ids: List<String>,
        val patch: UpdateExtensionPatch,
    )

    private suspend fun updateExtensions(
        ids: List<String>,
        patch: UpdateExtensionPatch,
        userId: Int,
        isAdmin: Boolean,
        canViewPrivate: Boolean,
    ) {
        val extensions =
            transaction {
                val query =
                    ExtensionTable
                        .getWithUserData(userId)
                        .selectAll()
                        .where { ExtensionTable.pkgName inList ids }
                if (!canViewPrivate) {
                    query.andWhere { ExtensionTable.isVisibleToUser() or ExtensionTable.hasStoreListing() }
                }
                query.map { ExtensionType(it, canViewPrivate) }
            }

        if (patch.update == true) {
            extensions.filter { it.hasUpdate }.forEach {
                Extension.updateExtension(it.pkgName)
            }
        }

        if (patch.install == true) {
            extensions.forEach {
                Extension.installExtension(it.pkgName, userId, patch.installPrivately == true)
            }
        }

        if (patch.uninstall == true) {
            extensions.filter { it.isInstalled }.forEach {
                Extension.uninstallExtension(it.pkgName, userId, isAdmin)
            }
        }
    }

    private fun checkUpdatePermissions(
        permissions: List<UserPermission>,
        patch: UpdateExtensionPatch,
    ) {
        if (patch.install == true && !permissions.hasPermission(UserPermission.INSTALL_EXTENSIONS)) {
            throw ForbiddenException()
        }

        if (patch.uninstall == true && !permissions.hasPermission(UserPermission.UNINSTALL_EXTENSIONS)) {
            throw ForbiddenException()
        }
    }

    @RequireAuth
    fun updateExtension(
        @GraphQLIgnore
        permissions: List<UserPermission>,
        @GraphQLIgnore
        userId: Int,
        @GraphQLIgnore
        role: List<UserRole>,
        input: UpdateExtensionInput,
    ): CompletableFuture<UpdateExtensionPayload?> {
        val (clientMutationId, id, patch) = input

        checkUpdatePermissions(permissions, patch)

        return future {
            val canViewPrivate = permissions.hasPermission(UserPermission.VIEW_PRIVATE_EXTENSIONS)
            updateExtensions(listOf(id), patch, userId, UserRole.ADMIN in role, canViewPrivate)

            val extension =
                transaction {
                    val query =
                        ExtensionTable
                            .getWithUserData(userId)
                            .selectAll()
                            .where { ExtensionTable.pkgName eq id }
                    if (!canViewPrivate) {
                        query.andWhere { ExtensionTable.isVisibleToUser() or ExtensionTable.hasStoreListing() }
                    }
                    query.firstOrNull()?.let { ExtensionType(it, canViewPrivate) }
                }

            UpdateExtensionPayload(
                clientMutationId = clientMutationId,
                extension = extension,
            )
        }
    }

    @RequireAuth
    fun updateExtensions(
        @GraphQLIgnore
        permissions: List<UserPermission>,
        @GraphQLIgnore
        userId: Int,
        @GraphQLIgnore
        role: List<UserRole>,
        input: UpdateExtensionsInput,
    ): CompletableFuture<UpdateExtensionsPayload?> {
        val (clientMutationId, ids, patch) = input

        checkUpdatePermissions(permissions, patch)

        return future {
            val canViewPrivate = permissions.hasPermission(UserPermission.VIEW_PRIVATE_EXTENSIONS)
            updateExtensions(ids, patch, userId, UserRole.ADMIN in role, canViewPrivate)

            val extensions =
                transaction {
                    val query =
                        ExtensionTable
                            .getWithUserData(userId)
                            .selectAll()
                            .where { ExtensionTable.pkgName inList ids }
                    if (!canViewPrivate) {
                        query.andWhere { ExtensionTable.isVisibleToUser() or ExtensionTable.hasStoreListing() }
                    }
                    query.map { ExtensionType(it, canViewPrivate) }
                }

            UpdateExtensionsPayload(
                clientMutationId = clientMutationId,
                extensions = extensions,
            )
        }
    }

    data class FetchExtensionsInput(
        val clientMutationId: String? = null,
    )

    data class FetchExtensionsPayload(
        val clientMutationId: String?,
        val extensions: List<ExtensionType>,
        val extensionStores: List<ExtensionStoreType>,
    )

    @RequireAuth
    fun fetchExtensions(
        @GraphQLIgnore
        permissions: List<UserPermission>,
        @GraphQLIgnore
        userId: Int,
        input: FetchExtensionsInput,
    ): CompletableFuture<FetchExtensionsPayload?> {
        val (clientMutationId) = input

        return future {
            val canViewPrivate = permissions.hasPermission(UserPermission.VIEW_PRIVATE_EXTENSIONS)
            ExtensionsList.fetchExtensions()

            val extensions =
                transaction {
                    val query =
                        ExtensionTable
                            .getWithUserData(userId)
                            .selectAll()
                            .where { ExtensionTable.name neq LocalSource.EXTENSION_NAME }

                    // hide NSFW extensions from users without the NSFW permission
                    // if (!permissions.hasPermission(UserPermission.ACCESS_NSFW)) {
                    //     query.andWhere { ExtensionTable.contentWarning less ContentWarning.MIXED.ordinal }
                    // }

                    if (!canViewPrivate) {
                        query.andWhere { ExtensionTable.isVisibleToUser() or ExtensionTable.hasStoreListing() }
                    }

                    query.map { ExtensionType(it, canViewPrivate) }
                }

            val extensionStores =
                transaction {
                    ExtensionStoreTable
                        .selectAll()
                        .map { ExtensionStoreType(it) }
                }

            FetchExtensionsPayload(
                clientMutationId = clientMutationId,
                extensions = extensions,
                extensionStores = extensionStores,
            )
        }
    }

    data class InstallExternalExtensionInput(
        val clientMutationId: String? = null,
        val extensionFile: UploadedFile,
        val installPrivately: Boolean? = null,
    )

    data class InstallExternalExtensionPayload(
        val clientMutationId: String?,
        val extension: ExtensionType,
    )

    @RequireAuth
    @RequirePermissions(UserPermission.INSTALL_EXTERNAL_EXTENSIONS)
    fun installExternalExtension(
        @GraphQLIgnore
        permissions: List<UserPermission>,
        @GraphQLIgnore
        userId: Int,
        input: InstallExternalExtensionInput,
    ): CompletableFuture<InstallExternalExtensionPayload?> {
        val (clientMutationId, extensionFile, installPrivately) = input

        return future {
            val canViewPrivate = permissions.hasPermission(UserPermission.VIEW_PRIVATE_EXTENSIONS)
            val pkgName =
                Extension.installExternalExtension(
                    extensionFile.content(),
                    extensionFile.filename(),
                    userId,
                    installPrivately == true,
                    canViewPrivate,
                )

            val dbExtension =
                transaction {
                    ExtensionTable
                        .getWithUserData(userId)
                        .selectAll()
                        .where { ExtensionTable.pkgName eq pkgName }
                        .first()
                        .let { ExtensionType(it, canViewPrivate) }
                }

            InstallExternalExtensionPayload(
                clientMutationId,
                extension = dbExtension,
            )
        }
    }
}
