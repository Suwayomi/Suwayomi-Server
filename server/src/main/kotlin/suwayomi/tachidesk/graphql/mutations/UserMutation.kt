@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

import com.expediagroup.graphql.generator.annotations.GraphQLDescription
import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import graphql.schema.DataFetchingEnvironment
import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.global.impl.sync.SQL_ID_CHUNK_SIZE
import suwayomi.tachidesk.global.impl.util.Bcrypt
import suwayomi.tachidesk.global.impl.util.Jwt
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.global.model.table.UserCodeTable
import suwayomi.tachidesk.global.model.table.UserPermissionsTable
import suwayomi.tachidesk.global.model.table.UserRolesTable
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.directives.RequirePermissions
import suwayomi.tachidesk.graphql.server.getAttribute
import suwayomi.tachidesk.manga.impl.Chapter
import suwayomi.tachidesk.manga.impl.extension.Extension
import suwayomi.tachidesk.manga.impl.sync.KoreaderSyncService
import suwayomi.tachidesk.manga.impl.track.tracker.TrackerManager
import suwayomi.tachidesk.manga.impl.util.lang.isNotEmpty
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.ExtensionTable
import suwayomi.tachidesk.manga.model.table.ExtensionUserTable
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.future
import suwayomi.tachidesk.server.settings.UserSettings
import suwayomi.tachidesk.server.user.SessionVersion
import suwayomi.tachidesk.server.user.UserCodePurpose
import suwayomi.tachidesk.server.user.UserCodeService
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.UserRole
import suwayomi.tachidesk.server.user.UserType
import java.util.concurrent.CompletableFuture
import kotlin.time.Clock
import suwayomi.tachidesk.graphql.types.UserType as GqlUserType

class UserMutation {
    data class LoginInput(
        val clientMutationId: String? = null,
        val username: String,
        val password: String,
    )

    data class LoginPayload(
        val clientMutationId: String?,
        val accessToken: String,
        val refreshToken: String,
    )

    fun login(
        dataFetchingEnvironment: DataFetchingEnvironment,
        input: LoginInput,
    ): CompletableFuture<LoginPayload> {
        if (dataFetchingEnvironment.getAttribute(Attribute.TachideskUser) !is UserType.Visitor) {
            throw IllegalArgumentException("Cannot login while already logged-in")
        }

        val user =
            transaction {
                UserAccountTable
                    .selectAll()
                    .where { UserAccountTable.username.lowerCase() eq input.username.lowercase() }
                    .firstOrNull()
            }
        if (user != null && Bcrypt.verify(user[UserAccountTable.password], input.password)) {
            return future {
                val jwt = Jwt.generateJwt(user[UserAccountTable.id].value)
                LoginPayload(
                    clientMutationId = input.clientMutationId,
                    accessToken = jwt.accessToken,
                    refreshToken = jwt.refreshToken,
                )
            }
        } else {
            throw Exception("Incorrect username or password.")
        }
    }

    data class RefreshTokenInput(
        val clientMutationId: String? = null,
        val refreshToken: String,
    )

    data class RefreshTokenPayload(
        val clientMutationId: String?,
        val accessToken: String,
    )

    fun refreshToken(input: RefreshTokenInput): CompletableFuture<RefreshTokenPayload> =
        future {
            val accessToken = Jwt.refreshJwt(input.refreshToken)

            RefreshTokenPayload(
                clientMutationId = input.clientMutationId,
                accessToken = accessToken,
            )
        }

    data class RegisterInput(
        val clientMutationId: String? = null,
        val username: String,
        val password: String,
        val userPermissions: List<UserPermission>? = null,
    )

