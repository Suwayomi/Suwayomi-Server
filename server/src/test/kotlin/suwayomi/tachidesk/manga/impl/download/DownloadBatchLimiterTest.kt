package suwayomi.tachidesk.manga.impl.download

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DownloadBatchLimiterTest {
    private var time = 0L
    private var saved = emptySet<String>()

    private fun limiter() = DownloadBatchLimiter(saved, { saved = it }, { time })

    @Test
    fun fullBatchWaitsUntilTheLastCompletionExpires() {
        val limiter = limiter()
        repeat(7) {
            assertEquals(0, limiter.remainingMillis(1, 10, 5))
            limiter.completed(1, 10, 5)
            time += 1_000
        }
        repeat(3) {
            assertEquals(0, limiter.remainingMillis(1, 10, 5))
            limiter.completed(1, 10, 5)
            time += 1_000
        }

        assertEquals(299_000, limiter.remainingMillis(1, 10, 5))
        time = 300_000
        assertEquals(9_000, limiter.remainingMillis(1, 10, 5))
        time = 309_000
        assertEquals(0, limiter.remainingMillis(1, 10, 5))
        repeat(2) {
            limiter.completed(1, 10, 5)
            assertEquals(0, limiter.remainingMillis(1, 10, 5))
        }
    }

    @Test
    fun incompleteBatchesExpireIndividually() {
        val limiter = limiter()
        limiter.completed(1, 2, 5)
        time = 300_000
        limiter.completed(1, 2, 5)
        assertEquals(0, limiter.remainingMillis(1, 2, 5))
        limiter.completed(1, 2, 5)
        assertEquals(300_000, limiter.remainingMillis(1, 2, 5))
    }

    @Test
    fun sourcesAndRestoredHistoryAreIndependentAndCanBeCleared() {
        val first = limiter()
        first.completed(1, 1, 5)
        assertEquals(0, first.remainingMillis(2, 1, 5))
        first.completed(2, 2, 5)

        time = 60_000
        val restored = limiter()
        assertEquals(240_000, restored.remainingMillis(1, 1, 5))
        assertEquals(0, restored.remainingMillis(2, 2, 5))
        restored.completed(2, 2, 5)
        assertEquals(300_000, restored.remainingMillis(2, 2, 5))

        restored.clear()
        assertTrue(saved.isEmpty())
        assertEquals(0, limiter().remainingMillis(1, 1, 5))
    }

    @Test
    fun loweringLimitAndChangingCooldownAffectExistingHistory() {
        val limiter = limiter()
        limiter.completed(1, 10, 5)
        time = 60_000
        assertEquals(60_000, limiter.remainingMillis(1, 1, 2))
        assertEquals(0, limiter.remainingMillis(1, 1, 1))
    }

    @Test
    fun expiryCleanupRemovesOldEntriesWithoutUnlockingAFullBatch() {
        val limiter = limiter()
        limiter.completed(1, 2, 5)
        time = 10_000
        limiter.completed(1, 2, 5)
        time = 300_000
        assertEquals(10_000, limiter.nextExpiryMillis(5))
        assertEquals(10_000, limiter.remainingMillis(1, 2, 5))
        time = 310_000
        assertEquals(null, limiter.nextExpiryMillis(5))
        assertTrue(saved.isEmpty())
    }
}
