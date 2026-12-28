package suwayomi.tachidesk.server

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.javalin.Javalin
import io.javalin.apibuilder.ApiBuilder.path
import io.javalin.json.JavalinJackson3
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import suwayomi.tachidesk.graphql.GraphQL
import suwayomi.tachidesk.graphql.types.AuthMode
import suwayomi.tachidesk.server.JavalinSetup.defineCore
import suwayomi.tachidesk.test.GraphQLTest
import tools.jackson.databind.ObjectMapper
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcFlowTest : GraphQLTest() {
    private fun assertOidcCookie(
        header: String,
        maxAge: Int,
    ): String {
        val parts = header.split(';').map(String::trim)
        val attributes =
            parts.drop(1).associate {
                it.substringBefore('=').lowercase() to it.substringAfter('=', "")
            }
        assertTrue(parts.first().startsWith("__Host-oidc-"))
        assertEquals("/", attributes["path"])
        assertEquals(maxAge.toString(), attributes["max-age"])
        assertTrue("secure" in attributes)
        assertTrue("httponly" in attributes)
        assertEquals("lax", attributes["samesite"]?.lowercase())
        assertFalse("domain" in attributes)
        return parts.first()
    }

    private val http = OkHttpClient.Builder().followRedirects(false).build()
    private val key = RSAKeyGenerator(2048).keyID("test").generate()
    private val provider = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val issuer = "https://127.0.0.1:${provider.address.port}"
    private val origin = "https://reader.example:8443"
    private val callback = "$origin/api/auth/oidc/callback"
    private val codes = mutableMapOf<String, Pair<String, String>>()
    private val discoveryAvailable = AtomicBoolean(false)
    private val exchanges =
        java.util.concurrent.atomic
            .AtomicInteger()

    private fun serveProvider(trustStore: File) {
        val cert =
            HeldCertificate
                .Builder()
                .rsa2048()
                .addSubjectAlternativeName("127.0.0.1")
                .build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        provider.httpsConfigurator = HttpsConfigurator(tls.sslContext())
        val store = KeyStore.getInstance("PKCS12")
        store.load(null)
        store.setCertificateEntry("issuer", cert.certificate)
        trustStore.outputStream().use { store.store(it, "changeit".toCharArray()) }
        provider.createContext("/") { exchange ->
            val json =
                when (exchange.requestURI.path) {
                    "/.well-known/openid-configuration" -> {
                        if (!discoveryAvailable.get()) {
                            exchange.sendResponseHeaders(503, -1)
                            exchange.close()
                            return@createContext
                        }
                        """
                        {"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token",
                        "jwks_uri":"$issuer/keys","subject_types_supported":["public"],"response_types_supported":["code"],
                        "id_token_signing_alg_values_supported":["RS256"],"code_challenge_methods_supported":["S256"],
                        "authorization_response_iss_parameter_supported":true,
                        "token_endpoint_auth_methods_supported":["none"]}
                        """.trimIndent()
                    }

                    "/keys" -> {
                        JWKSet(key.toPublicJWK()).toString()
                    }

                    "/token" -> {
                        val fields =
                            exchange.requestBody.bufferedReader().readText().split('&').associate {
                                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
                            }
                        val code = fields.getValue("code")
                        if (code == "unavailable") {
                            exchanges.incrementAndGet()
                            exchange.responseHeaders.add("Retry-After", "0")
                            exchange.sendResponseHeaders(503, -1)
                            exchange.close()
                            return@createContext
                        }
                        val (challenge, nonce) = codes.getValue(code)
                        val digest = MessageDigest.getInstance("SHA-256").digest(fields.getValue("code_verifier").toByteArray())
                        check(Base64.getUrlEncoder().withoutPadding().encodeToString(digest) == challenge)
                        check(fields["redirect_uri"] == callback && fields["client_id"] == "reader")
                        val now = Instant.now()
                        val claims =
                            JWTClaimsSet
                                .Builder()
                                .issuer(if (code == "issuer") "https://other.example" else issuer)
                                .audience(if (code == "audience") "other" else "reader")
                                .subject(if (code == "unknown" || code == "admin") code else "reader")
                                .issueTime(Date.from(now.minusSeconds(120)))
                                .expirationTime(Date.from(if (code == "expired") now.minusSeconds(60) else now.plusSeconds(60)))
                                .claim("nonce", if (code == "nonce") "wrong" else nonce)
                                .claim("azp", if (code == "azp") "other" else "reader")
                                .build()
                        val token = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(), claims)
                        token.sign(RSASSASigner(if (code == "signature") RSAKeyGenerator(2048).generate() else key))
                        """{"access_token":"unused","token_type":"Bearer","id_token":"${token.serialize()}"}"""
                    }

                    else -> {
                        error("Unexpected endpoint")
                    }
                }
            val bytes = json.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        provider.start()
    }

    @Test
    fun signedLoginsStayBoundToTheirBrowserAndAccount() {
        val trustStore = Files.createTempFile("oidc", ".p12").toFile()
        val originalTls = System.getProperty("javax.net.ssl.trustStore")
        val originalPassword = System.getProperty("javax.net.ssl.trustStorePassword")
        val originalMode = serverConfig.authMode.value
        val file = File(ApplicationDirs().dataRoot, "oidc.conf")
        check(!file.exists())
        val reader = createTestUser("oidc-reader")
        try {
            serverConfig.authMode.value = AuthMode.OIDC_ONLY
            serveProvider(trustStore)
            System.setProperty("javax.net.ssl.trustStore", trustStore.path)
            System.setProperty("javax.net.ssl.trustStorePassword", "changeit")
            file.writeText(
                """
                issuer = "$issuer"
                origin = "https://Reader.Example:8443"
                clientId = "reader"
                accounts = [{issuer = "$issuer", subject = "admin", userId = 1}, {issuer = "$issuer", subject = "reader", userId = $reader}]
                """.trimIndent(),
            )
            val app =
                Javalin
                    .create {
                        it.jsonMapper(JavalinJackson3())
                        it.routes.defineCore()
                        it.routes.apiBuilder { path("api/") { GraphQL.defineEndpoints() } }
                    }.start("127.0.0.1", 0)
            try {
                val root = "http://127.0.0.1:${app.port()}/api"
                val cookies = mutableListOf<String>()
                val start = Request.Builder().url("$root/auth/oidc/start").build()
                http.newCall(start).execute().use {
                    assertEquals(302, it.code)
                    assertEquals("/?oidc=error", it.header("Location"))
                    assertEquals("no-store", it.header("Cache-Control"))
                }
                serverConfig.authMode.value = AuthMode.UI_LOGIN
                http.newCall(start).execute().use { assertEquals(401, it.code) }
                serverConfig.authMode.value = AuthMode.OIDC_ONLY
                discoveryAvailable.set(true)

                fun graphUserId(accessToken: String): Int {
                    val query = """{"query":"{ user { id } }"}""".toRequestBody("application/json".toMediaType())
                    val graph =
                        Request
                            .Builder()
                            .url("$root/graphql")
                            .header("Authorization", "Bearer $accessToken")
                            .post(query)
                            .build()
                    return http.newCall(graph).execute().use {
                        ObjectMapper().readTree(it.body.string()).at("/data/user/id").asInt()
                    }
                }

                fun complete(code: String): String? {
                    val (auth, browser) =
                        http.newCall(start).execute().use {
                            assertEquals(302, it.code)
                            it.header("Location")!!.toHttpUrl() to assertOidcCookie(it.headers("Set-Cookie").single(), 300)
                        }
                    assertEquals("S256", auth.queryParameter("code_challenge_method"))
                    assertEquals("openid", auth.queryParameter("scope"))
                    assertEquals(callback, auth.queryParameter("redirect_uri"))
                    assertNull(auth.queryParameter("code_verifier"))
                    codes[code] = auth.queryParameter("code_challenge")!! to auth.queryParameter("nonce")!!
                    val url = "$root/auth/oidc/callback?code=$code&state=${auth.queryParameter("state")}&iss=$issuer"
                    val request =
                        Request
                            .Builder()
                            .url(url)
                            .header("Cookie", browser)
                            .build()
                    http.newCall(request.newBuilder().removeHeader("Cookie").build()).execute().use {
                        assertEquals("/?oidc=error", it.header("Location"))
                    }
                    if (code == "missing-iss" || code == "wrong-iss") {
                        val invalid =
                            if (code ==
                                "missing-iss"
                            ) {
                                url.substringBefore("&iss=")
                            } else {
                                url.replace("&iss=$issuer", "&iss=https://other.example")
                            }
                        http.newCall(request.newBuilder().url(invalid).build()).execute().use {
                            assertEquals("/?oidc=error", it.header("Location"))
                        }
                        return null
                    }
                    val selector =
                        http.newCall(request).execute().use {
                            val result = (origin + it.header("Location")).toHttpUrl()
                            val selector = result.queryParameter("oidcAttempt")
                            val headers = it.headers("Set-Cookie")
                            val cleared = assertOidcCookie(headers.first(), 0)
                            assertTrue(cleared == browser.substringBefore('=') + "=")
                            if (selector != null) {
                                assertEquals(2, headers.size)
                                cookies.add(assertOidcCookie(headers.last(), 30))
                            } else {
                                assertEquals(1, headers.size)
                            }
                            selector
                        }
                    http.newCall(request).execute().use { assertEquals("/?oidc=error", it.header("Location")) }
                    return selector
                }

                fun redeem(
                    selector: String,
                    expected: Int,
                    requestOrigin: String = origin,
                    cookie: String? = cookies.joinToString("; "),
                ): Int? {
                    val request =
                        Request
                            .Builder()
                            .url("$root/auth/oidc/redeem")
                            .apply { if (cookie != null) header("Cookie", cookie) }
                            .header("Origin", requestOrigin)
                            .header("X-Suwayomi-OIDC", "redeem")
                            .header("X-Suwayomi-OIDC-Attempt", selector)
                            .post(ByteArray(0).toRequestBody())
                            .build()
                    val tokens =
                        http.newCall(request).execute().use {
                            assertEquals(expected, it.code)
                            if (it.code != 200) return null
                            val cleared = assertOidcCookie(it.headers("Set-Cookie").single(), 0)
                            assertTrue(cleared == "__Host-oidc-grant-$selector=")
                            ObjectMapper().readTree(it.body.string())
                        }
                    val userId = graphUserId(tokens.get("accessToken").asString())
                    val refreshToken = tokens.get("refreshToken").asString()
                    val refresh =
                        Request
                            .Builder()
                            .url("$root/graphql")
                            .post(
                                """{"query":"mutation { refreshToken(input: {refreshToken: \"$refreshToken\"}) { accessToken } }"}"""
                                    .toRequestBody("application/json".toMediaType()),
                            ).build()
                    val token =
                        http.newCall(refresh).execute().use {
                            ObjectMapper().readTree(it.body.string()).at("/data/refreshToken/accessToken").asString()
                        }
                    assertEquals(userId, graphUserId(token))
                    return userId
                }

                val first = complete("admin")!!
                val second = complete("reader")!!
                assertNull(redeem(first, 401, cookie = null))
                assertNull(redeem(first, 401, cookie = cookies.last()))
                assertNull(redeem(second, 401, cookie = cookies.first()))
                assertNull(redeem(first, 401, "https://other.example"))
                assertEquals(reader, redeem(second, 200))
                assertEquals(1, redeem(first, 200))
                assertNull(redeem(first, 401))
                assertNull(complete("missing-iss"))
                assertNull(complete("wrong-iss"))
                for (failure in listOf("nonce", "issuer", "audience", "azp", "expired", "signature", "unknown")) {
                    assertNull(complete(failure))
                }
                assertNull(complete("unavailable"))
                assertEquals(1, exchanges.get())
                serverConfig.authMode.value = AuthMode.UI_LOGIN
                assertEquals(reader, redeem(complete("optional")!!, 200))
            } finally {
                app.stop()
            }
        } finally {
            provider.stop(0)
            if (originalTls == null) {
                System.clearProperty("javax.net.ssl.trustStore")
            } else {
                System.setProperty("javax.net.ssl.trustStore", originalTls)
            }
            if (originalPassword == null) {
                System.clearProperty("javax.net.ssl.trustStorePassword")
            } else {
                System.setProperty("javax.net.ssl.trustStorePassword", originalPassword)
            }
            trustStore.delete()
            serverConfig.authMode.value = originalMode
            file.delete()
        }
    }
}
