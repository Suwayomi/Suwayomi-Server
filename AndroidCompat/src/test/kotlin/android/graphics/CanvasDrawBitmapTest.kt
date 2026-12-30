package android.graphics

import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The source is a column of four pixels: red, green, blue and white
 */
class CanvasDrawBitmapTest {
    private val source =
        Bitmap(
            BufferedImage(1, 4, BufferedImage.TYPE_INT_ARGB).apply {
                listOf(RED, GREEN, BLUE, WHITE).forEachIndexed { y, color -> setRGB(0, y, color) }
            },
        )

    @Test
    fun nullSourceDrawsTheWholeBitmap() {
        assertContentEquals(listOf(0, RED, GREEN, BLUE, WHITE, 0), draw(6, null, RectF(0f, 1f, 1f, 5f)))
    }

    @Test
    fun sourceRectIsScaledToTheDestination() {
        assertContentEquals(listOf(GREEN, GREEN, BLUE, BLUE), draw(4, Rect(0, 1, 1, 3), RectF(0f, 0f, 1f, 4f)))
    }

    @Test
    fun sourceOutsideTheBitmapIsClipped() {
        assertContentEquals(listOf(0, RED, GREEN, 0), draw(4, Rect(0, -1, 1, 2), RectF(0f, 0f, 1f, 3f)))
    }

    @Test
    fun emptyRectsDrawNothing() {
        assertContentEquals(listOf(0, 0), draw(2, Rect(0, 1, 1, 1), RectF(0f, 0f, 1f, 2f)))
        assertContentEquals(listOf(0, 0), draw(2, Rect(0, 9, 1, 10), RectF(0f, 0f, 1f, 2f)))
        assertContentEquals(listOf(0, 0), draw(2, null, RectF(0f, 1f, 1f, 1f)))
    }

    @Test
    fun filteredSlicesLeaveNoTransparentSeam() {
        val solid = Bitmap(BufferedImage(1, 4, BufferedImage.TYPE_INT_RGB))
        val page = Bitmap.createBitmap(1, 9, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(solid, null, RectF(0f, 0f, 1f, 4.5f), paint)
        canvas.drawBitmap(solid, null, RectF(0f, 4.5f, 1f, 9f), paint)

        for (y in 0 until 9) assertEquals(BLACK, page.image.getRGB(0, y), "Row $y")
    }

    private fun draw(
        height: Int,
        src: Rect?,
        dst: RectF,
    ): List<Int> {
        val target = Bitmap.createBitmap(1, height, Bitmap.Config.ARGB_8888)
        Canvas(target).drawBitmap(source, src, dst, null)
        return List(height) { target.image.getRGB(0, it) }
    }

    private companion object {
        const val RED = 0xFFFF0000.toInt()
        const val GREEN = 0xFF00FF00.toInt()
        const val BLUE = 0xFF0000FF.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
        const val BLACK = 0xFF000000.toInt()
    }
}
