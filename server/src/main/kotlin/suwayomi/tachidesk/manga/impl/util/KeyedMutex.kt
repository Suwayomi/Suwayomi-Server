package suwayomi.tachidesk.manga.impl.util

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

class KeyedMutex<K : Any> {
    private class Entry {
        val mutex = Mutex()
        var refs = 0
    }

    private val entries = ConcurrentHashMap<K, Entry>()

    suspend fun <T> withLock(
        key: K,
        block: suspend () -> T,
    ): T {
        val entry =
            entries.compute(key) { _, current ->
                (current ?: Entry()).apply { refs++ }
            }!!
        try {
            return entry.mutex.withLock { block() }
        } finally {
            entries.compute(key) { _, current ->
                if (current === entry && --current.refs == 0) null else current
            }
        }
    }

    internal val size: Int
        get() = entries.size
}
