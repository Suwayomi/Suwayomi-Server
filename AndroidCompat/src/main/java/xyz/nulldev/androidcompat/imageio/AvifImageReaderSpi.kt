package xyz.nulldev.androidcompat.imageio

import java.util.Locale
import javax.imageio.ImageReader
import javax.imageio.spi.ImageReaderSpi
import javax.imageio.stream.ImageInputStream

/**
 * Registers [AvifImageReader] with ImageIO, see META-INF/services/javax.imageio.spi.ImageReaderSpi
 */
class AvifImageReaderSpi :
    ImageReaderSpi(
        "Suwayomi",
        "1.0",
        arrayOf("avif", "AVIF"),
        arrayOf("avif", "avifs"),
        arrayOf("image/avif"),
        AvifImageReader::class.java.name,
        arrayOf(ImageInputStream::class.java),
        null,
        false,
        null,
        null,
        null,
        null,
        false,
        null,
        null,
        null,
        null,
    ) {
    override fun canDecodeInput(source: Any): Boolean {
        if (source !is ImageInputStream) return false

        // ISO BMFF: box size (4), "ftyp", major brand (4), minor version (4), compatible brands (4 each)
        val header = ByteArray(MAX_HEADER_SIZE)
        source.mark()
        val length =
            try {
                var total = 0
                while (total < header.size) {
                    val read = source.read(header, total, header.size - total)
                    if (read < 0) break
                    total += read
                }
                total
            } finally {
                source.reset()
            }

        if (length < 12 || header.fourCC(4) != "ftyp") return false
        if (header.fourCC(8) in BRANDS) return true

        val boxSize = header.take(4).fold(0L) { size, byte -> (size shl 8) or (byte.toLong() and 0xFF) }
        val end = minOf(boxSize, length.toLong()).toInt()
        return (16..end - 4 step 4).any { header.fourCC(it) in BRANDS }
    }

    override fun createReaderInstance(extension: Any?): ImageReader = AvifImageReader(this)

    override fun getDescription(locale: Locale?): String = "AVIF image reader"

    private fun ByteArray.fourCC(offset: Int) = String(this, offset, 4, Charsets.ISO_8859_1)

    private companion object {
        const val MAX_HEADER_SIZE = 64
        val BRANDS = setOf("avif", "avis")
    }
}
