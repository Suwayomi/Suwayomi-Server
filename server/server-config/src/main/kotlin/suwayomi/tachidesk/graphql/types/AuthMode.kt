package suwayomi.tachidesk.graphql.types

import com.expediagroup.graphql.generator.annotations.GraphQLDeprecated

enum class AuthMode {
    NONE,
    @GraphQLDeprecated("Please switch to another AuthMode")
    BASIC_AUTH,
    SIMPLE_LOGIN,
    UI_LOGIN,
    OIDC_ONLY,
    ;

    val usesUserAccounts: Boolean
        get() = this == UI_LOGIN || this == OIDC_ONLY

    companion object {
        fun from(channel: String): AuthMode = entries.find { it.name.equals(channel, ignoreCase = true) } ?: NONE
    }
}
