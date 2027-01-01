@file:Suppress("RedundantNullableReturnType", "unused")

package suwayomi.tachidesk.graphql.mutations

import com.expediagroup.graphql.generator.annotations.GraphQLIgnore
import com.expediagroup.graphql.server.extensions.toGraphQLError
import graphql.execution.DataFetcherResult
import suwayomi.tachidesk.graphql.directives.RequireAuth
import suwayomi.tachidesk.graphql.types.PartialSettingsType
import suwayomi.tachidesk.graphql.types.Settings
import suwayomi.tachidesk.graphql.types.SettingsType
import suwayomi.tachidesk.server.settings.SettingsCompat
import suwayomi.tachidesk.server.settings.SettingsUpdater
import suwayomi.tachidesk.server.settings.SettingsValidator
import suwayomi.tachidesk.server.user.UserPermission
import suwayomi.tachidesk.server.user.hasPermission
import xyz.nulldev.ts.config.GlobalConfigManager

class SettingsMutation {
    data class SetSettingsInput(
        val clientMutationId: String? = null,
        val settings: PartialSettingsType,
    )

    data class SetSettingsPayload(
        val clientMutationId: String?,
        val settings: SettingsType,
    )

    @GraphQLIgnore
    fun updateSettings(
        settings: Settings,
        excludeSettings: Set<String> = emptySet(),
    ) {
        val validationErrors = SettingsValidator.validate(settings, true)
        if (validationErrors.isNotEmpty()) {
            throw Exception("Validation errors: ${validationErrors.joinToString("; ")}")
        }

        SettingsUpdater.updateAll(settings, excludeSettings)
    }

    @RequireAuth
    fun setSettings(
        @GraphQLIgnore
        userId: Int,
        @GraphQLIgnore
        permissions: List<UserPermission>,
        input: SetSettingsInput,
    ): DataFetcherResult<SetSettingsPayload> {
        val (clientMutationId, settings) = input

        SettingsCompat.applyMovedSettingsToUser(userId, settings)

        if (!permissions.hasPermission(UserPermission.MANAGE_SETTINGS)) {
            return DataFetcherResult
                .newResult<SetSettingsPayload>()
                .data(SetSettingsPayload(clientMutationId, SettingsType.masked(userId)))
                .build()
        }

        // The deprecated basicAuth* settings write through to authUsername/authPassword
        val credentialsRequested =
            settings.authUsername != null ||
                settings.authPassword != null ||
                settings.basicAuthUsername != null ||
                settings.basicAuthPassword != null

        val rejectedCredentials = userId != 1 && credentialsRequested

        val effectiveSettings =
            if (rejectedCredentials) {
                settings.copy(
                    authUsername = null,
                    authPassword = null,
                    basicAuthUsername = null,
                    basicAuthPassword = null,
                )
            } else {
                settings
            }

        updateSettings(effectiveSettings)

        return DataFetcherResult
            .newResult<SetSettingsPayload>()
            .data(SetSettingsPayload(clientMutationId, SettingsType(userId)))
            .also {
                if (rejectedCredentials) {
                    it.error(
                        Exception(
                            "Only the built-in admin can change the admin username and password; the change was ignored",
                        ).toGraphQLError(),
                    )
                }
            }.build()
    }

    data class ResetSettingsInput(
        val clientMutationId: String? = null,
    )

    data class ResetSettingsPayload(
        val clientMutationId: String?,
        val settings: SettingsType,
    )

    @RequireAuth
    fun resetSettings(
        @GraphQLIgnore
        userId: Int,
        @GraphQLIgnore
        permissions: List<UserPermission>,
        input: ResetSettingsInput,
    ): ResetSettingsPayload {
        val (clientMutationId) = input

        SettingsCompat.resetMovedUserSettings(userId)

        if (!permissions.hasPermission(UserPermission.MANAGE_SETTINGS)) {
            return ResetSettingsPayload(clientMutationId, SettingsType.masked(userId))
        }

        GlobalConfigManager.resetUserConfig()

        val settings = SettingsType.defaults()
        updateSettings(
            settings,
            if (userId != 1) ADMIN_CREDENTIAL_SETTINGS else emptySet(),
        )

        return ResetSettingsPayload(clientMutationId, SettingsType(userId))
    }

    companion object {
        private val ADMIN_CREDENTIAL_SETTINGS =
            setOf("authUsername", "authPassword", "basicAuthUsername", "basicAuthPassword")
    }
}
