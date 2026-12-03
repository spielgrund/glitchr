package com.spielgrund.glitchr.export

import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException

/**
 * FFmpeg, if it is installed: its x264 encoder makes MP4s with exactly the colors of the picture
 * (JCodec's own encoder drifts towards red and magenta the more it compresses) and much smaller
 * files, its libvpx makes WebM (VP9, with transparency if wanted). GlitchR hands it the finished
 * frames as raw RGB(A) through a pipe; FFmpeg converts them to Rec. 709 in the TV range (or the full
 * range) and tags the video so.
 */
object Ffmpeg {
    /** The ffmpeg program and the encoders it lists; null if there is none. */
    private val found: Pair<String, String>? by lazy { find() }

    /** The ffmpeg program if it can make H.264; null if not. */
    val path: String? get() = found?.takeIf { "libx264" in it.second }?.first

    /** The ffmpeg program if it can make VP9 for WebM; null if not. */
    val webmPath: String? get() = found?.takeIf { "libvpx-vp9" in it.second }?.first

    /** What a running [Encoder] makes. */
    enum class Kind { H264, VP9 }

    private fun find(): Pair<String, String>? {
        val windows = System.getProperty("os.name").lowercase().contains("win")
        val name = if (windows) "ffmpeg.exe" else "ffmpeg"
        val dirs = (System.getenv("PATH") ?: "").split(File.pathSeparator).filter { it.isNotBlank() } +
            if (windows) listOf("C:\\ffmpeg\\bin", "C:\\Program Files\\ffmpeg\\bin", System.getenv("LOCALAPPDATA")?.let { "$it\\Microsoft\\WinGet\\Links" } ?: "")
            else listOf("/usr/local/bin", "/opt/homebrew/bin", "/usr/bin")
        val found = dirs.map { File(it.trim('"'), name) }.firstOrNull { it.isFile } ?: return null
        // which encoders it has
        return try {
            val p = ProcessBuilder(found.path, "-hide_banner", "-encoders").redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor()
            found.path to text
        } catch (e: IOException) {
            null
        }
    }

    /** The color settings for the video: Rec. 709, TV or full range, converted with care. */
    private fun colorArgs(fullRange: Boolean, alpha: Boolean = false): List<String> {
        val range = if (fullRange) "pc" else "tv"
        return listOf(
            "-vf", "scale=out_color_matrix=bt709:out_range=${if (fullRange) "full" else "limited"}:flags=accurate_rnd+full_chroma_int+bicubic",
            "-pix_fmt", if (alpha) "yuva420p" else "yuv420p",
            "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", range,
        )
    }

    /**
     * A running encode: frames go in as they come, [finish] closes the file. H.264 into MP4, or VP9
     * into WebM – with [alpha] keeping the frames' transparency.
     */
    class Encoder(
        out: File, width: Int, height: Int, fps: Int, fullRange: Boolean, crf: Int = 17,
        private val kind: Kind = Kind.H264, private val alpha: Boolean = false,
    ) {
        private val process: Process
        private val input: java.io.OutputStream
        private val errors = StringBuilder()
        private val reader: Thread
        private val channels = if (alpha) 4 else 3
        private val bytes = ByteArray(width * height * channels)

        init {
            val exe = (if (kind == Kind.VP9) webmPath else path) ?: error("FFmpeg not found")
            val source = listOf(
                exe, "-y", "-hide_banner", "-loglevel", "error",
                "-f", "rawvideo", "-pix_fmt", if (alpha) "rgba" else "rgb24", "-s", "${width}x$height", "-r", fps.toString(), "-i", "-",
            )
            val codec = when (kind) {
                Kind.H264 -> listOf("-c:v", "libx264", "-preset", "medium", "-crf", crf.toString())
                // constant quality (bitrate 0 = no cap), the good-quality speed, rows in parallel
                Kind.VP9 -> listOf("-c:v", "libvpx-vp9", "-crf", crf.toString(), "-b:v", "0", "-deadline", "good", "-cpu-used", "2", "-row-mt", "1") +
                    if (alpha) listOf("-auto-alt-ref", "0") else emptyList()
            }
            val container = if (kind == Kind.H264) listOf("-movflags", "+faststart") else listOf("-f", "webm")
            val command = source + codec + colorArgs(fullRange, alpha) + container + out.path
            process = ProcessBuilder(command).start()
            input = process.outputStream.buffered(1 shl 20)
            // read what it says, so it never blocks on a full pipe
            reader = Thread { process.errorStream.bufferedReader().forEachLine { synchronized(errors) { errors.appendLine(it) } } }.apply { isDaemon = true; start() }
        }

        fun frame(image: BufferedImage) {
            val w = image.width
            val h = image.height
            val rgb = image.getRGB(0, 0, w, h, null, 0, w)
            var k = 0
            for (c in rgb) {
                bytes[k++] = (c shr 16).toByte(); bytes[k++] = (c shr 8).toByte(); bytes[k++] = c.toByte()
                if (alpha) bytes[k++] = (c ushr 24).toByte()
            }
            try {
                input.write(bytes)
            } catch (e: IOException) {
                throw IOException("FFmpeg stopped: " + synchronized(errors) { errors.toString().trim() }, e)
            }
        }

        /** Ends the video; throws if FFmpeg failed. */
        fun finish() {
            try { input.close() } catch (_: IOException) {}
            val code = process.waitFor()
            reader.join(2000)
            if (code != 0) throw IOException("FFmpeg failed: " + synchronized(errors) { errors.toString().trim() })
        }

        /** Stops without a finished file. */
        fun cancel() {
            try { input.close() } catch (_: IOException) {}
            process.destroy()
        }
    }

    /**
     * [image] through the encoder and back, as a player shows it: encoded as a one-frame MP4 the way
     * the export does it, then decoded to RGB honoring the video's tags. Null if FFmpeg can't.
     */
    fun roundTrip(image: BufferedImage, fullRange: Boolean): BufferedImage? {
        val exe = path ?: return null
        val tmp = File.createTempFile("glitchr-preview", ".mp4")
        try {
            val enc = Encoder(tmp, image.width, image.height, 25, fullRange)
            enc.frame(image)
            enc.finish()
            val w = image.width
            val h = image.height
            val p = ProcessBuilder(exe, "-hide_banner", "-loglevel", "error", "-i", tmp.path, "-frames:v", "1",
                "-vf", "scale=flags=accurate_rnd+full_chroma_int+bicubic", "-f", "rawvideo", "-pix_fmt", "rgb24", "-")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val data = p.inputStream.readBytes()
            p.waitFor()
            if (data.size < w * h * 3) return null
            val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            val rgb = IntArray(w * h) { i -> ((data[i * 3].toInt() and 0xFF) shl 16) or ((data[i * 3 + 1].toInt() and 0xFF) shl 8) or (data[i * 3 + 2].toInt() and 0xFF) }
            out.setRGB(0, 0, w, h, rgb, 0, w)
            return out
        } catch (e: Exception) {
            return null
        } finally {
            tmp.delete()
        }
    }
}
