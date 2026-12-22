package suwayomi.tachidesk.manga.model.dataclass

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChapterDataClassTest {
    private val stored =
        ChapterDataClass(
            id = 1,
            url = "/chapter/1",
            name = "Chapter 1",
            uploadDate = 1000L,
            chapterNumber = 1f,
            scanlator = "Team",
            mangaId = 1,
            index = 1,
            fetchedAt = 10L,
            realUrl = "https://example.org/chapter/1",
            downloaded = true,
            pageCount = 20,
        )

    // What a refresh builds from the source: no id, download state or page count of its own
    private val fetched = stored.copy(id = 0, fetchedAt = 99L, downloaded = false, pageCount = -1)

    @Test
    fun sameSourceValuesAreNoChange() {
        assertFalse(fetched.hasSourceChangesFrom(stored))
    }

    @Test
    fun anySourceValueIsAChange() {
        listOf(
            fetched.copy(name = "Chapter 1 - Fixed"),
            fetched.copy(uploadDate = 2000L),
            fetched.copy(chapterNumber = 1.5f),
            fetched.copy(scanlator = null),
            fetched.copy(index = 2),
            fetched.copy(realUrl = "https://example.org/c/1"),
            fetched.copy(memo = JsonObject(mapOf("key" to JsonPrimitive("value")))),
        ).forEach { assertTrue(it.hasSourceChangesFrom(stored), "$it") }
    }
}
