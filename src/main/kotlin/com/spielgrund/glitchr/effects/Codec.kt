package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Pixels
import com.spielgrund.glitchr.image.argb
import com.spielgrund.glitchr.image.blue
import com.spielgrund.glitchr.image.green
import com.spielgrund.glitchr.image.lerpArgb
import com.spielgrund.glitchr.image.parallelRows
import com.spielgrund.glitchr.image.red
import java.util.stream.IntStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The picture through a compression method – encoded and decoded again, as often as wanted, and
 * with errors in the coded data if wanted. JPEG is the real thing (see [JpegCodec]); the
 * others are simplified, but code the way their originals do, so they break the way the originals
 * break: H.264's predicted blocks smear errors on, JPEG 2000's wavelets ripple, DXT's tiles flip
 * colors, GIF's LZW strings and ZIP's back references copy the wrong pixels and shift everything
 * after them, PNG's filters carry errors down the picture, RLE runs get the wrong length, and MP3
 * reads the rows as sound: high tones cut, frames dropped or stuttering.
 */
object Codec : Effect(
    "codec", "Codec",
    "The picture through JPEG, H.264, JPEG 2000, DXT, GIF, PNG, ZIP, RLE or MP3 – as often and as hard as you like, with broken data if you want",
) {
    private const val JPEG = 0
    private const val H264 = 1
    private const val J2K = 2
    private const val DXT = 3
    private const val GIF = 4
    private const val PNG = 5
    private const val ZIP = 6
    private const val RLE = 7
    private const val MP3 = 8

    private val codecs = listOf(
        "JPEG", "H.264 (video)", "JPEG 2000 (wavelets)", "DXT1 (game textures)", "GIF (palette + LZW)",
        "PNG (filters + deflate)", "ZIP (deflate)", "RLE (TGA, BMP)", "MP3 (rows as sound)",
    )
    private val repeatValues = (2..50).toList().toIntArray()

    override val params = listOf(
        Param.Choice(
            "codec", "Codec", codecs, H264,
            "JPEG: 8×8 blocks · H.264: predicted blocks that smear · JPEG 2000: soft, rippling wavelets · DXT1: 4×4 tiles of two colors · " +
                "GIF: few colors, LZW strings · PNG / ZIP / RLE: lossless, errors shift and copy the data · MP3: the rows played as sound",
        ),
        Param.Choice(
            "show", "Show", listOf("Picture", "How it is coded"), 0,
            "How it is coded: what the codec stores instead of the picture (Influence lays it over the picture) – " +
                "JPEG: each 8×8 block's coefficients, the average top left, orange positive, blue negative, dark dropped · " +
                "H.264: each block's prediction – blue from above, green from the left, grey flat, yellow a plane, orange and pink diagonal; " +
                "a fine grid = 4×4 blocks, pale = no correction stored · JPEG 2000: the wavelet bands, the small picture top left · " +
                "DXT1: each tile's two colors · GIF: the LZW strings, alternately lighter and darker, single pixels red · " +
                "PNG / ZIP: literal bytes red, copies colored by how far back they reach (near yellow-green, a row back blue, far violet), " +
                "PNG's row filters on the left · RLE: the runs, single pixels red · MP3: the sound spectrum of every frame, low tones left",
        ),
        Param.Slider(
            "quality", "Quality", 0, 100, 25, " %",
            "How much survives: low = coarse. PNG, ZIP and RLE lose nothing themselves – there fewer colors are kept first (100 % = all)",
        ),
        Param.Slider("repeats", "Repeats", 1, 50, 1, tip = "Encoded and decoded this many times in a row: the generation loss of saving again and again"),
        Param.Choice(
            "between", "Between repeats", listOf("Shift the blocks", "Nothing", "Scale a little"), 0,
            "Shift: every repeat the block grid lies elsewhere, so the loss keeps growing · Nothing: the same codec on the same grid soon changes no more · Scale: shrunk a little and enlarged again",
        ).shownWhen("repeats", *repeatValues),
        Param.Slider("errors", "Data errors", 0, 100, 0, " %", "Breaks the coded data before it is decoded – how much depends on the codec; Reroll for other errors"),
        Param.Toggle("errorsEvery", "Errors in every repeat", false, "Otherwise only the first coding is broken, the repeats wear it down").shownWhen("repeats", *repeatValues),
        Param.Slider("scale", "Block size", 1, 16, 1, "×", "Shrinks before compressing, so blocks and artifacts get bigger"),
        Param.Toggle("subsample", "Half color resolution (4:2:0)", true, "Colors stored at half the resolution, as JPEG, video and most codecs do: color edges blur and bleed")
            .shownWhen("codec", JPEG, H264, J2K, MP3),
        Param.Toggle("dither", "Dithering", true, "Mixes the few colors in a dot pattern so gradients survive").shownWhen("codec", GIF),
        Param.Slider("mix", "Influence", 0, 100, 100, " %", "How much of the coded picture lies over the original"),
    )

    override fun apply(src: Pixels, v: Values, seed: Long): Pixels {
        val w = src.width
        val h = src.height
        val show = v["show"] == 1
        val img = code(src, v, v["errors"] / 100.0, Random(seed), show)
        // transparency goes through the same codec (without errors), so the blocks fray beyond the picture's edge
        val a0 = src.data[0] ushr 24
        val alpha = if (show || src.data.all { it ushr 24 == a0 }) null
        else code(Pixels(w, h, IntArray(w * h) { val a = src.data[it] ushr 24; argb(255, a, a, a) }), v, 0.0, Random(seed + 1), false)
        val mix = v["mix"] / 100f
        return Pixels(w, h, IntArray(w * h) { i ->
            val s = src.data[i]
            val c = if (mix >= 1f) img.data[i] else lerpArgb(s or 0xFF000000.toInt(), img.data[i] or 0xFF000000.toInt(), mix)
            val sa = s ushr 24
            val a = if (alpha == null) sa else (sa + (red(alpha.data[i]) - sa) * mix).roundToInt().coerceIn(0, 255)
            (a shl 24) or (c and 0xFFFFFF)
        })
    }

    /** [src] through the codec as often as set, with errors [errors] 0..1; the last time drawn as its structure with [show]. */
    private fun code(src: Pixels, v: Values, errors: Double, random: Random, show: Boolean): Pixels {
        val w = src.width
        val h = src.height
        val codec = v["codec"]
        val quality = v["quality"]
        val scale = v["scale"]
        val between = v["between"]
        var img = if (scale > 1) shrink(src, scale) else src
        val repeats = v["repeats"]
        for (g in 0 until repeats) {
            val e = if (g == 0 || v.bool("errorsEvery")) errors else 0.0
            val ox = if (g > 0 && between == 0) g * 5 % 16 else 0
            val oy = if (g > 0 && between == 0) g * 3 % 16 else 0
            var work = if (ox != 0 || oy != 0) pad(img, ox, oy) else img
            if (g > 0 && between == 2) {
                work = resample(resample(work, max(1, (work.width * 0.93).roundToInt()), max(1, (work.height * 0.93).roundToInt())), work.width, work.height)
            }
            work = if (show && g == repeats - 1) structure(codec, work, quality, v, random) else roundTrip(codec, work, quality, e, v, random)
            img = if (ox != 0 || oy != 0) crop(work, ox, oy, img.width, img.height) else work
        }
        return if (scale > 1) enlarge(img, w, h) else img
    }

    /** Encodes and decodes [img] once; [e] 0..1 how broken the data is. */
    private fun roundTrip(codec: Int, img: Pixels, q: Int, e: Double, v: Values, random: Random): Pixels {
        val sub = v.bool("subsample")
        return when (codec) {
            JPEG -> JpegCodec.roundTrip(img, max(1, q), errorCount(e, 200.0), !sub, random)
            H264 -> planar(img, sub, random) { p, w, h, chroma, r -> H264Intra.code(p, w, h, if (chroma) max(0, q - 8) else q, e, r) }
            J2K -> planar(img, sub, random) { p, w, h, chroma, r -> Wavelet.code(p, w, h, q, e, r, chroma) }
            MP3 -> planar(img, sub, random) { p, w, h, chroma, r -> Mp3.code(p, w, h, q, e, r, chroma) }
            DXT -> Dxt1.code(img, q, e, random)
            GIF -> CodecStreams.gif(img, q, e, v.bool("dither"), random)
            PNG -> CodecStreams.png(img, q, e, random)
            ZIP -> CodecStreams.zip(img, q, e, random)
            else -> CodecStreams.rle(img, q, e, random)
        }
    }

    /** What [codec] stores for [img], drawn (see the tip of “Show”). */
    private fun structure(codec: Int, img: Pixels, q: Int, v: Values, random: Random): Pixels {
        val w = img.width; val h = img.height
        return when (codec) {
            JPEG -> CodecViews.jpeg(img, q)
            H264 -> H264Intra.structure(CodecViews.lumaPlane(img), w, h, q)
            J2K -> planar(img, v.bool("subsample"), random) { p, pw, ph, chroma, r -> Wavelet.code(p, pw, ph, q, 0.0, r, chroma, show = true) }
            MP3 -> CodecViews.heat(Mp3.code(CodecViews.lumaPlane(img), w, h, q, 0.0, random, false, show = true), w, h)
            DXT -> Dxt1.code(img, q, 0.0, random, show = true)
            GIF -> CodecStreams.gif(img, q, 0.0, v.bool("dither"), random, show = true)
            PNG -> CodecStreams.png(img, q, 0.0, random, show = true)
            ZIP -> CodecStreams.zip(img, q, 0.0, random, show = true)
            else -> CodecStreams.rle(img, q, 0.0, random, show = true)
        }
    }

    /** How many errors to make: none at 0, growing with the square of [e] up to [max]. */
    internal fun errorCount(e: Double, max: Double) = if (e <= 0) 0 else max(1, (e * e * max).roundToInt())

    /**
     * Runs [code] on the picture's brightness and its two color planes (YCbCr, as video does),
     * the colors at half size with [sub]; each plane with its own random numbers.
     */
    private fun planar(img: Pixels, sub: Boolean, random: Random, code: (FloatArray, Int, Int, Boolean, Random) -> FloatArray): Pixels {
        val w = img.width
        val h = img.height
        val n = w * h
        val y = FloatArray(n); val cb = FloatArray(n); val cr = FloatArray(n)
        for (i in 0 until n) {
            val c = img.data[i]
            val r = red(c).toFloat(); val g = green(c).toFloat(); val b = blue(c).toFloat()
            y[i] = 0.299f * r + 0.587f * g + 0.114f * b
            cb[i] = 128 - 0.168736f * r - 0.331264f * g + 0.5f * b
            cr[i] = 128 + 0.5f * r - 0.418688f * g - 0.081312f * b
        }
        val cw = if (sub) (w + 1) / 2 else w
        val ch = if (sub) (h + 1) / 2 else h
        val planes = arrayOf(y, if (sub) half(cb, w, h) else cb, if (sub) half(cr, w, h) else cr)
        val seeds = LongArray(3) { random.nextLong() }
        val out = arrayOfNulls<FloatArray>(3)
        IntStream.range(0, 3).parallel().forEach { k ->
            out[k] = if (k == 0) code(planes[0], w, h, false, Random(seeds[0])) else code(planes[k], cw, ch, true, Random(seeds[k]))
        }
        val oy = out[0]!!
        val ob = if (sub) double(out[1]!!, cw, ch, w, h) else out[1]!!
        val or = if (sub) double(out[2]!!, cw, ch, w, h) else out[2]!!
        return Pixels(w, h, IntArray(n) { i ->
            val yy = oy[i]; val b = ob[i] - 128; val r = or[i] - 128
            fun c(x: Float) = x.roundToInt().coerceIn(0, 255)
            argb(255, c(yy + 1.402f * r), c(yy - 0.344136f * b - 0.714136f * r), c(yy + 1.772f * b))
        })
    }

    private fun half(p: FloatArray, w: Int, h: Int): FloatArray {
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        return FloatArray(cw * ch) { k ->
            val x = k % cw * 2; val y = k / cw * 2
            val x1 = min(w - 1, x + 1); val y1 = min(h - 1, y + 1)
            (p[y * w + x] + p[y * w + x1] + p[y1 * w + x] + p[y1 * w + x1]) / 4
        }
    }

    /** A half-size plane enlarged again, bilinear. */
    private fun double(p: FloatArray, cw: Int, ch: Int, w: Int, h: Int) = FloatArray(w * h) { i ->
        val fx = ((i % w + 0.5f) / 2 - 0.5f).coerceIn(0f, cw - 1f)
        val fy = ((i / w + 0.5f) / 2 - 0.5f).coerceIn(0f, ch - 1f)
        val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(cw - 1, x0 + 1); val y1 = min(ch - 1, y0 + 1)
        val tx = fx - x0; val ty = fy - y0
        (p[y0 * cw + x0] * (1 - tx) + p[y0 * cw + x1] * tx) * (1 - ty) + (p[y1 * cw + x0] * (1 - tx) + p[y1 * cw + x1] * tx) * ty
    }

    /** Every [n]×[n] block averaged into one pixel. */
    private fun shrink(src: Pixels, n: Int): Pixels {
        val w = src.width; val h = src.height
        val cw = (w + n - 1) / n; val ch = (h + n - 1) / n
        return Pixels(cw, ch, IntArray(cw * ch) { k ->
            val bx = k % cw * n; val by = k / cw * n
            var r = 0; var g = 0; var b = 0; var count = 0
            for (y in by until min(h, by + n)) for (x in bx until min(w, bx + n)) {
                val c = src.data[y * w + x]; r += red(c); g += green(c); b += blue(c); count++
            }
            argb(255, r / count, g / count, b / count)
        })
    }

    /** Big pixels again: nearest neighbour. */
    private fun enlarge(p: Pixels, w: Int, h: Int) = Pixels(w, h, IntArray(w * h) { i ->
        p.data[min(p.height - 1, i / w * p.height / h) * p.width + min(p.width - 1, i % w * p.width / w)]
    })

    /** [ox] and [oy] pixels added on the left and top (the edge repeated), so the block grid lies elsewhere. */
    private fun pad(p: Pixels, ox: Int, oy: Int): Pixels {
        val w = p.width + ox; val h = p.height + oy
        return Pixels(w, h, IntArray(w * h) { i -> p.data[max(0, i / w - oy) * p.width + max(0, i % w - ox)] })
    }

    private fun crop(p: Pixels, ox: Int, oy: Int, w: Int, h: Int) = Pixels(w, h, IntArray(w * h) { i -> p.data[(i / w + oy) * p.width + i % w + ox] })

    private fun resample(p: Pixels, w: Int, h: Int): Pixels {
        val sx = p.width.toFloat() / w; val sy = p.height.toFloat() / h
        return Pixels(w, h, IntArray(w * h) { i ->
            val fx = ((i % w + 0.5f) * sx - 0.5f).coerceIn(0f, p.width - 1f)
            val fy = ((i / w + 0.5f) * sy - 0.5f).coerceIn(0f, p.height - 1f)
            val x0 = fx.toInt(); val y0 = fy.toInt(); val x1 = min(p.width - 1, x0 + 1); val y1 = min(p.height - 1, y0 + 1)
            val tx = fx - x0; val ty = fy - y0
            lerpArgb(lerpArgb(p.data[y0 * p.width + x0], p.data[y0 * p.width + x1], tx), lerpArgb(p.data[y1 * p.width + x0], p.data[y1 * p.width + x1], tx), ty)
        })
    }
}

