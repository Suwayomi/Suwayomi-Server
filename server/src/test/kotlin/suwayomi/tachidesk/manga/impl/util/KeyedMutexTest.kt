package suwayomi.tachidesk.manga.impl.util

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class KeyedMutexTest {
    @Test
    fun serializesConcurrentCallersOnSameKeyAndCleansUpEntries() =
        runBlocking {
            val mutex = KeyedMutex<Int>()
            val activeInCriticalSection = AtomicInteger(0)
            val maxConcurrentObserved = AtomicInteger(0)
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()

            val first =
                async(Dispatchers.Default) {
                    mutex.withLock(7) {
                        val active = activeInCriticalSection.incrementAndGet()
                        maxConcurrentObserved.accumulateAndGet(active, ::maxOf)
                        firstEntered.complete(Unit)
                        releaseFirst.await()
                        activeInCriticalSection.decrementAndGet()
                    }
                }

            firstEntered.await()

            val followers =
                (1..8).map {
                    async(Dispatchers.Default) {
                        mutex.withLock(7) {
                            val active = activeInCriticalSection.incrementAndGet()
                            maxConcurrentObserved.accumulateAndGet(active, ::maxOf)
                            yield()
                            activeInCriticalSection.decrementAndGet()
                        }
                    }
                }

            releaseFirst.complete(Unit)
            first.await()
            followers.awaitAll()

            assertEquals(1, maxConcurrentObserved.get())
            assertEquals(0, mutex.size)
        }

    @Test
    fun releasesEntriesOnExceptionsAndCancellation() =
        runBlocking {
            val mutex = KeyedMutex<String>()
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()

            assertFailsWith<IllegalStateException> {
                mutex.withLock("err") {
                    error("boom")
                }
            }
            assertEquals(0, mutex.size)

            val holder =
                launch(Dispatchers.Default) {
                    mutex.withLock("cancel") {
                        entered.complete(Unit)
                        gate.await()
                    }
                }
            entered.await()

            val waiter =
                launch(Dispatchers.Default) {
                    mutex.withLock("cancel") { }
                }
            yield()
            waiter.cancelAndJoin()
            assertEquals(1, mutex.size)

            gate.complete(Unit)
            holder.join()
            assertEquals(0, mutex.size)
        }
}
