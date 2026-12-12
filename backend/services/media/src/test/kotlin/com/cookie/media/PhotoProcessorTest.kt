package com.cookie.media

import com.drew.imaging.jpeg.JpegMetadataReader
import com.drew.metadata.exif.ExifIFD0Directory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import javax.imageio.ImageIO

class PhotoProcessorTest {
    private val processor = PhotoProcessor(25_000_000)

    private fun sample(type: String, width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.color = Color.RED
            g.fillRect(0, 0, width / 2, height)
            g.color = Color.BLUE
            g.fillRect(width / 2, 0, width - width / 2, height)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream()
        check(ImageIO.write(image, type, out))
        return out.toByteArray()
    }

    private fun dimensions(bytes: ByteArray): Pair<Int, Int> =
        ImageIO.read(bytes.inputStream()).let { it.width to it.height }

    @Test
    fun scalesBothOutputsChecksMimeAndDoesNotUpscale() {
        val input = sample("png", 3072, 1536)
        val result = processor.process(input, "image/png")
        assertEquals("image/jpeg", result.contentType)
        assertEquals(1280 to 640, dimensions(result.full))
        assertEquals(320 to 160, dimensions(result.thumbnail))
        // Synthetic 2x1 lossless WebP (red and green pixels).
        val webp = Base64.getDecoder().decode("UklGRh4AAABXRUJQVlA4TBEAAAAvAQAAAA+w//Mf8x8VMqL/AQA=")
        val small = processor.process(webp, "image/webp")
        assertEquals(2 to 1, dimensions(small.full))
        assertEquals(2 to 1, dimensions(small.thumbnail))
        assertThrows(InvalidPhoto::class.java) { processor.process(input, "image/jpeg") }
        assertThrows(InvalidPhoto::class.java) { processor.process(webp, "image/png") }
    }

    @Test
    fun rotatesJpegBeforeStrippingExifFromBothOutputs() {
        val jpeg = sample("jpeg", 400, 200)
        // APP1 segment, TIFF big-endian, one SHORT tag 0x0112 = 6 (90 degrees clockwise).
        val exif = ByteBuffer.allocate(36).putShort(0xffe1.toShort()).putShort(34)
            .put("Exif\u0000\u0000MM".toByteArray()).putShort(42).putInt(8).putShort(1)
            .putShort(0x112).putShort(3).putInt(1).putShort(6).putShort(0).putInt(0)
            .array()
        val withExif = jpeg.copyOfRange(0, 2) + exif + jpeg.copyOfRange(2, jpeg.size)
        val result = processor.process(withExif, "image/jpeg")
        assertEquals(200 to 400, dimensions(result.full))
        assertEquals(160 to 320, dimensions(result.thumbnail))
        for (output in listOf(result.full, result.thumbnail)) {
            val image = ImageIO.read(output.inputStream())
            assertTrue(Color(image.getRGB(4, 4)).red > 200)
            assertTrue(Color(image.getRGB(4, image.height - 4)).blue > 200)
            val metadata = JpegMetadataReader.readMetadata(output.inputStream())
            assertNull(metadata.getFirstDirectoryOfType(ExifIFD0Directory::class.java))
        }
    }

    @Test
    fun rejectsIncompleteJpegScanEvenWithEndMarker() {
        val jpeg = sample("jpeg", 64, 32)
        val incomplete = jpeg.copyOf(jpeg.size - 10) + jpeg.takeLast(2).toByteArray()
        assertThrows(InvalidPhoto::class.java) { processor.process(incomplete, "image/jpeg") }
    }

    @Test
    fun rejectsMultipleJpegFrames() {
        val jpeg = sample("jpeg", 32, 16)
        assertThrows(InvalidPhoto::class.java) { processor.process(jpeg + jpeg, "image/jpeg") }
    }

    @Test
    fun rejectsDamagedLossyWebpFrameHeader() {
        val webp = Base64.getDecoder().decode(
            "UklGRkoAAABXRUJQVlA4ID4AAABQAwCdASpAACAAPm02l0ikIyIhJAgAgA2JZwB2AABBGkjDQAD++R3b//5Af/5Af/5Af/yA//4hd7IDAAAAAA==")
        assertEquals(64 to 32, dimensions(processor.process(webp, "image/webp").full))
        webp[23] = 0
        assertThrows(InvalidPhoto::class.java) { processor.process(webp, "image/webp") }
    }

    @Test
    fun rejectsMultipleWebpFrames() {
        val webp = Base64.getDecoder().decode("UklGRh4AAABXRUJQVlA4TBEAAAAvAQAAAA+w//Mf8x8VMqL/AQA=")
        val pair = webp + webp.copyOfRange(12, webp.size)
        pair[4] = (pair.size - 8).toByte()
        assertThrows(InvalidPhoto::class.java) { processor.process(pair, "image/webp") }
    }

    @Test
    fun rejectsInconsistentWebpContainerSize() {
        val webp = Base64.getDecoder().decode("UklGRh4AAABXRUJQVlA4TBEAAAAvAQAAAA+w//Mf8x8VMqL/AQA=")
        webp[4] = (webp[4] - 4).toByte()
        assertThrows(InvalidPhoto::class.java) { processor.process(webp, "image/webp") }
    }

    @Test
    fun rejectsWebpFrameLargerThanDeclaredCanvas() {
        // A 1x1 VP8X canvas enclosing a 2x1 VP8L image.
        val webp = Base64.getDecoder().decode(
            "UklGRlIAAABXRUJQVlA4WAoAAAAIAAAAAAAAAAAAVlA4TBEAAAAvAQAAAA+w//Mf8x8VMqL/AQBFWElGGgAAAE1NACoAAAAIAAEBEgADAAAAAQABAAAAAAAA")
        assertThrows(InvalidPhoto::class.java) { PhotoProcessor(1).process(webp, "image/webp") }
    }

    @Test
    fun rejectsPngWithoutEndChunk() {
        val png = sample("png", 64, 32)
        assertThrows(InvalidPhoto::class.java) { processor.process(png.copyOf(png.size - 12), "image/png") }
    }

    @Test
    fun rejectsCorruptPngImageChecksum() {
        val png = sample("png", 64, 32)
        val lastCrcByte = png.size - 13
        png[lastCrcByte] = (png[lastCrcByte].toInt() xor 1).toByte()
        assertThrows(InvalidPhoto::class.java) { processor.process(png, "image/png") }
    }

    @Test
    fun rejectsMalformedAndOversizedImages() {
        val png = sample("png", 50, 50)
        assertThrows(InvalidPhoto::class.java) { PhotoProcessor(2499).process(png, "image/png") }
        assertThrows(InvalidPhoto::class.java) { processor.process(png.copyOf(20), "image/png") }
        assertThrows(InvalidPhoto::class.java) { processor.process("text".toByteArray(), "image/jpeg") }
        assertThrows(InvalidPhoto::class.java) { processor.process(png, "image/gif") }
    }
}
