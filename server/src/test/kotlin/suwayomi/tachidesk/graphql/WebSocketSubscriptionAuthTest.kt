package suwayomi.tachidesk.graphql

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.javalin.http.Header
import io.javalin.websocket.WsConnectContext
import io.javalin.websocket.WsMessageContext
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import suwayomi.tachidesk.global.impl.util.Jwt
import suwayomi.tachidesk.graphql.server.TachideskGraphQLContextFactory
import suwayomi.tachidesk.graphql.server.subscriptions.ApolloSubscriptionProtocolHandler
import suwayomi.tachidesk.graphql.server.subscriptions.SubscriptionOperationMessage
import suwayomi.tachidesk.graphql.types.AuthMode
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.server.user.UserType
import suwayomi.tachidesk.server.user.getUserFromWsContext
import suwayomi.tachidesk.test.GraphQLTest
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Tests WebSocket authentication across every [AuthMode], at both seams:
 *  - [getUserFromWsContext]: the identity resolved when the connection is established
 *  - [ApolloSubscriptionProtocolHandler]: what `connection_init` does to that identity, and
 *    whether a mutation sent as a `subscribe` runs with it
 */
class WebSocketSubscriptionAuthTest : GraphQLTest() {
    private val objectMapper = jacksonObjectMapper()

    private val protocolHandler by lazy {
        ApolloSubscriptionProtocolHandler(TachideskGraphQLContextFactory(), requestHandler, objectMapper)
    }

    private lateinit var originalAuthMode: AuthMode
    private lateinit var originalAuthUsername: String

    @BeforeEach
    fun setUp() {
        originalAuthMode = serverConfig.authMode.value
        originalAuthUsername = serverConfig.authUsername.value
    }

    @AfterEach
    fun tearDown() {
        serverConfig.authMode.value = originalAuthMode
        serverConfig.authUsername.value = originalAuthUsername
    }

    // region protocol handler (onInit + mutation)

    private fun wsMessageContext(
        sessionId: String,
        message: String,
        attributes: MutableMap<String, Any>,
    ): WsMessageContext {
        val ctx = mockk<WsMessageContext>()
        every { ctx.message() } returns message
        every { ctx.sessionId() } returns sessionId
        every { ctx.attribute<UserType>("user") } answers { attributes["user"] as UserType? }
        every { ctx.attribute("user", any()) } answers {
            attributes["user"] = secondArg()
            null
        }
        return ctx
    }

    private suspend fun collectMessages(
        sessionId: String,
        message: String,
        attributes: MutableMap<String, Any>,
    ): List<SubscriptionOperationMessage> {
        val messages = mutableListOf<SubscriptionOperationMessage>()
        coroutineScope {
            // a mutation sent as a subscribe completes, then the handler cancels its job;
            // containing it in a child keeps the cancellation off the test coroutine
            launch {
                try {
                    protocolHandler.handleMessage(wsMessageContext(sessionId, message, attributes)).collect { messages += it }
                } catch (_: CancellationException) {
                }
            }.join()
        }
        return messages
    }

    private data class WsResult(
        val authMode: AuthMode,
        val responses: List<SubscriptionOperationMessage>,
    )

    /**
     * Run a full WebSocket flow in [mode]: connect with [connectUser] (what `onConnect` would
     * have resolved), send `connection_init` (optionally carrying [initToken]), then a
     * `setSettings` mutation switching authMode to [target]. Returns the resulting authMode.
     */
    private suspend fun runWsFlow(
        mode: AuthMode,
        connectUser: UserType,
        initToken: String? = null,
        target: AuthMode,
    ): WsResult {
        serverConfig.authMode.value = mode
        val sessionId = UUID.randomUUID().toString()
        val attributes = mutableMapOf<String, Any>("user" to connectUser)

        val initPayload = initToken?.let { ""","payload":{"Authorization":"$it"}""" } ?: ""
        collectMessages(sessionId, """{"type":"connection_init"$initPayload}""", attributes)

        val mutation =
            """{"id":"1","type":"subscribe","payload":{"query":"mutation { setSettings(input: {settings: {authMode: $target}}) { settings { authMode } } }"}}"""
        val responses = collectMessages(sessionId, mutation, attributes)

        return WsResult(serverConfig.authMode.value, responses)
    }

    @Test
    fun noneModeAnonymousConnectionIsAdminAndMutationApplies() =
        runTest {
            val result = runWsFlow(AuthMode.NONE, UserType.Admin(1), target = AuthMode.BASIC_AUTH)
            assertEquals(AuthMode.BASIC_AUTH, result.authMode)
        }

    @Test
    fun basicAuthModeConnectionIsAdminAndMutationApplies() =
        runTest {
            val result = runWsFlow(AuthMode.BASIC_AUTH, UserType.Admin(1), target = AuthMode.NONE)
            assertEquals(AuthMode.NONE, result.authMode)
        }

