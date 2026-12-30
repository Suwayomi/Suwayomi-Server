package android.graphics

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The fixtures are 96x64 images split into a red, green, blue and white (or transparent) quadrant
 */
class BitmapFactoryAvifTest {
    @Test
    fun decodesAvif() = assertQuadrants(decode("quadrants.avif"))

    @Test
    fun decodesTenBitAvif() = assertQuadrants(decode("quadrants-10bit.avif"))

    @Test
    fun decodesTheFirstFrameOfAnimatedAvif() = assertQuadrants(decode("quadrants-animated.avif"))

    @Test
    fun keepsTransparency() {
        val image = decode("quadrants-alpha.avif").image

        assertColor(0xFFFF0000.toInt(), image.getRGB(24, 16))
        assertEquals(0, image.getRGB(72, 48) ushr 24)
    }

    @Test
    fun decodesAvifAtAnOffset() {
        val data = fixture("quadrants.avif")
        val padded = ByteArray(7) + data + ByteArray(5)

        assertQuadrants(BitmapFactory.decodeByteArray(padded, 7, data.size))
    }

    @Test
    fun readsOnlyTheBoundsWhenRequested() {
        val data = fixture("quadrants.avif")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }

        assertNull(BitmapFactory.decodeByteArray(data, 0, data.size, options))
        assertEquals(96, options.outWidth)
        assertEquals(64, options.outHeight)
        assertEquals("image/avif", options.outMimeType)
    }

    @Test
    fun decodedAvifCanBeStitchedAndSavedAsJpeg() {
        val slice = decode("quadrants.avif")
        val page = Bitmap.createBitmap(96, 128, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(page)
        canvas.drawBitmap(slice, 0f, 0f, null)
        canvas.drawBitmap(slice, 0f, 64f, null)

        val jpeg = ByteArrayOutputStream().also { page.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)

        assertEquals(96, decoded.width)
        assertEquals(128, decoded.height)
        assertColor(0xFFFF0000.toInt(), decoded.image.getRGB(24, 80))
    }

    @Test
    fun truncatedAvifFailsWithoutReturningABitmap() {
        val data = fixture("quadrants.avif")

        assertFailsWith<RuntimeException> { BitmapFactory.decodeByteArray(data, 0, data.size / 2) }
    }

    @Test
    fun otherFormatsKeepTheirReader() {
        val png = ByteArrayOutputStream()
        ImageIO.write(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "png", png)
        val options = BitmapFactory.Options()

        assertNotNull(BitmapFactory.decodeByteArray(png.toByteArray(), 0, png.size(), options))
        assertEquals("image/png", options.outMimeType)
    }

    private fun decode(name: String): Bitmap {
        val data = fixture(name)
        return BitmapFactory.decodeByteArray(data, 0, data.size)
    }

    private fun fixture(name: String): ByteArray = assertNotNull(javaClass.getResourceAsStream("/avif/$name")).use { it.readBytes() }

    private fun assertQuadrants(bitmap: Bitmap) {
        assertEquals(96, bitmap.width)
        assertEquals(64, bitmap.height)
        assertColor(0xFFFF0000.toInt(), bitmap.image.getRGB(24, 16))
        assertColor(0xFF00FF00.toInt(), bitmap.image.getRGB(72, 16))
        assertColor(0xFF0000FF.toInt(), bitmap.image.getRGB(24, 48))
        assertColor(0xFFFFFFFF.toInt(), bitmap.image.getRGB(72, 48))
    }

    private fun assertColor(
        expected: Int,
        actual: Int,
    ) {
        val matches = listOf(24, 16, 8, 0).all { abs((expected ushr it and 0xFF) - (actual ushr it and 0xFF)) <= 12 }
        assertTrue(matches, "Expected ${Integer.toHexString(expected)} but was ${Integer.toHexString(actual)}")
    }
}