/**
 * H.264 intra coding, simplified: 16×16 macroblocks, each either predicted as a whole (vertical,
 * horizontal, flat or a plane from the pixels above and to the left) or as sixteen 4×4 blocks with
 * their own direction; what the prediction misses is a 4×4 DCT, quantized by a QP from the quality.
 * The decoder predicts from what it decoded itself, so an error is carried on into the next blocks:
 * a lost slice is filled by stretching the row above down, a wrong mode or a coefficient burst smears on.
 */
internal object H264Intra {
    private val basis = Array(4) { k -> FloatArray(4) { n -> ((if (k == 0) 0.5 else sqrt(0.5)) * cos((2 * n + 1) * k * PI / 8)).toFloat() } }

    private fun fdct(b: FloatArray, out: FloatArray) {
        for (u in 0 until 4) for (v in 0 until 4) {
            var s = 0f
            for (y in 0 until 4) for (x in 0 until 4) s += basis[u][y] * basis[v][x] * b[y * 4 + x]
            out[u * 4 + v] = s
        }
    }

    private fun idct(c: FloatArray, out: FloatArray) {
        for (y in 0 until 4) for (x in 0 until 4) {
            var s = 0f
            for (u in 0 until 4) for (v in 0 until 4) s += basis[u][y] * basis[v][x] * c[u * 4 + v]
            out[y * 4 + x] = s
        }
    }

