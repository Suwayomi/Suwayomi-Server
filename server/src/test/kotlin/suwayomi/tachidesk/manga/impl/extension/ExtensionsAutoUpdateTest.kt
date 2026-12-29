package suwayomi.tachidesk.manga.impl.extension

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import suwayomi.tachidesk.server.serverConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExtensionsAutoUpdateTest {
    @Test
    fun `autoUpdateExtensions fetches and continues past individual update failures`() =
        runBlocking {
            var fetched = false
            val attempted = mutableListOf<String>()

            val updatedCount =
                ExtensionsList.autoUpdateExtensions(
                    fetcher = { fetched = true },
                    updatableProvider = { listOf("ext.one", "ext.broken", "ext.three") },
                    updater = { pkg ->
                        attempted.add(pkg)
                        if (pkg == "ext.broken") {
                            throw IllegalStateException("simulated failure")
                        }
                        "ok"
                    },
                )

            assertTrue(fetched)
            assertEquals(listOf("ext.one", "ext.broken", "ext.three"), attempted)
            assertEquals(2, updatedCount)
        }

    @Test
    fun `autoUpdateExtensions skips overlapping execution`() =
        runBlocking {
            val enteredFetch = CompletableDeferred<Unit>()
            val releaseFetch = CompletableDeferred<Unit>()

            val firstRun =
                async {
                    ExtensionsList.autoUpdateExtensions(
                        fetcher = {
                            enteredFetch.complete(Unit)
                            releaseFetch.await()
                        },
                        updatableProvider = { listOf("ext.one") },
                        updater = { "ok" },
                    )
                }

            enteredFetch.await()

            var secondFetched = false
            val secondCount =
                ExtensionsList.autoUpdateExtensions(
                    fetcher = { secondFetched = true },
                    updatableProvider = { listOf("ext.two") },
                    updater = { "ok" },
                )

            releaseFetch.complete(Unit)

            assertEquals(1, firstRun.await())
            assertEquals(0, secondCount)
            assertEquals(false, secondFetched)
        }

    @Test
    fun `autoUpdateExtensionsInterval defaults to disabled`() {
        assertEquals(0.0, serverConfig.autoUpdateExtensionsInterval.value)
    }
}
