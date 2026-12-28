package suwayomi.tachidesk.manga.impl.download

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import kotlin.time.Duration.Companion.minutes

internal class DownloadBatchLimiter(
    savedEntries: Set<String>,
    private val save: (Set<String>) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Batch(
        val timestamps: MutableList<Long>,
        var full: Boolean,
    )

    private val batches =
        savedEntries
            .associate { entry ->
                val parts = entry.split(":")
                require(parts.size >= 3) { "Invalid download batch history" }
                val sourceId = parts[0].toLong()
                val full = parts[1].toBooleanStrict()
                val timestamps = parts.drop(2).map { it.toLong() }.toMutableList()
                sourceId to Batch(timestamps, full)
            }.toMutableMap()

    private fun persist() {
        save(
            batches
                .map { (source, batch) ->
                    "$source:${batch.full}:${batch.timestamps.joinToString(":")}"
                }.toSet(),
        )
    }

    @Synchronized
    fun clear() {
        if (batches.isNotEmpty()) {
            batches.clear()
            persist()
        }
    }

    @Synchronized
    fun remainingMillis(
        sourceId: Long,
        limit: Int,
        cooldownMinutes: Int,
    ): Long {
        val batch = batches[sourceId] ?: return 0
        val time = now()
        val cooldown = cooldownMinutes.minutes.inWholeMilliseconds
        if (batch.timestamps.removeAll { time - it >= cooldown }) {
            if (batch.timestamps.isEmpty()) {
                batches.remove(sourceId)
                persist()
                return 0
            }
            persist()
        }
        if (batch.full) return (batch.timestamps.last() + cooldown - time).coerceAtLeast(0)

        if (batch.timestamps.size >= limit) {
            batch.full = true
            persist()
            return (batch.timestamps.last() + cooldown - time).coerceAtLeast(0)
        }
        return 0
    }

    @Synchronized
    fun nextExpiryMillis(cooldownMinutes: Int): Long? {
        val time = now()
        val cooldown = cooldownMinutes.minutes.inWholeMilliseconds
        var changed = false
        val iterator = batches.values.iterator()
        while (iterator.hasNext()) {
            val batch = iterator.next()
            if (batch.timestamps.removeAll { time - it >= cooldown }) changed = true
            if (batch.timestamps.isEmpty()) iterator.remove()
        }
        if (changed) persist()
        return batches.values.minOfOrNull { batch -> batch.timestamps.minOf { it + cooldown - time } }
    }

    @Synchronized
    fun completed(
        sourceId: Long,
        limit: Int,
        cooldownMinutes: Int,
    ) {
        remainingMillis(sourceId, limit, cooldownMinutes)
        val batch = batches.getOrPut(sourceId) { Batch(mutableListOf(), false) }
        batch.timestamps.add(now())
        batch.full = batch.timestamps.size >= limit
        persist()
    }
}