    private class Ctx(val pw: Int, val ph: Int, val rec: FloatArray)

    /** 4×4 prediction at (x0, y0) from [ctx]'s decoded pixels: 0 vertical, 1 horizontal, 2 DC, 3 diagonal down-left, 4 diagonal down-right. */
    private fun predict4(ctx: Ctx, x0: Int, y0: Int, mode: Int, out: FloatArray) {
        val pw = ctx.pw; val rec = ctx.rec
        val top = y0 > 0
        val left = x0 > 0
        val topRight = top && x0 + 4 < pw && (y0 % 16 == 0 || x0 % 16 != 12)
        val t = FloatArray(8) { i -> if (!top) 128f else rec[(y0 - 1) * pw + if (i < 4 || topRight) x0 + i else x0 + 3] }
        val l = FloatArray(4) { i -> if (!left) 128f else rec[(y0 + i) * pw + x0 - 1] }
        val tl = if (top && left) rec[(y0 - 1) * pw + x0 - 1] else 128f
        val m = when {
            mode == 0 && !top -> 2
            mode == 1 && !left -> 2
            mode == 3 && !top -> 2
            mode == 4 && !(top && left) -> 2
            else -> mode
        }
        when (m) {
            0 -> for (i in 0 until 16) out[i] = t[i % 4]
            1 -> for (i in 0 until 16) out[i] = l[i / 4]
            3 -> for (y in 0 until 4) for (x in 0 until 4) {
                out[y * 4 + x] = if (x == 3 && y == 3) (t[6] + 3 * t[7]) / 4 else (t[x + y] + 2 * t[x + y + 1] + t[x + y + 2]) / 4
            }
            4 -> for (y in 0 until 4) for (x in 0 until 4) {
                fun tt(i: Int) = if (i < 0) tl else t[i]
                fun ll(i: Int) = if (i < 0) tl else l[i]
                out[y * 4 + x] = when {
                    x > y -> (tt(x - y - 2) + 2 * tt(x - y - 1) + tt(x - y)) / 4
                    x < y -> (ll(y - x - 2) + 2 * ll(y - x - 1) + ll(y - x)) / 4
                    else -> (t[0] + 2 * tl + l[0]) / 4
                }
            }
            else -> {
                var s = 0f; var c = 0
                if (top) { for (i in 0 until 4) s += t[i]; c += 4 }
                if (left) { for (i in 0 until 4) s += l[i]; c += 4 }
                out.fill(if (c == 0) 128f else s / c)
            }
        }
    }