    data class RegisterPayload(
        val clientMutationId: String?,
    )

    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_USERS)
    fun register(input: RegisterInput): RegisterPayload {
        val (clientMutationId, username, password, userPermissions) = input

        val userExists =
            transaction {
                UserAccountTable
                    .selectAll()
                    .where { UserAccountTable.username.lowerCase() eq username.lowercase() }
                    .isNotEmpty()
            }
        if (userExists) {
            throw Exception("Username already exists")
        } else {
            UserCodeService.createUser(username, password, userPermissions)
        }

        return RegisterPayload(
            clientMutationId = clientMutationId,
        )
    }

    data class CreateRecoveryCodeInput(
        val clientMutationId: String? = null,
        val userId: Int,
    )

    data class CreateRecoveryCodePayload(
        val clientMutationId: String?,
        val code: String,
        val expiresAt: Long,
    )

    @GraphQLDescription("Issues a one-time recovery code bound to CreateRecoveryCodeInput.userId.")
    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_USERS)
    fun createRecoveryCode(
        @GraphQLIgnore
        userId: Int,
        input: CreateRecoveryCodeInput,
    ): CreateRecoveryCodePayload {
        val issued = UserCodeService.createRecoveryCode(input.userId, userId)

        return CreateRecoveryCodePayload(
            clientMutationId = input.clientMutationId,
            code = issued.code,
            expiresAt = issued.expiresAt,
        )
    }

    data class CreateRegistrationCodeInput(
        val clientMutationId: String? = null,
        val permissions: List<UserPermission>? = null,
    )

    data class CreateRegistrationCodePayload(
        val clientMutationId: String?,
        val code: String,
        val expiresAt: Long,
    )

    @GraphQLDescription("Issues a one-time registration code.")
    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_USERS)
    fun createRegistrationCode(
        @GraphQLIgnore
        userId: Int,
        input: CreateRegistrationCodeInput,
    ): CreateRegistrationCodePayload {
        val issued = UserCodeService.createRegistrationCode(userId, input.permissions)

        return CreateRegistrationCodePayload(
            clientMutationId = input.clientMutationId,
            code = issued.code,
            expiresAt = issued.expiresAt,
        )
    }

    data class RevokeUserCodeInput(
        val clientMutationId: String? = null,
        val id: Int,
    )

    data class RevokeUserCodePayload(
        val clientMutationId: String?,
    )

    @GraphQLDescription("Revokes an outstanding user code.")
    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_USERS)
    fun revokeUserCode(input: RevokeUserCodeInput): RevokeUserCodePayload {
        UserCodeService.revokeCode(input.id)

        return RevokeUserCodePayload(
            clientMutationId = input.clientMutationId,
        )
    }

    data class RedeemRecoveryCodeInput(
        val clientMutationId: String? = null,
        val code: String,
        val newPassword: String,
    )

    data class RedeemRecoveryCodePayload(
        val clientMutationId: String?,
        val user: GqlUserType,
        val accessToken: String,
        val refreshToken: String,
    )

    @GraphQLDescription("Redeems a recovery code with a self-chosen new password.")
    fun redeemRecoveryCode(input: RedeemRecoveryCodeInput): CompletableFuture<RedeemRecoveryCodePayload> {
        val redeemedUserId = UserCodeService.redeemRecoveryCode(input.code, input.newPassword)

        return future {
            val jwt = Jwt.generateJwt(redeemedUserId)
            val user =
                transaction {
                    UserAccountTable
                        .selectAll()
                        .where { UserAccountTable.id eq redeemedUserId }
                        .first()
                        .let { GqlUserType(it) }
                }

            RedeemRecoveryCodePayload(
                clientMutationId = input.clientMutationId,
                user = user,
                accessToken = jwt.accessToken,
                refreshToken = jwt.refreshToken,
            )
        }
    }

    data class RedeemRegistrationCodeInput(
        val clientMutationId: String? = null,
        val code: String,
        val username: String,
        val password: String,
    )

    data class RedeemRegistrationCodePayload(
        val clientMutationId: String?,
        val user: GqlUserType,
        val accessToken: String,
        val refreshToken: String,
    )

    @GraphQLDescription("Redeems a registration code with a username and a self-chosen password.")
    fun redeemRegistrationCode(input: RedeemRegistrationCodeInput): CompletableFuture<RedeemRegistrationCodePayload> {
        val redeemedUserId =
            UserCodeService.redeemRegistrationCode(input.code, input.username, input.password)

        return future {
            val jwt = Jwt.generateJwt(redeemedUserId)
            val user =
                transaction {
                    UserAccountTable
                        .selectAll()
                        .where { UserAccountTable.id eq redeemedUserId }
                        .first()
                        .let { GqlUserType(it) }
                }

            RedeemRegistrationCodePayload(
                clientMutationId = input.clientMutationId,
                user = user,
                accessToken = jwt.accessToken,
                refreshToken = jwt.refreshToken,
            )
        }
    }

    data class UpdateUserInput(
        val clientMutationId: String? = null,
        val userId: Int,
        val permissions: List<UserPermission>? = null,
        val role: UserRole? = null,
    )

    data class UpdateUserPayload(
        val clientMutationId: String?,
        val user: GqlUserType,
    )

    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_USERS)
    fun updateUser(
        @GraphQLIgnore
        role: List<UserRole>,
        input: UpdateUserInput,
    ): UpdateUserPayload {
        val (clientMutationId, userId, permissions, newRole) = input
        require(userId != 1) {
            "The built-in admin user cannot be modified"
        }
        newRole?.let { newRole ->
            require(newRole != UserRole.VISITOR) {
                "The VISITOR role cannot be granted"
            }
            require(UserRole.ADMIN in role) {
                "Only ADMIN users can grant roles"
            }
        }

        transaction {
            UserAccountTable
                .selectAll()
                .where { UserAccountTable.id eq userId }
                .firstOrNull()
                ?: throw IllegalArgumentException("user $userId not found")

            if (permissions != null) {
                UserPermissionsTable.deleteWhere { UserPermissionsTable.user eq userId }

                UserPermissionsTable.batchInsert(permissions) { permission ->
                    this[UserPermissionsTable.user] = userId
                    this[UserPermissionsTable.permission] = permission.name
                }
            }

            if (newRole != null) {
                UserRolesTable.deleteWhere { UserRolesTable.user eq userId }

                UserRolesTable.insert {
                    it[UserRolesTable.user] = userId
                    it[UserRolesTable.role] = newRole.name
                }
            }
        }

        val user =
            transaction {
                UserAccountTable
                    .selectAll()
                    .where { UserAccountTable.id eq userId }
                    .first()
                    .let { GqlUserType(it) }
            }

        return UpdateUserPayload(
            clientMutationId = clientMutationId,
            user = user,
        )
    }

    data class DeleteUserInput(
        val clientMutationId: String? = null,
        val userId: Int,
    )

    data class DeleteUserPayload(
        val clientMutationId: String?,
    )

    @RequireAuth
    @RequirePermissions(UserPermission.MANAGE_USERS)
    fun deleteUser(
        @GraphQLIgnore
        userId: Int,
        @GraphQLIgnore
        role: List<UserRole>,
        input: DeleteUserInput,
    ): CompletableFuture<DeleteUserPayload> =
        future {
            val (clientMutationId, target) = input
            require(target != 1) {
                "The built-in admin user cannot be deleted"
            }
            require(target != userId) {
                "You cannot delete your own account"
            }
            if (UserRole.ADMIN !in role) {
                val targetIsAdmin =
                    transaction {
                        UserRolesTable
                            .selectAll()
                            .where { UserRolesTable.user eq target }
                            .any { it[UserRolesTable.role] == UserRole.ADMIN.name }
                    }
                require(!targetIsAdmin) {
                    "Only ADMIN users can delete ADMIN accounts"
                }
            }

            val (chapterIds, heldPkgs) =
                transaction {
                    val pkgs =
                        (ExtensionTable innerJoin ExtensionUserTable)
                            .select(ExtensionTable.pkgName)
                            .where { ExtensionUserTable.user eq target }
                            .map { it[ExtensionTable.pkgName] }
                    val ids =
                        ChapterUserTable
                            .select(ChapterUserTable.chapter)
                            .where { (ChapterUserTable.user eq target) and (ChapterUserTable.isDownloadRequested eq true) }
                            .map { it[ChapterUserTable.chapter].value }
                    UserCodeTable.update({
                        (UserCodeTable.user eq target) and
                            (UserCodeTable.type eq UserCodePurpose.RECOVERY.name) and
                            UserCodeTable.consumedAt.isNull()
                    }) {
                        it[UserCodeTable.consumedAt] = Clock.System.now().epochSeconds
                    }
                    if (UserAccountTable.deleteWhere { UserAccountTable.id eq target } == 0) {
                        throw IllegalArgumentException("user $target not found")
                    }
                    ids to pkgs
                }

            SessionVersion.forget(target)
            UserSettings.resetAll(target)
            TrackerManager.services.forEach { it.logout(target) }
            KoreaderSyncService.logout(target)
            heldPkgs.forEach { pkgName ->
                try {
                    Extension.uninstallIfOrphaned(pkgName)
                } catch (e: Exception) {
                    KotlinLogging.logger { }.error(e) { "Error removing extension $pkgName of deleted user $target" }
                }
            }
            chapterIds.chunked(SQL_ID_CHUNK_SIZE).forEach {
                try {
                    Chapter.deleteDownloadedChapters(target, it)
                } catch (e: Exception) {
                    KotlinLogging.logger { }.error(e) { "Error deleting downloads of deleted user $target" }
                }
            }

            DeleteUserPayload(
                clientMutationId = clientMutationId,
            )
        }

    data class SetPasswordInput(
        val clientMutationId: String? = null,
        val newPassword: String,
        val oldPassword: String,
    )

    data class SetPasswordPayload(
        val clientMutationId: String?,
    )

    @RequireAuth
    fun setPassword(
        @GraphQLIgnore
        userId: Int,
        input: SetPasswordInput,
    ): SetPasswordPayload {
        require(userId != 1) {
            "The built-in admin user's password is managed by the server auth settings"
        }

        val (clientMutationId, newPassword, oldPassword) = input
        transaction {
            val currentPassword =
                UserAccountTable
                    .select(UserAccountTable.password)
                    .where { UserAccountTable.id eq userId }
                    .first()[UserAccountTable.password]

            require(Bcrypt.verify(currentPassword, oldPassword)) {
                "The old password is incorrect"
            }

            UserAccountTable.update({ UserAccountTable.id eq userId }) {
                it[UserAccountTable.password] = Bcrypt.encryptPassword(newPassword)
            }

            // log the user out everywhere, revoking existing access and refresh tokens
            SessionVersion.bump(userId)
        }

        return SetPasswordPayload(
            clientMutationId = clientMutationId,
        )
    }
}
