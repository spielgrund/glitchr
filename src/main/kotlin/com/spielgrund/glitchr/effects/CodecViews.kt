package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Pixels
import com.spielgrund.glitchr.image.argb
import com.spielgrund.glitchr.image.blue
import com.spielgrund.glitchr.image.green
import com.spielgrund.glitchr.image.luma
import com.spielgrund.glitchr.image.parallelRows
import com.spielgrund.glitchr.image.red
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** The “how it is coded” views of [Codec]: what each codec stores, drawn as a picture. */
internal object CodecViews {
    fun rgb(r: Double, g: Double, b: Double) = argb(255, r.roundToInt().coerceIn(0, 255), g.roundToInt().coerceIn(0, 255), b.roundToInt().coerceIn(0, 255))

    /** [c] scaled in brightness by [k]. */
    fun shade(c: Int, k: Double) = rgb(red(c) * k, green(c) * k, blue(c) * k)

    /** [a] and [b] mixed, [t] of [b]. */
    fun mix(a: Int, b: Int, t: Double) = rgb(red(a) + (red(b) - red(a)) * t, green(a) + (green(b) - green(a)) * t, blue(a) + (blue(b) - blue(a)) * t)

    /** A fully saturated color of hue [h] (0..1) at brightness [v]. */
    fun hue(h: Double, v: Double): Int {
        val x = (h - kotlin.math.floor(h)) * 6
        val f = x - x.toInt()
        val (r, g, b) = when (x.toInt()) {
            0 -> Triple(1.0, f, 0.0)
            1 -> Triple(1 - f, 1.0, 0.0)
            2 -> Triple(0.0, 1.0, f)
            3 -> Triple(0.0, 1 - f, 1.0)
            4 -> Triple(f, 0.0, 1.0)
            else -> Triple(1.0, 0.0, 1 - f)
        }
        return rgb(r * 255 * v, g * 255 * v, b * 255 * v)
    }

    /** Black – violet – red – yellow – white for [t] 0..1. */
    fun heat(t: Double): Int {
        val stops = arrayOf(doubleArrayOf(0.0, 0.0, 0.0), doubleArrayOf(90.0, 20.0, 140.0), doubleArrayOf(230.0, 40.0, 50.0), doubleArrayOf(255.0, 200.0, 40.0), doubleArrayOf(255.0, 255.0, 255.0))
        val x = t.coerceIn(0.0, 1.0) * (stops.size - 1)
        val i = min(stops.size - 2, x.toInt())
        val f = x - i
        return rgb(stops[i][0] + (stops[i + 1][0] - stops[i][0]) * f, stops[i][1] + (stops[i + 1][1] - stops[i][1]) * f, stops[i][2] + (stops[i + 1][2] - stops[i][2]) * f)
    }

    /** A plane of 0..255 drawn as heat. */
    fun heat(plane: FloatArray, w: Int, h: Int) = Pixels(w, h, IntArray(w * h) { heat(plane[it] / 255.0) })

    /**
     * Back references and literals (see [CodecStreams]): a literal byte red, a copy in a color by how far
     * back it reaches (near: yellow and green, a row back: blue, far: violet), as bright as the picture
     * there; the first pixel of every token darker, so the tokens show as segments.
     */
    fun lzColor(literal: Boolean, distance: Int, start: Boolean, picture: Int): Int {
        val l = luma(picture) / 255.0
        val c = if (literal) rgb(255.0, 50.0, 60.0)
        else hue(0.15 + 0.7 * ln(distance.toDouble()) / ln(32768.0), 0.45 + 0.55 * l)
        return if (start) shade(c, 0.45) else c
    }

    private val lumaTable = intArrayOf(
        16, 11, 10, 16, 24, 40, 51, 61, 12, 12, 14, 19, 26, 58, 60, 55, 14, 13, 16, 24, 40, 57, 69, 56, 14, 17, 22, 29, 51, 87, 80, 62,
        18, 22, 37, 56, 68, 109, 103, 77, 24, 35, 55, 64, 81, 104, 113, 92, 49, 64, 78, 87, 103, 121, 120, 101, 72, 92, 95, 98, 112, 100, 103, 99,
    )
    private val dct8 = Array(8) { k -> DoubleArray(8) { n -> (if (k == 0) sqrt(0.125) else 0.5) * cos((2 * n + 1) * k * PI / 16) } }

    /**
     * JPEG: every 8×8 block as the coefficients it keeps after quantizing (the brightness): top left the
     * average (grey), towards the bottom right ever finer patterns – orange positive, blue negative,
     * dark where nothing is left.
     */
    fun jpeg(img: Pixels, quality: Int): Pixels {
        val w = img.width; val h = img.height
        val q = quality.coerceIn(1, 100)
        val s = if (q < 50) 5000 / q else 200 - 2 * q
        val table = IntArray(64) { ((lumaTable[it] * s + 50) / 100).coerceIn(1, 255) }
        val out = Pixels(w, h)
        val bw = (w + 7) / 8
        parallelRows((h + 7) / 8) { by ->
            val block = DoubleArray(64); val coef = DoubleArray(64)
            for (bx in 0 until bw) {
                for (i in 0 until 64) block[i] = luma(img.data[min(h - 1, by * 8 + i / 8) * w + min(w - 1, bx * 8 + i % 8)]) - 128.0
                for (u in 0 until 8) for (v in 0 until 8) {
                    var sum = 0.0
                    for (y in 0 until 8) for (x in 0 until 8) sum += dct8[u][y] * dct8[v][x] * block[y * 8 + x]
                    coef[u * 8 + v] = sum
                }
                val dc = (coef[0] / table[0]).roundToInt() * table[0] / 8.0 + 128
                for (i in 0 until 64) {
                    val x = bx * 8 + i % 8; val y = by * 8 + i / 8
                    if (x >= w || y >= h) continue
                    val level = (coef[i] / table[i]).roundToInt()
                    out.data[y * w + x] = when {
                        i == 0 -> rgb(dc, dc, dc)
                        level == 0 -> rgb(dc * 0.3, dc * 0.3, dc * 0.32)
                        else -> {
                            val m = 0.35 + 0.65 * min(1.0, ln(1.0 + abs(level)) / ln(48.0))
                            if (level > 0) rgb(255 * m, 150 * m, 40 * m) else rgb(60 * m, 140 * m, 255 * m)
                        }
                    }
                }
            }
        }
        return out
    }

    /** Tiles' edges a little darker, so the grid shows. */
    fun grid(c: Int, x: Int, y: Int, size: Int, k: Double = 0.7) = if (x % size == 0 || y % size == 0) shade(c, k) else c

    fun lumaPlane(img: Pixels) = FloatArray(img.data.size) { luma(img.data[it]).toFloat() }

    internal fun maxOf3(a: Int, b: Int, c: Int) = max(a, max(b, c))
}
