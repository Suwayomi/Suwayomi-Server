package suwayomi.tachidesk.server

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.oauth2.sdk.ResponseType
import com.nimbusds.oauth2.sdk.Scope
import com.nimbusds.oauth2.sdk.auth.ClientAuthenticationMethod
import com.nimbusds.oauth2.sdk.auth.ClientSecretBasic
import com.nimbusds.oauth2.sdk.auth.Secret
import com.nimbusds.oauth2.sdk.http.HTTPResponse
import com.nimbusds.oauth2.sdk.id.ClientID
import com.nimbusds.oauth2.sdk.id.Issuer
import com.nimbusds.oauth2.sdk.id.State
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod
import com.nimbusds.oauth2.sdk.pkce.CodeVerifier
import com.nimbusds.openid.connect.sdk.AuthenticationRequest
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.OIDCTokenResponse
import com.nimbusds.openid.connect.sdk.op.OIDCProviderMetadata
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator
import com.typesafe.config.ConfigFactory
import io.github.reactivecircus.cache4k.Cache
import okhttp3.ConnectionPool
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.global.model.table.UserAccountTable
import java.io.File
import java.net.URI
import java.time.Instant
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.minutes

internal class OidcProvider(
    file: File,
    callbackPath: String,
) {
    private val config = ConfigFactory.parseFile(file)
    val origin =
        config
            .getString("origin")
            .toHttpUrl()
            .toString()
            .removeSuffix("/")
    private val issuer = Issuer(config.getString("issuer"))
    private val clientId = ClientID(config.getString("clientId"))
    private val secret = if (config.hasPath("clientSecret")) Secret(config.getString("clientSecret")) else null
    private val algorithm = if (config.hasPath("algorithm")) JWSAlgorithm.parse(config.getString("algorithm")) else JWSAlgorithm.RS256
    private val redirect = URI(origin + callbackPath)
    private val accounts =
        config.getConfigList("accounts").associate {
            val id = it.getValue("userId").unwrapped()
            require(id is Int && id > 0)
            val subject = it.getValue("subject").unwrapped()
            require(subject is String && subject.isNotBlank() && subject.length <= 255)
            require(it.getValue("issuer").unwrapped() == issuer.value)
            subject to id
        }

    init {
        val publicUrl = https(URI(config.getString("origin")))
        require(publicUrl.rawPath.isEmpty() && publicUrl.rawQuery == null)
        require(https(URI(issuer.value)).rawQuery == null)
        require(algorithm in setOf(JWSAlgorithm.RS256, JWSAlgorithm.ES256))
        require(accounts.isNotEmpty() && accounts.size == config.getConfigList("accounts").size)
        val ids = accounts.values.toSet()
        require(transaction { UserAccountTable.selectAll().where { UserAccountTable.id inList ids }.count() } == ids.size.toLong())
    }

    private fun https(uri: URI): URI {
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.rawFragment == null)
        return uri
    }

    private val slots = Semaphore(4)
    private val discovery = Cache.Builder<String, OIDCProviderMetadata>().expireAfterWrite(5.minutes).build()

    private fun fetch(request: Request): HTTPResponse {
        require(slots.tryAcquire())
        try {
            return http.newCall(request).execute().use { response ->
                require(response.code == 200)
                val body = response.body
                require(body.contentType()?.let { it.type == "application" && it.subtype in setOf("json", "jwk-set+json") } == true)
                val source = body.source()
                require(!source.request(1024L * 1024 + 1))
                HTTPResponse(200).apply {
                    setContentType("application/json")
                    this.body = source.readUtf8()
                }
            }
        } finally {
            slots.release()
        }
    }

    private fun get(uri: URI): String = fetch(Request.Builder().url(https(uri).toURL()).build()).body

    fun discover(): OIDCProviderMetadata {
        discovery.get(issuer.value)?.let { return it }
        val metadata = OIDCProviderMetadata.parse(get(OIDCProviderMetadata.resolveURL(issuer).toURI()))
        require(metadata.issuer.value == issuer.value)
        require(ResponseType.CODE in metadata.responseTypes)
        require(algorithm in metadata.idTokenJWSAlgs)
        val methods = metadata.codeChallengeMethods
        require(
            if (methods == null) {
                config.hasPath("supportsS256") && config.getBoolean("supportsS256")
            } else {
                CodeChallengeMethod.S256 in methods
            },
        )
        val authMethod = if (secret == null) ClientAuthenticationMethod.NONE else ClientAuthenticationMethod.CLIENT_SECRET_BASIC
        require(authMethod in (metadata.tokenEndpointAuthMethods ?: listOf(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)))
        https(metadata.authorizationEndpointURI)
        https(metadata.tokenEndpointURI)
        https(metadata.jwkSetURI)
        discovery.put(issuer.value, metadata)
        return metadata
    }

    fun authorize(
        metadata: OIDCProviderMetadata,
        state: State,
        nonce: Nonce,
        verifier: CodeVerifier,
    ): String =
        AuthenticationRequest
            .Builder(ResponseType.CODE, Scope("openid"), clientId, redirect)
            .endpointURI(metadata.authorizationEndpointURI)
            .state(state)
            .nonce(nonce)
            .codeChallenge(verifier, CodeChallengeMethod.S256)
            .build()
            .toURI()
            .toASCIIString()

    fun exchange(
        metadata: OIDCProviderMetadata,
        code: String,
        nonce: Nonce,
        verifier: CodeVerifier,
    ): Int {
        val form =
            FormBody
                .Builder()
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", redirect.toASCIIString())
                .add("code_verifier", verifier.value)
        val request = Request.Builder().url(metadata.tokenEndpointURI.toURL())
        if (secret == null) {
            form.add("client_id", clientId.value)
        } else {
            request.header("Authorization", ClientSecretBasic(clientId, secret).toHTTPAuthorizationHeader())
        }
        val body = form.build()
        val exchange =
            object : RequestBody() {
                override fun contentType() = body.contentType()

                override fun contentLength() = body.contentLength()

                override fun writeTo(sink: BufferedSink) = body.writeTo(sink)

                override fun isOneShot() = true
            }
        val response = OIDCTokenResponse.parse(fetch(request.post(exchange).build()))
        val token = response.oidcTokens.idToken
        require(token is SignedJWT && token.header.algorithm == algorithm)
        val keys = JWKSet.parse(get(metadata.jwkSetURI))
        val validator = IDTokenValidator(issuer, clientId, algorithm, keys)
        validator.maxClockSkew = 30
        val claims = validator.validate(token, nonce)
        require(claims.issuer.value == issuer.value)
        // This client trusts no additional audiences.
        require(claims.audience.single().value == clientId.value)
        require(claims.authorizedParty?.value?.let { it == clientId.value } != false)
        val now = Instant.now()
        require(!claims.issueTime.toInstant().isAfter(now.plusSeconds(30)))
        require(
            token.jwtClaimsSet.notBeforeTime
                ?.toInstant()
                ?.isAfter(now.plusSeconds(30)) != true,
        )
        return accounts.getValue(claims.subject.value)
    }

    private val http =
        OkHttpClient
            .Builder()
            // Avoid reusing a stale connection without retrying an ambiguous code exchange.
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
}