    /** 16×16 prediction at (x0, y0): 0 vertical, 1 horizontal, 2 DC, 3 plane. */
    private fun predict16(ctx: Ctx, x0: Int, y0: Int, mode: Int, out: FloatArray) {
        val pw = ctx.pw; val rec = ctx.rec
        val top = y0 > 0; val left = x0 > 0
        val m = when {
            mode == 0 && !top -> 2
            mode == 1 && !left -> 2
            mode == 3 && !(top && left) -> 2
            else -> mode
        }
        fun t(i: Int) = rec[(y0 - 1) * pw + x0 + i]
        fun l(i: Int) = rec[(y0 + i) * pw + x0 - 1]
        when (m) {
            0 -> for (i in 0 until 256) out[i] = t(i % 16)
            1 -> for (i in 0 until 256) out[i] = l(i / 16)
            3 -> {
                val tl = rec[(y0 - 1) * pw + x0 - 1]
                var hh = 0f; var vv = 0f
                for (k in 0 until 8) {
                    hh += (k + 1) * (t(8 + k) - (if (6 - k < 0) tl else t(6 - k)))
                    vv += (k + 1) * (l(8 + k) - (if (6 - k < 0) tl else l(6 - k)))
                }
                val a = (l(15) + t(15)) / 2
                val b = 5 * hh / 64 / 32
                val c = 5 * vv / 64 / 32
                for (y in 0 until 16) for (x in 0 until 16) out[y * 16 + x] = (a + b * (x - 7) + c * (y - 7)).coerceIn(0f, 255f)
            }
            else -> {
                var s = 0f; var c = 0
                if (top) { for (i in 0 until 16) s += t(i); c += 16 }
                if (left) { for (i in 0 until 16) s += l(i); c += 16 }
                out.fill(if (c == 0) 128f else s / c)
            }
        }
    }

    /** What was coded, handed to [code]'s caller instead of decoding (for the view). */
    class Coded(val pw: Int, val bw4: Int, val mbType: ByteArray, val modes: ByteArray, val levels: ShortArray, val rec: FloatArray)

    private val modeColors16 = intArrayOf(0x4682FF, 0x50DC5A, 0xAAAAAA, 0xF0DC3C)
    private val modeColors4 = intArrayOf(0x4682FF, 0x50DC5A, 0xAAAAAA, 0xFF9628, 0xE646C8)

