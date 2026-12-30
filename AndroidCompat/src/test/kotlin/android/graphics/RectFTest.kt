package android.graphics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RectFTest {
    @Test
    fun exposesItsDimensions() {
        val rect = RectF(1f, 2f, 4f, 8f)

        assertEquals(3f, rect.width())
        assertEquals(6f, rect.height())
        assertEquals(2.5f, rect.centerX())
        assertEquals(5f, rect.centerY())
        assertFalse(rect.isEmpty)
        assertTrue(RectF().isEmpty)
    }

    @Test
    fun copiesAreEqualButIndependent() {
        val rect = RectF(1f, 2f, 4f, 8f)
        val copy = RectF(rect)
        assertEquals(rect, copy)
        assertEquals(rect.hashCode(), copy.hashCode())
        assertEquals(rect, RectF(Rect(1, 2, 4, 8)))

        copy.offset(1f, 1f)

        assertEquals(RectF(2f, 3f, 5f, 9f), copy)
        assertEquals(RectF(1f, 2f, 4f, 8f), rect)
    }

    @Test
    fun intersectOnlyChangesOverlappingRects() {
        val rect = RectF(0f, 0f, 10f, 10f)

        assertFalse(rect.intersect(RectF(10f, 0f, 20f, 10f)))
        assertEquals(RectF(0f, 0f, 10f, 10f), rect)
        assertTrue(rect.intersect(RectF(5f, 5f, 20f, 20f)))
        assertEquals(RectF(5f, 5f, 10f, 10f), rect)
    }

    @Test
    fun unionIgnoresEmptyRects() {
        val rect = RectF(1f, 1f, 2f, 2f)

        rect.union(RectF(5f, 5f, 5f, 9f))
        assertEquals(RectF(1f, 1f, 2f, 2f), rect)
        rect.union(RectF(0f, 1f, 1f, 4f))
        assertEquals(RectF(0f, 1f, 2f, 4f), rect)
    }

    @Test
    fun roundsToIntegerRects() {
        val rect = RectF(0.4f, 0.6f, 9.4f, 9.6f)
        val rounded = Rect().also(rect::round)
        val roundedOut = Rect().also(rect::roundOut)

        assertEquals("[0,1][9,10]", rounded.toShortString())
        assertEquals("[0,0][10,10]", roundedOut.toShortString())
    }
}
