package xyz.nulldev.androidcompat.imageio

import org.glavo.avif.AvifImageReaderFactory
import org.glavo.avif.AvifPixelFormat
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import javax.imageio.IIOException
import javax.imageio.ImageReadParam
import javax.imageio.ImageReader
import javax.imageio.ImageTypeSpecifier
import javax.imageio.metadata.IIOMetadata
import javax.imageio.stream.ImageInputStream
import org.glavo.avif.AvifImageReader as AvifDecoder

/**
 * ImageIO adapter for the pure Java AVIF decoder. Animated images are read as their first frame.
 */
class AvifImageReader(
    spi: AvifImageReaderSpi,
) : ImageReader(spi) {
    private var decoder: AvifDecoder? = null

    override fun setInput(
        input: Any?,
        seekForwardOnly: Boolean,
        ignoreMetadata: Boolean,
    ) {
        super.setInput(input, seekForwardOnly, ignoreMetadata)
        closeDecoder()
    }

    override fun getNumImages(allowSearch: Boolean): Int = 1

    override fun getWidth(imageIndex: Int): Int {
        checkIndex(imageIndex)
        return decoding { it.info().width() }
    }

    override fun getHeight(imageIndex: Int): Int {
        checkIndex(imageIndex)
        return decoding { it.info().height() }
    }

    override fun getImageTypes(imageIndex: Int): Iterator<ImageTypeSpecifier> {
        checkIndex(imageIndex)
        val type =
            if (decoding { it.info().alphaPresent() }) {
                BufferedImage.TYPE_INT_ARGB
            } else {
                BufferedImage.TYPE_INT_RGB
            }
        return listOf(ImageTypeSpecifier.createFromBufferedImageType(type)).iterator()
    }

    override fun getStreamMetadata(): IIOMetadata? = null

    override fun getImageMetadata(imageIndex: Int): IIOMetadata? = null

    override fun read(
        imageIndex: Int,
        param: ImageReadParam?,
    ): BufferedImage {
        val imageTypes = getImageTypes(imageIndex)
        clearAbortRequest()
        processImageStarted(imageIndex)

        val frame = decoding { it.readFrame(0) }
        val pixels = frame.intPixelBuffer()

        val destination = getDestination(param, imageTypes, frame.width(), frame.height())
        val source = Rectangle()
        val target = Rectangle()
        computeRegions(param, frame.width(), frame.height(), destination, source, target)
        val stepX = param?.sourceXSubsampling ?: 1
        val stepY = param?.sourceYSubsampling ?: 1

        val row = IntArray(target.width)
        for (y in 0 until target.height) {
            val offset = (source.y + y * stepY) * frame.width() + source.x
            if (stepX == 1) {
                pixels.get(offset, row)
            } else {
                for (x in row.indices) row[x] = pixels.get(offset + x * stepX)
            }
            destination.setRGB(target.x, target.y + y, target.width, 1, row, 0, target.width)
        }

        processImageComplete()
        return destination
    }

    override fun dispose() {
        closeDecoder()
        super.dispose()
    }

    private fun checkIndex(imageIndex: Int) {
        if (imageIndex != 0) throw IndexOutOfBoundsException("imageIndex: $imageIndex")
    }

    /**
     * Malformed files can surface as unchecked exceptions, callers of ImageIO only expect [IOException]
     */
    private fun <T> decoding(block: (AvifDecoder) -> T): T =
        try {
            block(decoder ?: openDecoder().also { decoder = it })
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw IIOException("Couldn't decode AVIF image", e)
        }

    private fun openDecoder(): AvifDecoder {
        val stream = input as? ImageInputStream ?: throw IllegalStateException("No input source set")
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            bytes.write(buffer, 0, read)
        }
        return DECODER_FACTORY.open(bytes.toByteArray())
    }

    private fun closeDecoder() {
        decoder?.close()
        decoder = null
    }

    private companion object {
        // BufferedImage has no matching type for the 16 bit per channel output of 10 and 12 bit images
        val DECODER_FACTORY: AvifImageReaderFactory =
            AvifImageReaderFactory.DEFAULT.withOutputPixelFormat(AvifPixelFormat.ARGB_8888)
    }
}