    /**
     * The prediction of every block in the colors of its mode, as bright as the decoded picture; 4×4
     * macroblocks with their fine grid, blocks without a stored correction pale.
     */
    fun structure(plane: FloatArray, w: Int, h: Int, quality: Int): Pixels {
        var coded: Coded? = null
        code(plane, w, h, quality, 0.0, Random(0)) { coded = it }
        val c = coded!!
        val mbw = c.pw / 16
        return Pixels(w, h, IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val mb = (y / 16) * mbw + x / 16
            val bi = (y / 4) * c.bw4 + x / 4
            val small = c.mbType[mb].toInt() == 1
            val mode = c.modes[bi].toInt()
            var residual = false
            for (k in 0 until 16) if (c.levels[bi * 16 + k].toInt() != 0) { residual = true; break }
            val l = c.rec[y * c.pw + x] / 255.0
            var col = CodecViews.shade((if (small) modeColors4[mode] else modeColors16[mode]) or 0xFF000000.toInt(), 0.35 + 0.65 * l)
            if (!residual) col = CodecViews.mix(col, 0xFFFFFFFF.toInt(), 0.45)
            if (small) col = CodecViews.grid(col, x, y, 4, 0.8)
            CodecViews.grid(col, x, y, 16, 0.45)
        })
    }

    fun code(plane: FloatArray, w: Int, h: Int, quality: Int, e: Double, random: Random, encoded: ((Coded) -> Unit)? = null): FloatArray {
        val pw = (w + 15) / 16 * 16
        val ph = (h + 15) / 16 * 16
        val src = FloatArray(pw * ph) { i -> plane[min(h - 1, i / pw) * w + min(w - 1, i % pw)] }
        val qp = (100 - quality) * 51 / 100.0
        val step = (0.625 * 2.0.pow(qp / 6)).toFloat()
        val lambda = 0.85 * 2.0.pow((qp - 12) / 3)
        val mbw = pw / 16; val mbh = ph / 16
        val bw4 = pw / 4
        val mbType = ByteArray(mbw * mbh) // 0: 16×16, 1: 4×4
        val modes = ByteArray(bw4 * (ph / 4))
        val levels = ShortArray(pw * ph)
        val enc = Ctx(pw, ph, FloatArray(pw * ph))

        val pred = FloatArray(16); val res = FloatArray(16); val coef = FloatArray(16); val back = FloatArray(16)
        val pred16 = FloatArray(256)
        val rec16 = FloatArray(256); val lev16 = ShortArray(256)
        val lev4 = ShortArray(256); val modes4 = ByteArray(16)

        fun quant(c: Float): Short {
            val l = floor(abs(c) / step + 1f / 3).toInt().coerceAtMost(32767)
            return (sign(c) * l).toInt().toShort()
        }

        for (mby in 0 until mbh) for (mbx in 0 until mbw) {
            val x0 = mbx * 16; val y0 = mby * 16
            // whole-block prediction: the mode that fits best, then its residual
            var best = 2; var bestSad = Float.MAX_VALUE
            for (m in 0..3) {
                if ((m == 0 || m == 3) && y0 == 0) continue
                if ((m == 1 || m == 3) && x0 == 0) continue
                predict16(enc, x0, y0, m, pred16)
                var sad = 0f
                for (i in 0 until 256) sad += abs(src[(y0 + i / 16) * pw + x0 + i % 16] - pred16[i])
                if (sad < bestSad) { bestSad = sad; best = m }
            }
            predict16(enc, x0, y0, best, pred16)
            var sse16 = 0.0; var nz16 = 0
            for (b in 0 until 16) {
                val bx = b % 4 * 4; val by = b / 4 * 4
                for (i in 0 until 16) res[i] = src[(y0 + by + i / 4) * pw + x0 + bx + i % 4] - pred16[(by + i / 4) * 16 + bx + i % 4]
                fdct(res, coef)
                for (i in 0 until 16) { val l = quant(coef[i]); lev16[b * 16 + i] = l; if (l.toInt() != 0) nz16++; coef[i] = l * step }
                idct(coef, back)
                for (i in 0 until 16) {
                    val k = (by + i / 4) * 16 + bx + i % 4
                    rec16[k] = (pred16[k] + back[i]).coerceIn(0f, 255f)
                    val d = rec16[k] - src[(y0 + by + i / 4) * pw + x0 + bx + i % 4]; sse16 += d * d
                }
            }
            val cost16 = sse16 + lambda * (5 * nz16 + 4)
            // sixteen 4×4 blocks, each predicted from the ones decoded before it
            var sse4 = 0.0; var nz4 = 0
            for (b in 0 until 16) {
                val bx = x0 + b % 4 * 4; val by = y0 + b / 4 * 4
                var bm = 2; var bs = Float.MAX_VALUE
                for (m in 0..4) {
                    predict4(enc, bx, by, m, pred)
                    var sad = 0f
                    for (i in 0 until 16) sad += abs(src[(by + i / 4) * pw + bx + i % 4] - pred[i])
                    if (sad < bs) { bs = sad; bm = m }
                }
                modes4[b] = bm.toByte()
                predict4(enc, bx, by, bm, pred)
                for (i in 0 until 16) res[i] = src[(by + i / 4) * pw + bx + i % 4] - pred[i]
                fdct(res, coef)
                for (i in 0 until 16) { val l = quant(coef[i]); lev4[b * 16 + i] = l; if (l.toInt() != 0) nz4++; coef[i] = l * step }
                idct(coef, back)
                for (i in 0 until 16) {
                    val k = (by + i / 4) * pw + bx + i % 4
                    enc.rec[k] = (pred[i] + back[i]).coerceIn(0f, 255f)
                    val d = enc.rec[k] - src[k]; sse4 += d * d
                }
            }
            val cost4 = sse4 + lambda * (5 * nz4 + 48)
            val mb = mby * mbw + mbx
            val use4 = cost4 < cost16
            mbType[mb] = if (use4) 1 else 0
            for (b in 0 until 16) {
                val bi = (y0 / 4 + b / 4) * bw4 + x0 / 4 + b % 4
                modes[bi] = if (use4) modes4[b] else best.toByte()
                for (i in 0 until 16) levels[bi * 16 + i] = if (use4) lev4[b * 16 + i] else lev16[b * 16 + i]
            }
            if (!use4) for (i in 0 until 256) enc.rec[(y0 + i / 16) * pw + x0 + i % 16] = rec16[i]
        }

        if (encoded != null) {
            encoded(Coded(pw, bw4, mbType, modes, levels, enc.rec))
            return FloatArray(0)
        }
        // the errors: per macroblock a lost slice, a wrong mode, a burst of coefficients, or the
        // stream out of step – from there on to the end of the row every block reads another one's data
        val events = HashMap<Int, Int>()
        repeat(Codec.errorCount(e, mbw * mbh * 0.25)) {
            val r = random.nextDouble()
            events[random.nextInt(mbw * mbh)] = if (r < 0.2) 0 else if (r < 0.45) 1 else if (r < 0.7) 2 else 3
        }
        val dec = Ctx(pw, ph, FloatArray(pw * ph))
        val blocks4 = bw4 * (ph / 4)
        for (mby in 0 until mbh) {
            var lost = false
            var skew = 0
            var wrongOn = false
            for (mbx in 0 until mbw) {
                val x0 = mbx * 16; val y0 = mby * 16
                val mb = mby * mbw + mbx
                val event = events[mb] ?: -1
                if (event == 0) lost = true
                if (event == 3) skew = 1 + random.nextInt(blocks4 - 1)
                if (event == 1) wrongOn = true
                if (lost) {
                    // concealed: the row above stretched down
                    predict16(dec, x0, y0, 0, pred16)
                    for (i in 0 until 256) dec.rec[(y0 + i / 16) * pw + x0 + i % 16] = pred16[i]
                    continue
                }
                val burst = if (event == 2) random.nextInt(16) else -1
                val wrong = wrongOn
                if (mbType[mb].toInt() == 0) {
                    val mode = if (wrong) random.nextInt(4) else modes[(y0 / 4) * bw4 + x0 / 4].toInt()
                    predict16(dec, x0, y0, mode, pred16)
                }
                for (b in 0 until 16) {
                    val bx = x0 + b % 4 * 4; val by = y0 + b / 4 * 4
                    val bi = (by / 4) * bw4 + bx / 4
                    if (mbType[mb].toInt() == 1) {
                        predict4(dec, bx, by, if (wrong) random.nextInt(5) else modes[bi].toInt(), pred)
                    } else {
                        for (i in 0 until 16) pred[i] = pred16[(b / 4 * 4 + i / 4) * 16 + b % 4 * 4 + i % 4]
                    }
                    val from = (bi + skew) % blocks4
                    for (i in 0 until 16) coef[i] = levels[from * 16 + i] * step
                    if (b == burst) for (i in 0 until 10) coef[i] += (random.nextFloat() * 2 - 1) * 900f
                    idct(coef, back)
                    for (i in 0 until 16) dec.rec[(by + i / 4) * pw + bx + i % 4] = (pred[i] + back[i]).coerceIn(0f, 255f)
                }
            }
        }
        return FloatArray(w * h) { i -> dec.rec[i / w * pw + i % w] }
    }
}

