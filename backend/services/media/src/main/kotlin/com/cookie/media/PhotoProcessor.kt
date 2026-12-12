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
                val orientation = orientation(bytes, type)
                reader.setInput(input, false, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                require(width in 1..32768 && height in 1..32768 && width.toLong() * height <= maxPixels)
                val sample = max(1, max(width, height) / 1280)
                val params = reader.defaultReadParam.apply { setSourceSubsampling(sample, sample, 0, 0) }
                return reader.read(0, params) to orientation
            } finally {
                reader.dispose()
            }
        }
    }

    private fun orientation(bytes: ByteArray, type: String): Int {
        val metadata = if (type == "image/jpeg") {
            JpegMetadataReader.readMetadata(bytes.inputStream(), listOf(ExifReader()))
        } else {
            // Read only the bounded EXIF chunk. Avoid expanding unrelated compressed PNG text and ICC data.
            val payload = exifChunk(bytes, type == "image/png") ?: return 1
            val skip = if (ExifReader.startsWithJpegExifPreamble(payload)) ExifReader.JPEG_SEGMENT_PREAMBLE.length else 0
            Metadata().also { ExifReader().extract(ByteArrayReader(payload, skip), it) }
        }
        return metadata.getFirstDirectoryOfType(ExifIFD0Directory::class.java)
            ?.getInteger(ExifIFD0Directory.TAG_ORIENTATION) ?: 1
    }

    private fun exifChunk(bytes: ByteArray, png: Boolean): ByteArray? {
        val chunks = ByteBuffer.wrap(bytes).order(if (png) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        chunks.position(if (png) 8 else 12)
        var exif: ByteArray? = null
        while (chunks.hasRemaining()) {
            val length = if (png) chunks.int else chunks.getInt(chunks.position() + 4)
            val name = String(bytes, chunks.position(), 4, Charsets.US_ASCII)
            chunks.position(chunks.position() + if (png) 4 else 8)
            val trailer = if (png) 4 else length and 1
            require(length in 0..(chunks.remaining() - trailer))
            require(name != "ANIM" && name != "ANMF" && name != "acTL")
            if (name == (if (png) "eXIf" else "EXIF")) {
                require(exif == null && length <= 262144)
                exif = ByteArray(length).also { chunks.get(it) }
            } else {
                chunks.position(chunks.position() + length)
            }
            chunks.position(chunks.position() + trailer)
        }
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
