package suwayomi.tachidesk.server

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.nimbusds.oauth2.sdk.id.State
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.op.OIDCProviderMetadata
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.reactivecircus.cache4k.Cache
import io.javalin.config.RoutesConfig
import io.javalin.http.Context
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.global.impl.util.Jwt
import suwayomi.tachidesk.global.model.table.UserAccountTable
import suwayomi.tachidesk.graphql.types.AuthMode
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.getAttribute
import suwayomi.tachidesk.server.user.UserType
import suwayomi.tachidesk.server.util.ServerSubpath
import java.io.File
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal class OidcLogin private constructor(
    private val provider: OidcProvider,
    private val path: String,
) {
    private class Attempt(
        val metadata: OIDCProviderMetadata,
        val nonce: Nonce,
        val verifier: CodeVerifier,
        val browser: String,
    )

    private val attempts =
        Cache
            .Builder<String, Attempt>()
            .expireAfterWrite(5.minutes)
            .maximumCacheSize(1024)
            .build()

    private class Grant(
        val userId: Int,
        val browser: String,
    )

    private val grants =
        Cache
            .Builder<String, Grant>()
            .expireAfterWrite(30.seconds)
            .maximumCacheSize(1024)
            .build()

    private fun Context.setOidcCookie(
        name: String,
        value: String,
        age: Int,
    ) {
        res().addHeader("Set-Cookie", "$name=$value; Path=/; Max-Age=$age; Secure; HttpOnly; SameSite=Lax")
    }

    private fun start(ctx: Context) {
        require(ctx.cookieMap().keys.count { it.startsWith("__Host-oidc-") } < 8)
        val state = State(32)
        val attempt = Attempt(provider.discover(), Nonce(), CodeVerifier(), State(32).value)
        val url = provider.authorize(attempt.metadata, state, attempt.nonce, attempt.verifier)
        attempts.put(state.value, attempt)
        ctx.setOidcCookie("__Host-oidc-${state.value}", attempt.browser, 300)
        ctx.redirect(url)
    }

    private fun callback(ctx: Context) {
        val query = ctx.queryParamMap()
        require(query.values.all { it.size == 1 })
        val state = query.getValue("state").single()
        val cookie = "__Host-oidc-$state"
        val attempt =
            synchronized(attempts) {
                val pending = requireNotNull(attempts.get(state))
                require(ctx.cookie(cookie) == pending.browser)
                attempts.invalidate(state)
                pending
            }
        ctx.setOidcCookie(cookie, "", 0)
        require("error" !in query)
        val issuer = query["iss"]?.single()
        require(issuer != null || !attempt.metadata.supportsAuthorizationResponseIssuerParam())
        require(issuer == null || issuer == attempt.metadata.issuer.value)
        val code = query.getValue("code").single()
        require(code.isNotBlank())
        val userId = provider.exchange(attempt.metadata, code, attempt.nonce, attempt.verifier)
        val selector = State(32).value
        val grant = Grant(userId, State(32).value)
        grants.put(selector, grant)
        ctx.setOidcCookie("__Host-oidc-grant-$selector", grant.browser, 30)
        ctx.redirect(ServerSubpath.asRootPath() + "?oidc=complete&oidcAttempt=$selector")
    }

    private fun redeem(ctx: Context) {
        require(
            ctx
                .req()
                .getHeaders("Origin")
                .toList()
                .single() == provider.origin,
        )
        require(
            ctx
                .req()
                .getHeaders("X-Suwayomi-OIDC")
                .toList()
                .single() == "redeem",
        )
        val selector =
            ctx
                .req()
                .getHeaders("X-Suwayomi-OIDC-Attempt")
                .toList()
                .single()
        val cookie = "__Host-oidc-grant-$selector"
        val userId =
            synchronized(grants) {
                val grant = requireNotNull(grants.get(selector))
                require(ctx.cookie(cookie) == grant.browser)
                grants.invalidate(selector)
                grant.userId
            }
        ctx.setOidcCookie(cookie, "", 0)
        require(transaction { UserAccountTable.selectAll().where { UserAccountTable.id eq userId }.any() })
        ctx.json(runBlocking { Jwt.generateJwt(userId) })
    }

    private fun handle(
        ctx: Context,
        endpoint: String,
        handler: (Context) -> Unit,
    ) {
        ctx.header("Cache-Control", "no-store")
        ctx.header("Referrer-Policy", "no-referrer")
        val mode = serverConfig.authMode.value
        if (!mode.usesUserAccounts || ctx.req().requestURI != "$path/$endpoint") {
            ctx.status(404)
            return
        }
        try {
            require(ctx.getAttribute(Attribute.TachideskUser) is UserType.Visitor)
            handler(ctx)
        } catch (_: Exception) {
            // Provider errors can contain credentials. Never forward them to the browser or logs.
            if (endpoint == "callback" || (endpoint == "start" && mode == AuthMode.OIDC_ONLY)) {
                redirectToError(ctx)
            } else {
                ctx.status(401)
            }
        }
    }

    companion object {
        private val logger = KotlinLogging.logger {}

        private fun redirectToError(ctx: Context) {
            ctx.redirect(ServerSubpath.asRootPath() + "?oidc=error")
        }

        fun register(routes: RoutesConfig) {
            val path = ServerSubpath.maybeAddAsPrefix("/api/auth/oidc")
            val file = File(ApplicationDirs().dataRoot, "oidc.conf")
            val login =
                if (file.isFile) {
                    try {
                        OidcLogin(OidcProvider(file, "$path/callback"), path)
                    } catch (_: Exception) {
                        logger.warn { "Invalid oidc.conf. OpenID Connect sign-in is disabled." }
                        null
                    }
                } else {
                    null
                }
            routes.get(path) { ctx ->
                ctx.header("Cache-Control", "no-store")
                val mode = serverConfig.authMode.value
                val required = mode == AuthMode.OIDC_ONLY
                ctx.json(mapOf("enabled" to (required || (login != null && mode.usesUserAccounts)), "required" to required))
            }
            if (login != null) {
                routes.get("$path/start") { login.handle(it, "start", login::start) }
                routes.get("$path/callback") { login.handle(it, "callback", login::callback) }
                routes.post("$path/redeem") { login.handle(it, "redeem", login::redeem) }
            } else {
                for (endpoint in listOf("start", "callback")) {
                    routes.get("$path/$endpoint") { ctx ->
                        ctx.header("Cache-Control", "no-store")
                        if (serverConfig.authMode.value == AuthMode.OIDC_ONLY && ctx.req().requestURI == "$path/$endpoint") {
                            ctx.header("Referrer-Policy", "no-referrer")
                            redirectToError(ctx)
                        } else {
                            ctx.status(404)
                        }
                    }
                }
            }
        }
    }
}