/**
 * JPEG 2000, simplified: the reversible 5/3 wavelet over several levels, every sub-band quantized
 * (the fine detail the coarsest); errors hit whole 32×32 code blocks of a sub-band – gone, scaled,
 * noisy or copied from elsewhere – and ripple out as soft wavelet patterns.
 */
internal object Wavelet {
    private fun lift(x: FloatArray, n: Int, tmp: FloatArray, forward: Boolean) {
        if (n < 2) return
        if (forward) {
            for (i in 1 until n step 2) x[i] -= 0.5f * (x[i - 1] + if (i + 1 < n) x[i + 1] else x[i - 1])
            for (i in 0 until n step 2) x[i] += 0.25f * ((if (i > 0) x[i - 1] else x[i + 1]) + if (i + 1 < n) x[i + 1] else x[i - 1])
            val lo = (n + 1) / 2
            for (i in 0 until n) tmp[if (i % 2 == 0) i / 2 else lo + i / 2] = x[i]
            System.arraycopy(tmp, 0, x, 0, n)
        } else {
            val lo = (n + 1) / 2
            for (i in 0 until n) tmp[i] = x[if (i % 2 == 0) i / 2 else lo + i / 2]
            System.arraycopy(tmp, 0, x, 0, n)
            for (i in 0 until n step 2) x[i] -= 0.25f * ((if (i > 0) x[i - 1] else x[i + 1]) + if (i + 1 < n) x[i + 1] else x[i - 1])
            for (i in 1 until n step 2) x[i] += 0.5f * (x[i - 1] + if (i + 1 < n) x[i + 1] else x[i - 1])
        }
    }

    private fun transform(a: FloatArray, stride: Int, cw: Int, ch: Int, forward: Boolean) {
        fun rows() = parallelRows(ch) { y ->
            val line = FloatArray(cw); val tmp = FloatArray(cw)
            System.arraycopy(a, y * stride, line, 0, cw)
            lift(line, cw, tmp, forward)
            System.arraycopy(line, 0, a, y * stride, cw)
        }
        fun cols() = parallelRows(cw) { x ->
            val line = FloatArray(ch) { a[it * stride + x] }; val tmp = FloatArray(ch)
            lift(line, ch, tmp, forward)
            for (y in 0 until ch) a[y * stride + x] = line[y]
        }
        if (forward) { rows(); cols() } else { cols(); rows() }
    }

