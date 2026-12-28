package suwayomi.tachidesk.server

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.javalin.Javalin
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import suwayomi.tachidesk.graphql.types.AuthMode
import suwayomi.tachidesk.server.JavalinSetup.defineCore
import suwayomi.tachidesk.test.ApplicationTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class OidcLoginTest : ApplicationTest() {
    private val client = OkHttpClient.Builder().followRedirects(false).build()

    @Test
    fun oidcRequiresExplicitConfigurationAndUiLogin() {
        val original = serverConfig.authMode.value
        val file = File(ApplicationDirs().dataRoot, "oidc.conf")
        check(!file.exists())
        try {
            serverConfig.authMode.value = AuthMode.UI_LOGIN
            assertEquals("""{"enabled":false}""", capability())
            file.writeText(
                """
                issuer = "https://issuer.example"
                clientId = "reader"
                origin = "https://reader.example"
                accounts = [{ issuer = "https://issuer.example", subject = "alice", userId = 1 }]
                """.trimIndent(),
            )
            assertEquals("""{"enabled":true}""", capability())
            rejectsUnsolicitedRequests()
            val settings = file.readText()
            for (invalid in listOf(
                settings.replace("userId = 1", "userId = 1.9"),
                settings.replace("userId = 1", "userId = 2147483647"),
                settings.replace("subject = \"alice\"", "subject = 123"),
                settings.replaceFirst("issuer = \"https://issuer.example\"", "issuer = \"https://other.example\""),
            )) {
                file.writeText(invalid)
                assertEquals("""{"enabled":false}""", capability())
            }
            file.writeText(settings)
            serverConfig.authMode.value = AuthMode.NONE
            assertEquals("""{"enabled":false}""", capability())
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

    private fun capability(): String {
        val app = Javalin.create { it.routes.defineCore() }.start("127.0.0.1", 0)
        try {
            val request = Request.Builder().url("http://127.0.0.1:${app.port()}/api/auth/oidc").build()
            return client.newCall(request).execute().use {
                assertEquals(200, it.code)
                it.body.string()
            }
        } finally {
            app.stop()
        }
    }
}
