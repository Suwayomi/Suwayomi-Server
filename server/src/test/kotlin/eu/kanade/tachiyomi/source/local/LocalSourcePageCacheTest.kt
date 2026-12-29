package eu.kanade.tachiyomi.source.local

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalSourcePageCacheTest {
    @Test
    fun `pageCache evicts entries beyond maximumCacheSize`() {
        LocalSource.pageCache.invalidateAll()

        val overflowCount = LocalSource.MAX_PAGE_CACHE_SIZE.toInt() + 10
        for (i in 0 until overflowCount) {
            val streamProvider: () -> InputStream = { ByteArrayInputStream(byteArrayOf(i.toByte())) }
            LocalSource.pageCache.put("chapter-$i", listOf(streamProvider))
        }

        val cacheSize = LocalSource.pageCache.asMap().size
        assertTrue(
            cacheSize <= LocalSource.MAX_PAGE_CACHE_SIZE.toInt(),
            "Expected pageCache size ($cacheSize) to be <= ${LocalSource.MAX_PAGE_CACHE_SIZE}",
        )
        assertNull(LocalSource.pageCache.get("chapter-0"))
        val newest = LocalSource.pageCache.get("chapter-${overflowCount - 1}")
        assertNotNull(newest)
        assertEquals(1, newest.size)

        LocalSource.pageCache.invalidateAll()
    }
}
