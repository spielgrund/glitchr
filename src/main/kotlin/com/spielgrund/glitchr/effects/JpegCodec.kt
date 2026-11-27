package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Pixels
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.ImageWriteParam
import javax.imageio.ImageWriter
import javax.imageio.metadata.IIOMetadata
import javax.imageio.metadata.IIOMetadataNode
import kotlin.random.Random

/**
 * Real JPEG compression for [Codec]: encoded by the JDK's JPEG writer and decoded again, with random
 * bytes of the entropy-coded data overwritten for data errors.
 */
internal object JpegCodec {
    /** [img] encoded at [quality] (1..100) and decoded, with [corrupt] broken bytes; colors at full resolution with [fullChroma]. */
    fun roundTrip(img: Pixels, quality: Int, corrupt: Int, fullChroma: Boolean, random: Random): Pixels {
        val rgb = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
        rgb.setRGB(0, 0, img.width, img.height, img.data, 0, img.width)
        val bytes = encode(rgb, quality.coerceIn(1, 100), fullChroma)
        val out = (if (corrupt > 0) decodeCorrupted(bytes, corrupt, random) else null) ?: decode(bytes) ?: rgb
        val p = Pixels.of(out)
        for (i in p.data.indices) p.data[i] = p.data[i] or 0xFF000000.toInt()
        return p
    }

    private fun encode(img: BufferedImage, quality: Int, fullChroma: Boolean): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val bytes = ByteArrayOutputStream()
        ImageIO.createImageOutputStream(bytes).use { stream ->
            writer.output = stream
            val param = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = quality / 100f
            }
            val metadata = if (fullChroma) fullChromaMetadata(writer, img, param) else null
            writer.write(null, IIOImage(img, null, metadata), param)
        }
        writer.dispose()
        return bytes.toByteArray()
    }

    /** Metadata that sets every component's sampling factor to 1 (no chroma subsampling); null if unsupported. */
    private fun fullChromaMetadata(writer: ImageWriter, img: BufferedImage, param: ImageWriteParam): IIOMetadata? = try {
        val format = "javax_imageio_jpeg_image_1.0"
        val metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(img), param)
        val tree = metadata.getAsTree(format) as IIOMetadataNode
        val components = tree.getElementsByTagName("componentSpec")
        for (i in 0 until components.length) {
            val c = components.item(i) as IIOMetadataNode
            c.setAttribute("HsamplingFactor", "1")
            c.setAttribute("VsamplingFactor", "1")
        }
        metadata.setFromTree(format, tree)
        metadata
    } catch (e: Exception) {
        null
    }

    private fun decode(bytes: ByteArray): BufferedImage? = try {
        ImageIO.read(bytes.inputStream())
    } catch (e: Exception) {
        null
    }

    /**
     * Overwrites [count] random bytes of the entropy-coded data (after the start-of-scan header), never
     * creating or breaking 0xFF marker bytes. Some corruptions make the decoder give up; then a few
     * other random variants are tried.
     */
    private fun decodeCorrupted(bytes: ByteArray, count: Int, random: Random): BufferedImage? {
        val start = scanDataStart(bytes) ?: return null
        val end = bytes.size - 2
        if (end - start < 16) return null
        repeat(5) {
            val broken = bytes.copyOf()
            repeat(count) {
                val i = random.nextInt(start, end)
                if (broken[i] != 0xFF.toByte() && broken[i - 1] != 0xFF.toByte()) broken[i] = random.nextInt(0, 255).toByte()
            }
            decode(broken)?.let { return it }
        }
        return null
    }

    private fun scanDataStart(bytes: ByteArray): Int? {
        for (i in 2 until bytes.size - 4) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xDA.toByte()) {
                val len = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
                return i + 2 + len
            }
        }
        return null
    }
}
