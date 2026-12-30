package suwayomi.tachidesk.util

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import suwayomi.tachidesk.graphql.types.DownloadConversion
import suwayomi.tachidesk.test.ApplicationTest
import java.net.InetSocketAddress
import kotlin.test.assertNull

class ConversionUtilTest : ApplicationTest() {
    @Test
    fun `non-2xx converter response is treated as failed conversion`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/convert") { exchange ->
            val body = "Image conversion failed.".toByteArray()
            exchange.sendResponseHeaders(500, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val result =
                runBlocking {
                    ConversionUtil.imageHttpPostProcess(
                        inputStream = "original image".byteInputStream(),
                        mimeType = "image/png",
                        conversion =
                            DownloadConversion(
                                target = "http://127.0.0.1:${server.address.port}/convert",
                            ),
                    )
                }
            assertNull(result)
        } finally {
            server.stop(0)
        }
    }
}
