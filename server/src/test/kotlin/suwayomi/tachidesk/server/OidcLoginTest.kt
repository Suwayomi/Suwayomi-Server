package suwayomi.tachidesk.server

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.javalin.Javalin
import io.javalin.apibuilder.ApiBuilder.path
import io.javalin.json.JavalinJackson3
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import suwayomi.tachidesk.graphql.GraphQL
import suwayomi.tachidesk.graphql.types.AuthMode
import suwayomi.tachidesk.opds.OpdsAPI
import suwayomi.tachidesk.server.JavalinSetup.defineCore
import suwayomi.tachidesk.test.GraphQLTest
import tools.jackson.databind.ObjectMapper
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcLoginTest : GraphQLTest() {
    private val client = OkHttpClient.Builder().followRedirects(false).build()

    @Test
    fun requiredOidcKeepsPasswordLoginDisabledWithoutProviderConfiguration() {
        val original = serverConfig.authMode.value
        val file = File(ApplicationDirs().dataRoot, "oidc.conf")
        check(!file.exists())
        val mapper = ObjectMapper()
        val app =
            Javalin
                .create {
                    it.jsonMapper(JavalinJackson3())
                    it.routes.defineCore()
                    it.routes.apiBuilder {
                        path("api/") {
                            GraphQL.defineEndpoints()
                            OpdsAPI.defineEndpoints()
                        }
                    }
                }.start("127.0.0.1", 0)
        val base = "http://127.0.0.1:${app.port()}"

        fun graphqlHttp(
            query: String,
            token: String? = null,
        ) = client
            .newCall(
                Request
                    .Builder()
                    .url("$base/api/graphql")
                    .apply { if (token != null) header("Authorization", "Bearer $token") }
                    .post(mapper.writeValueAsString(mapOf("query" to query)).toRequestBody("application/json".toMediaType()))
                    .build(),
            ).execute()
            .use { mapper.readTree(it.body.string()) }

        val login = """mutation { login(input: {username: "admin", password: "password"}) { accessToken } }""" // betterleaks:allow
        try {
            serverConfig.authMode.value = AuthMode.UI_LOGIN
            val admin = graphqlHttp(login).at("/data/login/accessToken").asString()
            val reader = createTestUser("oidc-recovery-reader")
            val recovery =
                graphqlHttp("""mutation { createRecoveryCode(input: {userId: $reader}) { code } }""", admin)
                    .at("/data/createRecoveryCode/code")
                    .asString()
            val registration =
                graphqlHttp("""mutation { createRegistrationCode(input: {}) { code } }""", admin)
                    .at("/data/createRegistrationCode/code")
                    .asString()
            val redeemRecovery =
                """mutation { redeemRecoveryCode(input: {code: "$recovery", newPassword: "replacement"})""" + // betterleaks:allow
                    " { accessToken } }"
            val redeemRegistration =
                """mutation { redeemRegistrationCode(input: {code: "$registration", """ +
                    """username: "oidc-invite", password: "password"}) { accessToken } }""" // betterleaks:allow

            serverConfig.authMode.value = AuthMode.from("oidc_only")
            assertEquals("""{"enabled":true,"required":true}""", capability(expectRetry = true))
            file.writeText("clientId = 123")
            assertEquals("""{"enabled":true,"required":true}""", capability(expectRetry = true))
            for (mutation in listOf(login, redeemRecovery, redeemRegistration)) {
                assertTrue(graphqlHttp(mutation).at("/errors/0/message").asString().contains("Forbidden"))
            }
            val credentials = Credentials.basic(serverConfig.authUsername.value, serverConfig.authPassword.value)
            val basic = Request.Builder().url("$base/api/opds/v1.2").header("Authorization", credentials)
            client.newCall(basic.build()).execute().use {
                assertEquals(401, it.code)
                assertNull(it.header("WWW-Authenticate"))
            }
            val form = Request.Builder().url("$base/login.html")
            client.newCall(form.build()).execute().use { assertEquals(403, it.code) }
            client.newCall(form.post(ByteArray(0).toRequestBody()).build()).execute().use { assertEquals(403, it.code) }

            serverConfig.authMode.value = AuthMode.UI_LOGIN
            client.newCall(basic.build()).execute().use { assertEquals(200, it.code) }
            assertTrue(graphqlHttp(login).at("/data/login/accessToken").isString)
            assertTrue(graphqlHttp(redeemRecovery).at("/data/redeemRecoveryCode/accessToken").isString)
            assertTrue(graphqlHttp(redeemRegistration).at("/data/redeemRegistrationCode/accessToken").isString)
        } finally {
            app.stop()
            file.delete()
            serverConfig.authMode.value = original
        }
    }

    @Test
    fun oidcRequiresExplicitConfigurationAndUiLogin() {
        val original = serverConfig.authMode.value
        val file = File(ApplicationDirs().dataRoot, "oidc.conf")
        check(!file.exists())
        try {
            serverConfig.authMode.value = AuthMode.UI_LOGIN
            assertEquals("""{"enabled":false,"required":false}""", capability())
            file.writeText(
                """
                issuer = "https://issuer.example"
                clientId = "reader"
                origin = "https://reader.example"
                accounts = [{ issuer = "https://issuer.example", subject = "alice", userId = 1 }]
                """.trimIndent(),
            )
            assertEquals("""{"enabled":true,"required":false}""", capability())
            rejectsUnsolicitedRequests()
            val settings = file.readText()
            for (invalid in listOf(
                settings.replace("userId = 1", "userId = 1.9"),
                settings.replace("userId = 1", "userId = 2147483647"),
                settings.replace("subject = \"alice\"", "subject = 123"),
                settings.replaceFirst("issuer = \"https://issuer.example\"", "issuer = \"https://other.example\""),
            )) {
                file.writeText(invalid)
                assertEquals("""{"enabled":false,"required":false}""", capability())
            }
            file.writeText(settings)
            serverConfig.authMode.value = AuthMode.NONE
            assertEquals("""{"enabled":false,"required":false}""", capability())
            val app = Javalin.create { it.routes.defineCore() }.start("127.0.0.1", 0)
            try {
                val base = "http://127.0.0.1:${app.port()}/api/auth/oidc"
                for (endpoint in listOf("start", "callback", "redeem")) {
                    val request = Request.Builder().url("$base/$endpoint")
                    if (endpoint == "redeem") request.post(ByteArray(0).toRequestBody())
                    client.newCall(request.build()).execute().use { assertEquals(404, it.code) }
                }
            } finally {
                app.stop()
            }
        } finally {
            file.delete()
            serverConfig.authMode.value = original
        }
    }

    private fun rejectsUnsolicitedRequests() {
        val app = Javalin.create { it.routes.defineCore() }.start("127.0.0.1", 0)
        try {
            val base = "http://127.0.0.1:${app.port()}/api/auth/oidc"
            val callback = Request.Builder().url("$base/callback?state=unknown&code=unused").build()
            client.newCall(callback).execute().use {
                assertEquals(302, it.code)
                assertEquals("/?oidc=error", it.header("Location"))
                assertEquals("no-store", it.header("Cache-Control"))
                assertEquals(null, it.header("Set-Cookie"))
            }
            val redeem =
                Request
                    .Builder()
                    .url("$base/redeem")
                    .post(ByteArray(0).toRequestBody())
                    .header("Origin", "https://reader.example")
                    .header("X-Suwayomi-OIDC", "redeem")
                    .build()
            client.newCall(redeem).execute().use { assertEquals(401, it.code) }
        } finally {
            app.stop()
        }
    }

    private fun capability(expectRetry: Boolean = false): String {
        val app = Javalin.create { it.routes.defineCore() }.start("127.0.0.1", 0)
        try {
            val base = "http://127.0.0.1:${app.port()}/api/auth/oidc"
            if (expectRetry) {
                for (endpoint in listOf("start", "callback?state=previous&code=unused")) {
                    val retry = Request.Builder().url("$base/$endpoint").build()
                    client.newCall(retry).execute().use {
                        assertEquals(302, it.code)
                        assertEquals("/?oidc=error", it.header("Location"))
                        assertEquals("no-store", it.header("Cache-Control"))
                        assertEquals("no-referrer", it.header("Referrer-Policy"))
                    }
                }
            }
            val request = Request.Builder().url(base).build()
            return client.newCall(request).execute().use {
                assertEquals(200, it.code)
                it.body.string()
            }
        } finally {
            app.stop()
        }
    }
}