    fun code(plane: FloatArray, w: Int, h: Int, quality: Int, e: Double, random: Random, chroma: Boolean, show: Boolean = false): FloatArray {
        val a = FloatArray(w * h) { plane[it] - 128 }
        val levels = max(1, min(6, (ln(min(w, h).toDouble()) / ln(2.0)).toInt() - 3))
        val sizes = ArrayList<IntArray>()
        var cw = w; var ch = h
        repeat(levels) {
            sizes += intArrayOf(cw, ch)
            transform(a, w, cw, ch, true)
            cw = (cw + 1) / 2; ch = (ch + 1) / 2
        }
        val base = (1 + ((100 - quality) / 100.0).pow(2) * 120 * (if (chroma) 1.4 else 1.0)).toFloat()
        fun quantize(x0: Int, y0: Int, x1: Int, y1: Int, step: Float) {
            for (y in y0 until y1) for (x in x0 until x1) {
                val c = a[y * w + x]
                val l = floor(abs(c) / step)
                a[y * w + x] = if (l == 0f) 0f else sign(c) * (l + 0.5f) * step
            }
        }
        // the sub-bands: per level the three detail bands beside the smaller low band
        class Band(val x0: Int, val y0: Int, val x1: Int, val y1: Int, val step: Float)
        val bands = ArrayList<Band>()
        for ((k, s) in sizes.withIndex()) {
            val lw = (s[0] + 1) / 2; val lh = (s[1] + 1) / 2
            val step = base * 0.6f.pow(k)
            bands += Band(lw, 0, s[0], lh, step)
            bands += Band(0, lh, lw, s[1], step)
            bands += Band(lw, lh, s[0], s[1], step)
        }
        val ll = Band(0, 0, cw, ch, max(0.5f, base * 0.6f.pow(levels) * 0.5f))
        for (b in bands) quantize(b.x0, b.y0, b.x1, b.y1, b.step)
        quantize(ll.x0, ll.y0, ll.x1, ll.y1, ll.step)

        if (show) {
            // the bands as they are stored: the small picture top left, the details as grey around 128
            return FloatArray(w * h) { i -> if (i % w < cw && i / w < ch) a[i] + 128 else (128 + a[i] * 4).coerceIn(0f, 255f) }
        }
        // the errors: whole code blocks broken
        repeat(Codec.errorCount(e, 4 + w * h / 1024.0)) {
            // the coarser bands more often: their errors spread wide
            val b = if (random.nextDouble() < 0.08) ll else bands[min(bands.size - 1, (sqrt(random.nextDouble()) * bands.size).toInt())]
            val bw = b.x1 - b.x0; val bh = b.y1 - b.y0
            if (bw <= 0 || bh <= 0) return@repeat
            val size = 32
            val bx = b.x0 + random.nextInt(max(1, (bw + size - 1) / size)) * size
            val by = b.y0 + random.nextInt(max(1, (bh + size - 1) / size)) * size
            val kind = random.nextInt(4)
            val factor = (random.nextFloat() * 8 - 4)
            val fromX = b.x0 + random.nextInt(bw); val fromY = b.y0 + random.nextInt(bh)
            for (y in by until min(b.y1, by + size)) for (x in bx until min(b.x1, bx + size)) {
                val i = y * w + x
                a[i] = when (kind) {
                    0 -> 0f
                    1 -> a[i] * factor
                    2 -> a[i] + (random.nextFloat() * 2 - 1) * b.step * 6
                    else -> a[(b.y0 + (fromY - b.y0 + y - by) % bh) * w + b.x0 + (fromX - b.x0 + x - bx) % bw]
                }
            }
        }
        for (s in sizes.reversed()) transform(a, w, s[0], s[1], false)
        for (i in a.indices) a[i] += 128
        return a
    }
}

/**
 * MP3, simplified: the rows one after another are a sound wave, cut into frames by an MDCT (as MP3
 * does); the high tones are cut off and the rest quantized, the coarser the higher. Errors drop
 * frames, make them stutter (a frame from shortly before again) or hiss.
 */
internal object Mp3 {
    private const val M = 32
    private val window = FloatArray(2 * M) { n -> sin(PI * (n + 0.5) / (2 * M)).toFloat() }
    private val cosTable = FloatArray(2 * M * M) { i ->
        val n = i / M; val k = i % M
        cos(PI / M * (n + 0.5 + M / 2.0) * (k + 0.5)).toFloat()
    }

    fun code(plane: FloatArray, w: Int, h: Int, quality: Int, e: Double, random: Random, chroma: Boolean, show: Boolean = false): FloatArray {
        val n = w * h
        val blocks = (n + M - 1) / M
        val len = (blocks + 2) * M
        val x = FloatArray(len) { i -> plane[(i - M).coerceIn(0, n - 1)] - 128 }
        val frames = blocks + 1
        val coef = FloatArray(frames * M)
        parallelRows(frames) { f ->
            val o = f * M
            for (k in 0 until M) {
                var s = 0f
                for (j in 0 until 2 * M) s += x[o + j] * window[j] * cosTable[j * M + k]
                coef[o + k] = s
            }
        }
        val qf = quality / 100.0
        val cutoff = max(1, (M * (0.06 + 0.94 * qf.pow(1.5))).roundToInt())
        val step = (0.5 + (1 - qf).pow(2) * 90 * (if (chroma) 1.5 else 1.0)).toFloat()
        for (f in 0 until frames) for (k in 0 until M) {
            val i = f * M + k
            if (k >= cutoff) { coef[i] = 0f; continue }
            val s = step * (1 + 2f * k / M)
            val l = floor(abs(coef[i]) / s + 0.3f)
            coef[i] = sign(coef[i]) * l * s
        }
        if (show) {
            // every frame's spectrum where its pixels lie: low tones first, loudness as 0..255
            return FloatArray(n) { i -> min(255f, 34f * ln(1f + abs(coef[(i / M + 1) * M + i % M]))) }
        }
        // the errors: dropouts, stutters and hiss, each over a few frames
        repeat(Codec.errorCount(e, frames * 0.03)) {
            val f0 = random.nextInt(frames)
            val run = 1 + random.nextInt(64)
            val kind = random.nextInt(3)
            val back = 1 + random.nextInt(6)
            for (f in f0 until min(frames, f0 + run)) {
                for (k in 0 until M) {
                    val i = f * M + k
                    coef[i] = when (kind) {
                        0 -> 0f
                        1 -> if (f - back >= 0) coef[(f - back) * M + k] else 0f
                        else -> coef[i] + if (k > M / 3) (random.nextFloat() * 2 - 1) * 600f / (1 + k / 8f) else 0f
                    }
                }
            }
        }
        val y = FloatArray(len)
        val part = Array(frames) { FloatArray(2 * M) }
        parallelRows(frames) { f ->
            val o = f * M
            val p = part[f]
            for (j in 0 until 2 * M) {
                var s = 0f
                for (k in 0 until M) s += coef[o + k] * cosTable[j * M + k]
                p[j] = s * window[j] * 2f / M
            }
        }
        for (f in 0 until frames) for (j in 0 until 2 * M) y[f * M + j] += part[f][j]
        return FloatArray(n) { y[it + M] + 128 }
    }
}