    @Test
    fun simpleLoginAnonymousConnectionStaysVisitorAndMutationIsRejected() =
        runTest {
            val result = runWsFlow(AuthMode.SIMPLE_LOGIN, UserType.Visitor, target = AuthMode.NONE)
            assertEquals(AuthMode.SIMPLE_LOGIN, result.authMode)
            assertEquals("error", result.responses.single().type)
        }

    @Test
    fun simpleLoginCookieConnectionIsAdminAndMutationApplies() =
        runTest {
            val result = runWsFlow(AuthMode.SIMPLE_LOGIN, UserType.Admin(1), target = AuthMode.NONE)
            assertEquals(AuthMode.NONE, result.authMode)
        }

    @Test
    fun uiLoginAnonymousConnectionWithInitTokenIsUpgradedAndMutationApplies() =
        runTest {
            val token = Jwt.generateJwt(1).accessToken
            val result = runWsFlow(AuthMode.UI_LOGIN, UserType.Visitor, initToken = token, target = AuthMode.NONE)
            assertEquals(AuthMode.NONE, result.authMode)
        }

    @Test
    fun uiLoginAnonymousConnectionWithoutTokenStaysVisitorAndMutationIsRejected() =
        runTest {
            val result = runWsFlow(AuthMode.UI_LOGIN, UserType.Visitor, target = AuthMode.NONE)
            assertEquals(AuthMode.UI_LOGIN, result.authMode)
            assertEquals("error", result.responses.single().type)
        }

    // endregion

    // region getUserFromWsContext (connect-time identity)

    private fun wsConnectContext(
        loggedIn: String? = null,
        authHeader: String? = null,
        tokenCookie: String? = null,
        queryToken: String? = null,
    ): WsConnectContext {
        val ctx = mockk<WsConnectContext>()
        every { ctx.sessionAttribute<String>("logged-in") } returns loggedIn
        every { ctx.header(Header.AUTHORIZATION) } returns authHeader
        every { ctx.cookie("suwayomi-server-token") } returns tokenCookie
        every { ctx.queryParam("token") } returns queryToken
        return ctx
    }

    @Test
    fun noneModeConnectResolvesToAdmin() =
        runTest {
            serverConfig.authMode.value = AuthMode.NONE
            assertIs<UserType.Admin>(getUserFromWsContext(wsConnectContext()))
        }

    @Test
    fun basicAuthModeConnectResolvesToAdmin() =
        runTest {
            serverConfig.authMode.value = AuthMode.BASIC_AUTH
            assertIs<UserType.Admin>(getUserFromWsContext(wsConnectContext()))
        }

    @Test
    fun simpleLoginModeValidCookieResolvesToAdmin() =
        runTest {
            serverConfig.authMode.value = AuthMode.SIMPLE_LOGIN
            serverConfig.authUsername.value = "admin"

            val user = getUserFromWsContext(wsConnectContext(loggedIn = "admin"))

            assertIs<UserType.Admin>(user)
            assertEquals(1, user.id)
        }

    @Test
    fun simpleLoginModeNoCookieResolvesToVisitor() =
        runTest {
            serverConfig.authMode.value = AuthMode.SIMPLE_LOGIN
            serverConfig.authUsername.value = "admin"

            assertIs<UserType.Visitor>(getUserFromWsContext(wsConnectContext()))
        }

    @Test
    fun uiLoginModeBearerHeaderResolvesToUser() =
        runTest {
            serverConfig.authMode.value = AuthMode.UI_LOGIN
            val userId = createTestUser("wsbearer")
            val token = Jwt.generateJwt(userId).accessToken

            val user = getUserFromWsContext(wsConnectContext(authHeader = "Bearer $token"))

            assertIs<UserType.User>(user)
            assertEquals(userId, user.id)
        }

    @Test
    fun uiLoginModeCookieResolvesToUser() =
        runTest {
            serverConfig.authMode.value = AuthMode.UI_LOGIN
            val userId = createTestUser("wscookie")
            val token = Jwt.generateJwt(userId).accessToken

            val user = getUserFromWsContext(wsConnectContext(tokenCookie = token))

            assertIs<UserType.User>(user)
            assertEquals(userId, user.id)
        }

    @Test
    fun uiLoginModeQueryParamResolvesToUser() =
        runTest {
            serverConfig.authMode.value = AuthMode.UI_LOGIN
            val userId = createTestUser("wsquery")
            val token = Jwt.generateJwt(userId).accessToken

            val user = getUserFromWsContext(wsConnectContext(queryToken = token))

            assertIs<UserType.User>(user)
            assertEquals(userId, user.id)
        }

    @Test
    fun uiLoginModeNoTokenResolvesToVisitor() =
        runTest {
            serverConfig.authMode.value = AuthMode.UI_LOGIN

            assertIs<UserType.Visitor>(getUserFromWsContext(wsConnectContext()))
        }

    // endregion
}
