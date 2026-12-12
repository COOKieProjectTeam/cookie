package com.cookie.media

import com.drew.imaging.jpeg.JpegMetadataReader
import com.drew.lang.ByteArrayReader
import com.drew.metadata.Metadata
import com.drew.metadata.exif.ExifIFD0Directory
import com.drew.metadata.exif.ExifReader
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.awt.Color
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

class InvalidPhoto : RuntimeException()

data class ProcessedPhoto(val full: ByteArray, val thumbnail: ByteArray, val contentType: String) {
    override fun toString() = "ProcessedPhoto(redacted)"
}

@Component
class PhotoProcessor(
    @Value("\${cookie.media.limits.max-pixels:25000000}") private val maxPixels: Long,
) {
    init {
        require(maxPixels in 1..25_000_000L)
    }

    fun process(bytes: ByteArray, type: String): ProcessedPhoto {
        val (image, orientation) = try {
            decode(bytes, type)
        } catch (_: Exception) {
            // Do not leak data from an untrusted file in parser diagnostics or retry a malformed input.
            throw InvalidPhoto()
        }
        try {
            return ProcessedPhoto(encode(image, orientation, 1280), encode(image, orientation, 320), "image/jpeg")
        } finally {
            image.flush()
        }
    }

    private fun decode(bytes: ByteArray, type: String): Pair<BufferedImage, Int> {
        require(bytes.size in 1..10_485_760)
        require(type in setOf("image/jpeg", "image/png", "image/webp"))
        MemoryCacheImageInputStream(bytes.inputStream()).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: throw InvalidPhoto()
            try {
                require(reader.formatName.equals(type.substringAfter('/'), ignoreCase = true))
                var damaged = false
                reader.addIIOReadWarningListener { _, _ -> damaged = true }
                reader.setInput(input, false, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                require(width in 1..32768 && height in 1..32768 && width.toLong() * height <= maxPixels)
                if (type == "image/jpeg") require(reader.getNumImages(true) == 1)
                val orientation = orientation(bytes, type, width, height)
                val sample = max(1, max(width, height) / 1280)
                val params = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
                val image = reader.read(0, params)
                // ImageIO can synthesize missing scan data and return a partially grey image.
                if (damaged) {
                    image.flush()
                    throw InvalidPhoto()
                }
                return image to orientation
            } finally {
                reader.dispose()
            }
        }
    }

    private fun orientation(bytes: ByteArray, type: String, width: Int, height: Int): Int {
        val metadata = if (type == "image/jpeg") {
            JpegMetadataReader.readMetadata(bytes.inputStream(), listOf(ExifReader()))
        } else {
            // Read only the bounded EXIF chunk. Avoid expanding unrelated compressed PNG text and ICC data.
            val payload = exifChunk(bytes, type == "image/png", width, height) ?: return 1
            val skip = if (ExifReader.startsWithJpegExifPreamble(payload)) ExifReader.JPEG_SEGMENT_PREAMBLE.length else 0
            Metadata().also { ExifReader().extract(ByteArrayReader(payload, skip), it) }
        }
        return metadata.getFirstDirectoryOfType(ExifIFD0Directory::class.java)
            ?.getInteger(ExifIFD0Directory.TAG_ORIENTATION) ?: 1
    }

    private fun exifChunk(bytes: ByteArray, png: Boolean, width: Int, height: Int): ByteArray? {
        val chunks = ByteBuffer.wrap(bytes).order(if (png) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        if (!png) require(chunks.getInt(4) == bytes.size - 8)
        chunks.position(if (png) 8 else 12)
        var exif: ByteArray? = null
        val crc = CRC32()
        var frameSeen = false
        while (chunks.hasRemaining()) {
            val length = if (png) chunks.int else chunks.getInt(chunks.position() + 4)
            val name = String(bytes, chunks.position(), 4, Charsets.US_ASCII)
            chunks.position(chunks.position() + if (png) 4 else 8)
            val trailer = if (png) 4 else length and 1
            require(length in 0..(chunks.remaining() - trailer))
            require(name != "ANIM" && name != "ANMF" && name != "acTL")
            val start = chunks.position()
            if (png) {
                crc.reset()
                crc.update(bytes, start - 4, length + 4)
                require(crc.value.toInt() == chunks.getInt(start + length))
                if (name == "IEND") {
                    require(length == 0 && chunks.remaining() == 4)
                    return exif
                }
            } else if (name == "VP8L" || name == "VP8 ") {
                // Extended WebP's canvas alone is not proof of the encoded frame size.
                require(!frameSeen)
                frameSeen = true
                if (name == "VP8L") {
                    require(length >= 5 && bytes[start].toInt() == 0x2f)
                    val dimensions = chunks.getInt(start + 1)
                    require((dimensions and 0x3fff) + 1 == width && ((dimensions ushr 14) and 0x3fff) + 1 == height)
                } else {
                    // A standalone VP8 image must be a key frame with the fixed start code.
                    require(length >= 10 && (bytes[start].toInt() and 1) == 0)
                    require(bytes[start + 3] == 0x9d.toByte() && bytes[start + 4] == 1.toByte() &&
                        bytes[start + 5] == 0x2a.toByte())
                    require((chunks.getShort(start + 6).toInt() and 0x3fff) == width)
                    require((chunks.getShort(start + 8).toInt() and 0x3fff) == height)
                }
            }
            if (name == (if (png) "eXIf" else "EXIF")) {
                require(exif == null && length <= 262144)
                exif = ByteArray(length).also { chunks.get(it) }
            } else {
                chunks.position(chunks.position() + length)
            }
            chunks.position(chunks.position() + trailer)
        }
        require(!png && frameSeen)
        return exif
    }

    private fun encode(image: BufferedImage, orientation: Int, limit: Int): ByteArray {
        val ratio = minOf(1.0, limit.toDouble() / max(image.width, image.height))
        val w = max(1, (image.width * ratio).roundToInt()).toDouble()
        val h = max(1, (image.height * ratio).roundToInt()).toDouble()
        val transform = when (orientation) {
            2 -> AffineTransform(-1.0, 0.0, 0.0, 1.0, w, 0.0)
            3 -> AffineTransform(-1.0, 0.0, 0.0, -1.0, w, h)
            4 -> AffineTransform(1.0, 0.0, 0.0, -1.0, 0.0, h)
            5 -> AffineTransform(0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
            6 -> AffineTransform(0.0, 1.0, -1.0, 0.0, h, 0.0)
            7 -> AffineTransform(0.0, -1.0, -1.0, 0.0, h, w)
            8 -> AffineTransform(0.0, -1.0, 1.0, 0.0, 0.0, w)
            else -> AffineTransform()
        }
        transform.scale(w / image.width, h / image.height)
        val rotated = orientation in 5..8
        val out = BufferedImage(
            (if (rotated) h else w).toInt(),
            (if (rotated) w else h).toInt(),
            BufferedImage.TYPE_INT_RGB,
        )
        val g = out.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, out.width, out.height)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.drawImage(image, transform, null)
        } finally {
            g.dispose()
        }
        val result = ByteArrayOutputStream()
        MemoryCacheImageOutputStream(result).use { check(ImageIO.write(out, "jpeg", it)) }
        return result.toByteArray()
    }
}
