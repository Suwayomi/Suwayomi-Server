package android.graphics

import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals

class CanvasTest {
    private fun redBitmap(size: Int = 10): Bitmap {
        val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        graphics.color = java.awt.Color.RED
        graphics.fillRect(0, 0, size, size)
        graphics.dispose()
        return Bitmap(image)
    }

    private fun target(size: Int = 20): Bitmap {
        return Bitmap(BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB))
    }

    @Test
    fun `drawBitmap with null src draws the whole bitmap`() {
        val dst = target()
        Canvas(dst).drawBitmap(redBitmap(), null, Rect(0, 0, 10, 10), null)
        assertEquals(0xFFFF0000.toInt(), dst.image.getRGB(5, 5))
    }

    @Test
    fun `drawBitmap with empty src is a no-op`() {
        val dst = target()
        Canvas(dst).drawBitmap(redBitmap(), Rect(0, 0, 10, 0), Rect(0, 0, 10, 10), null)
        Canvas(dst).drawBitmap(redBitmap(), Rect(3, 0, 3, 10), Rect(0, 0, 10, 10), null)
        assertEquals(0, dst.image.getRGB(5, 5))
    }

    @Test
    fun `drawBitmap clips an out-of-bounds src instead of throwing`() {
        val dst = target()
        Canvas(dst).drawBitmap(redBitmap(), Rect(-5, -5, 15, 15), Rect(0, 0, 20, 20), null)
        assertEquals(0xFFFF0000.toInt(), dst.image.getRGB(10, 10))
        assertEquals(0, dst.image.getRGB(0, 0))
    }

    @Test
    fun `drawBitmap with src fully outside the bitmap is a no-op`() {
        val dst = target()
        Canvas(dst).drawBitmap(redBitmap(), Rect(20, 20, 30, 30), Rect(0, 0, 10, 10), null)
        assertEquals(0, dst.image.getRGB(5, 5))
    }
}