/**
 * DXT1 / BC1, the texture compression of games: every 4×4 tile keeps two colors and, per pixel, which
 * of the (two or four) colors between them it is. Errors flip bits of the colors, scramble the
 * indices, swap the two colors or copy another tile.
 */
internal object Dxt1 {
    fun code(img: Pixels, quality: Int, e: Double, random: Random, show: Boolean = false): Pixels {
        val w = img.width; val h = img.height
        val bw = (w + 3) / 4; val bh = (h + 3) / 4
        val blocks = bw * bh
        val rb = 2 + (3 * quality + 50) / 100
        val gb = min(6, rb + 1)
        val four = quality >= 30
        val ep0 = IntArray(blocks); val ep1 = IntArray(blocks); val idx = IntArray(blocks)
        fun qz(c: Float, bits: Int) = (c / 255f * ((1 shl bits) - 1)).roundToInt().coerceIn(0, (1 shl bits) - 1)
        fun dq(l: Int, bits: Int) = l * 255f / ((1 shl bits) - 1)
        fun pack(r: Float, g: Float, b: Float) = (qz(r, rb) shl 16) or (qz(g, gb) shl 8) or qz(b, rb)
        fun unpack(p: Int) = floatArrayOf(dq(p shr 16 and 0xFF, rb), dq(p shr 8 and 0xFF, gb), dq(p and 0xFF, rb))
        fun palette(a: Int, b: Int): Array<FloatArray> {
            val c0 = unpack(a); val c1 = unpack(b)
            return if (four) arrayOf(c0, c1, FloatArray(3) { (2 * c0[it] + c1[it]) / 3 }, FloatArray(3) { (c0[it] + 2 * c1[it]) / 3 })
            else arrayOf(c0, c1)
        }
        parallelRows(bh) { by ->
            val px = Array(16) { FloatArray(3) }
            for (bx in 0 until bw) {
                for (i in 0 until 16) {
                    val c = img.data[min(h - 1, by * 4 + i / 4) * w + min(w - 1, bx * 4 + i % 4)]
                    px[i][0] = red(c).toFloat(); px[i][1] = green(c).toFloat(); px[i][2] = blue(c).toFloat()
                }
                // the two ends: the extremes along the tile's color spread, pulled in a little
                val lo = FloatArray(3) { ch -> px.minOf { it[ch] } }
                val hi = FloatArray(3) { ch -> px.maxOf { it[ch] } }
                val axis = FloatArray(3) { hi[it] - lo[it] }
                var mn = Float.MAX_VALUE; var mx = -Float.MAX_VALUE; var a = px[0]; var b = px[0]
                for (p in px) {
                    val d = p[0] * axis[0] + p[1] * axis[1] + p[2] * axis[2]
                    if (d < mn) { mn = d; a = p }
                    if (d > mx) { mx = d; b = p }
                }
                val inset = FloatArray(3) { (b[it] - a[it]) / 16 }
                val k = by * bw + bx
                ep0[k] = pack(b[0] - inset[0], b[1] - inset[1], b[2] - inset[2])
                ep1[k] = pack(a[0] + inset[0], a[1] + inset[1], a[2] + inset[2])
                val pal = palette(ep0[k], ep1[k])
                var bits = 0
                for (i in 0 until 16) {
                    var best = 0; var bd = Float.MAX_VALUE
                    for ((j, c) in pal.withIndex()) {
                        val d = (c[0] - px[i][0]).let { it * it } + (c[1] - px[i][1]).let { it * it } + (c[2] - px[i][2]).let { it * it }
                        if (d < bd) { bd = d; best = j }
                    }
                    bits = bits or (best shl (2 * i))
                }
                idx[k] = bits
            }
        }
        if (show) {
            // every tile's two stored colors: each pixel shows the end it is closer to
            return Pixels(w, h, IntArray(w * h) { i ->
                val x = i % w; val y = i / w
                val k = (y / 4) * bw + x / 4
                val j = (idx[k] ushr (2 * ((y % 4) * 4 + x % 4))) and 3
                val c = palette(ep0[k], ep1[k])[if (j == 0 || j == 2) 0 else 1]
                CodecViews.grid(CodecViews.rgb(c[0].toDouble(), c[1].toDouble(), c[2].toDouble()), x, y, 4, 0.55)
            })
        }
        repeat(Codec.errorCount(e, blocks * 0.15)) {
            val k = random.nextInt(blocks)
            when (random.nextInt(4)) {
                0 -> {
                    val bit = random.nextInt(3)
                    val shift = intArrayOf(16 + random.nextInt(rb), 8 + random.nextInt(gb), random.nextInt(rb))[bit]
                    if (random.nextBoolean()) ep0[k] = ep0[k] xor (1 shl shift) else ep1[k] = ep1[k] xor (1 shl shift)
                }
                1 -> idx[k] = random.nextInt()
                2 -> { val t = ep0[k]; ep0[k] = ep1[k]; ep1[k] = t }
                else -> { val o = random.nextInt(blocks); ep0[k] = ep0[o]; ep1[k] = ep1[o]; idx[k] = idx[o] }
            }
        }
        val colors = IntArray(blocks * 4)
        for (k in 0 until blocks) {
            val pal = palette(ep0[k], ep1[k])
            for (j in 0 until 4) {
                val c = pal[if (four) j else j and 1]
                colors[k * 4 + j] = argb(255, c[0].roundToInt().coerceIn(0, 255), c[1].roundToInt().coerceIn(0, 255), c[2].roundToInt().coerceIn(0, 255))
            }
        }
        return Pixels(w, h, IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            val k = (y / 4) * bw + x / 4
            colors[k * 4 + ((idx[k] ushr (2 * ((y % 4) * 4 + x % 4))) and 3)]
        })
    }
}
