package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Pixels
import com.spielgrund.glitchr.image.argb
import com.spielgrund.glitchr.image.blue
import com.spielgrund.glitchr.image.dominantColors
import com.spielgrund.glitchr.image.green
import com.spielgrund.glitchr.image.nearestColor
import com.spielgrund.glitchr.image.red
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * The codecs of [Codec] that turn the picture into a stream of symbols: GIF (palette + LZW), PNG
 * (row filters + deflate), ZIP (deflate) and RLE. Their decoders never give up on broken data – a
 * wrong code, length or distance just copies the wrong pixels and shifts everything after it, and
 * what is missing at the end stays black.
 */
internal object CodecStreams {
    // ---- GIF ----

    fun gif(img: Pixels, quality: Int, e: Double, dither: Boolean, random: Random, show: Boolean = false): Pixels {
        val w = img.width; val h = img.height; val n = w * h
        val k = 2 + ((quality / 100.0).pow(2) * 254).roundToInt()
        val palette = dominantColors(img, k, random.nextLong())
        // nearest palette color, cached per 15-bit color
        val cache = IntArray(32768) { -1 }
        fun nearest(r: Int, g: Int, b: Int): Int {
            val key = (r shr 3 shl 10) or (g shr 3 shl 5) or (b shr 3)
            if (cache[key] < 0) cache[key] = nearestColor(palette, argb(255, r or 4, g or 4, b or 4))
            return cache[key]
        }
        val idx = IntArray(n)
        if (dither) {
            // Floyd–Steinberg
            val err = Array(2) { FloatArray((w + 2) * 3) }
            for (y in 0 until h) {
                val cur = err[y % 2]; val next = err[(y + 1) % 2]
                next.fill(0f)
                for (x in 0 until w) {
                    val c = img.data[y * w + x]
                    val r = (red(c) + cur[(x + 1) * 3]).roundToInt().coerceIn(0, 255)
                    val g = (green(c) + cur[(x + 1) * 3 + 1]).roundToInt().coerceIn(0, 255)
                    val b = (blue(c) + cur[(x + 1) * 3 + 2]).roundToInt().coerceIn(0, 255)
                    val p = nearest(r, g, b)
                    idx[y * w + x] = p
                    val d = floatArrayOf((r - red(palette[p])).toFloat(), (g - green(palette[p])).toFloat(), (b - blue(palette[p])).toFloat())
                    for (ch in 0 until 3) {
                        cur[(x + 2) * 3 + ch] += d[ch] * 7 / 16
                        next[x * 3 + ch] += d[ch] * 3 / 16
                        next[(x + 1) * 3 + ch] += d[ch] * 5 / 16
                        next[(x + 2) * 3 + ch] += d[ch] / 16
                    }
                }
            }
        } else {
            for (i in 0 until n) { val c = img.data[i]; idx[i] = nearest(red(c), green(c), blue(c)) }
        }

        var minBits = 2
        while ((1 shl minBits) < k) minBits++
        val clear = 1 shl minBits
        val end = clear + 1
        // encode: the codes, and how many codes were defined when each was written
        val codes = IntArray(n + 2 + n / 1000 + 8)
        val defined = IntArray(codes.size)
        var count = 0
        val table = IntArray(1 shl 20) { -1 }
        val used = IntArray(4096)
        var usedCount = 0
        var next = end + 1
        fun emit(c: Int) { codes[count] = c; defined[count] = next; count++ }
        emit(clear)
        var prefix = idx[0]
        for (i in 1 until n) {
            val key = (prefix shl 8) or idx[i]
            val t = table[key]
            if (t >= 0) { prefix = t; continue }
            emit(prefix)
            if (next < 4096) {
                table[key] = next; used[usedCount++] = key; next++
            } else {
                emit(clear)
                for (u in 0 until usedCount) table[used[u]] = -1
                usedCount = 0
                next = end + 1
            }
            prefix = idx[i]
        }
        emit(prefix)
        emit(end)

        // the errors: codes replaced by other codes that existed (the clear code among them)
        repeat(Codec.errorCount(e, count * 0.01)) {
            val i = 1 + random.nextInt(count - 2)
            var c = random.nextInt(defined[i])
            if (c == end) c = clear
            codes[i] = c
        }

        // decode
        val out = IntArray(n)
        val owner = IntArray(n)
        var current = 0
        var pos = 0
        val pre = IntArray(4096); val suf = IntArray(4096); val firstOf = IntArray(4096)
        for (c in 0 until clear) { pre[c] = -1; suf[c] = c; firstOf[c] = c }
        val stack = IntArray(4097)
        fun write(code: Int) {
            var c = code; var s = 0
            while (c >= 0 && s < stack.size) { stack[s++] = suf[c]; c = pre[c] }
            while (s > 0 && pos < n) { owner[pos] = current; out[pos++] = stack[--s] }
        }
        next = end + 1
        var prev = -1
        for (ci in 0 until count) {
            if (pos >= n) break
            var c = codes[ci]
            current = ci
            if (c == clear) { next = end + 1; prev = -1; continue }
            if (c == end) break
            if (prev < 0) {
                if (c >= clear) c %= clear
                write(c); prev = c; continue
            }
            if (c < next && c != clear && c != end) {
                write(c)
                if (next < 4096) { pre[next] = prev; suf[next] = firstOf[c]; firstOf[next] = firstOf[prev]; next++ }
                prev = c
            } else {
                // the code being defined right now (or a broken one): the previous string plus its first pixel
                if (next < 4096) {
                    pre[next] = prev; suf[next] = firstOf[prev]; firstOf[next] = firstOf[prev]
                    write(next); prev = next; next++
                } else {
                    write(prev)
                }
            }
        }
        if (show) {
            // every code's string of pixels, alternately lighter and darker; strings of a single pixel red
            return Pixels(w, h, IntArray(n) { i ->
                val c = palette[out[i] % k]
                val single = (i == 0 || owner[i - 1] != owner[i]) && (i == n - 1 || owner[i + 1] != owner[i])
                if (single) CodecViews.mix(c, 0xFFFF3040.toInt(), 0.7) else CodecViews.shade(c, if (owner[i] % 2 == 0) 1.0 else 0.6)
            })
        }
        return Pixels(w, h, IntArray(n) { i -> if (i < pos) palette[out[i] % k] else 0xFF000000.toInt() })
    }

    // ---- deflate (LZ77) ----

    /** LZ77 tokens: for a literal [len] 0 and [value] the byte, for a match [len] 3..258 and [value] the distance back. */
    private class Tokens(val len: IntArray, val value: IntArray, val count: Int)

    private fun lzEncode(data: ByteArray): Tokens {
        val n = data.size
        val hashSize = 1 shl 15
        val head = IntArray(hashSize) { -1 }
        val prev = IntArray(n)
        val lens = IntArray(n); val values = IntArray(n)
        var count = 0
        fun hash(i: Int) = (((data[i].toInt() and 0xFF) shl 10) xor ((data[i + 1].toInt() and 0xFF) shl 5) xor (data[i + 2].toInt() and 0xFF)) and (hashSize - 1)
        fun insert(i: Int) { if (i + 2 < n) { val hh = hash(i); prev[i] = head[hh]; head[hh] = i } }
        var i = 0
        while (i < n) {
            var bestLen = 0; var bestDist = 0
            if (i + 2 < n) {
                var cand = head[hash(i)]
                var depth = 0
                val maxLen = min(258, n - i)
                while (cand >= 0 && i - cand <= 32768 && depth < 16) {
                    var l = 0
                    while (l < maxLen && data[cand + l] == data[i + l]) l++
                    if (l > bestLen) { bestLen = l; bestDist = i - cand; if (l == maxLen) break }
                    cand = prev[cand]; depth++
                }
            }
            if (bestLen >= 3) {
                lens[count] = bestLen; values[count] = bestDist; count++
                for (j in i until i + bestLen) insert(j)
                i += bestLen
            } else {
                lens[count] = 0; values[count] = data[i].toInt() and 0xFF; count++
                insert(i)
                i++
            }
        }
        return Tokens(lens, values, count)
    }

    /** Literals turned into other bytes, lengths and distances changed – so wrong data is copied and the rest shifts. */
    private fun lzCorrupt(t: Tokens, e: Double, random: Random, rate: Double) {
        val pos = IntArray(t.count)
        var p = 0
        for (k in 0 until t.count) { pos[k] = p; p += if (t.len[k] == 0) 1 else t.len[k] }
        repeat(Codec.errorCount(e, t.count * rate)) {
            val k = random.nextInt(t.count)
            if (t.len[k] == 0) t.value[k] = random.nextInt(256)
            else if (random.nextBoolean()) t.len[k] = 3 + random.nextInt(256)
            else t.value[k] = 1 + random.nextInt(max(1, min(32768, pos[k])))
        }
    }

    private fun lzDecode(t: Tokens, n: Int): ByteArray {
        val out = ByteArray(n)
        var pos = 0
        for (k in 0 until t.count) {
            if (pos >= n) break
            if (t.len[k] == 0) { out[pos++] = t.value[k].toByte(); continue }
            val d = min(t.value[k], pos)
            for (j in 0 until t.len[k]) {
                if (pos >= n) break
                out[pos] = if (d == 0) 0 else out[pos - d]
                pos++
            }
        }
        return out
    }

    /** The channels at [quality]'s bit depth (2 to 8 bits); the lossless codecs lose only this. */
    private fun levels(img: Pixels, quality: Int): Pixels {
        val bits = 2 + (6 * quality + 50) / 100
        if (bits >= 8) return img
        val steps = (1 shl bits) - 1
        fun q(v: Int) = ((v * steps + 127) / 255) * 255 / steps
        return Pixels(img.width, img.height, IntArray(img.data.size) { val c = img.data[it]; argb(255, q(red(c)), q(green(c)), q(blue(c))) })
    }

    private fun rgbBytes(img: Pixels) = ByteArray(img.data.size * 3).also { b ->
        for (i in img.data.indices) { val c = img.data[i]; b[i * 3] = red(c).toByte(); b[i * 3 + 1] = green(c).toByte(); b[i * 3 + 2] = blue(c).toByte() }
    }

    private fun fromRgb(b: ByteArray, w: Int, h: Int, offset: (Int) -> Int = { it * 3 }) = Pixels(w, h, IntArray(w * h) { i ->
        val o = offset(i)
        argb(255, b[o].toInt() and 0xFF, b[o + 1].toInt() and 0xFF, b[o + 2].toInt() and 0xFF)
    })

    /** For every byte: the token it belongs to. */
    private fun owners(t: Tokens, n: Int): IntArray {
        val owner = IntArray(n)
        var p = 0
        for (k in 0 until t.count) {
            val len = if (t.len[k] == 0) 1 else t.len[k]
            for (j in p until min(n, p + len)) owner[j] = k
            p += len
        }
        return owner
    }

    /** The token at [byte]'s place drawn (see [CodecViews.lzColor]) over [picture]. */
    private fun lzPixel(t: Tokens, owner: IntArray, byte: Int, picture: Int): Int {
        val k = owner[byte]
        val start = byte == 0 || owner[byte - 1] != k
        return CodecViews.lzColor(t.len[k] == 0, t.value[k], start, picture)
    }

    fun zip(img: Pixels, quality: Int, e: Double, random: Random, show: Boolean = false): Pixels {
        val data = rgbBytes(levels(img, quality))
        val tokens = lzEncode(data)
        if (show) {
            val owner = owners(tokens, data.size)
            return Pixels(img.width, img.height, IntArray(img.data.size) { i -> lzPixel(tokens, owner, i * 3, img.data[i]) })
        }
        lzCorrupt(tokens, e, random, 0.004)
        return fromRgb(lzDecode(tokens, data.size), img.width, img.height)
    }

    // ---- PNG ----

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a); val pb = abs(p - b); val pc = abs(p - c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }

    /** What filter [type] predicts for byte [x] of a row from its left ([a]), upper ([b]) and upper-left ([c]) neighbours. */
    private fun predictor(type: Int, a: Int, b: Int, c: Int) = when (type) {
        1 -> a
        2 -> b
        3 -> (a + b) / 2
        4 -> paeth(a, b, c)
        else -> 0
    }

    private val filterColors = intArrayOf(0xFF404040.toInt(), 0xFFFF9628.toInt(), 0xFF4682FF.toInt(), 0xFF50DC5A.toInt(), 0xFFE646C8.toInt())

    fun png(img: Pixels, quality: Int, e: Double, random: Random, show: Boolean = false): Pixels {
        val w = img.width; val h = img.height
        val raw = rgbBytes(levels(img, quality))
        val row = w * 3
        val stream = ByteArray(h * (row + 1))
        val trial = ByteArray(row)
        for (y in 0 until h) {
            // the filter that leaves the smallest numbers, as libpng picks it
            var bestType = 0; var bestSum = Long.MAX_VALUE
            for (type in 0..4) {
                var sum = 0L
                for (x in 0 until row) {
                    val a = if (x >= 3) raw[y * row + x - 3].toInt() and 0xFF else 0
                    val b = if (y > 0) raw[(y - 1) * row + x].toInt() and 0xFF else 0
                    val c = if (x >= 3 && y > 0) raw[(y - 1) * row + x - 3].toInt() and 0xFF else 0
                    val f = ((raw[y * row + x].toInt() and 0xFF) - predictor(type, a, b, c)) and 0xFF
                    trial[x] = f.toByte()
                    sum += if (f < 128) f else 256 - f
                }
                if (sum < bestSum) {
                    bestSum = sum; bestType = type
                    System.arraycopy(trial, 0, stream, y * (row + 1) + 1, row)
                }
            }
            stream[y * (row + 1)] = bestType.toByte()
        }
        val tokens = lzEncode(stream)
        if (show) {
            // the tokens over the filtered rows; on the left each row's filter: grey none, orange left, blue up, green average, pink Paeth
            val owner = owners(tokens, stream.size)
            val strip = max(2, w / 40)
            return Pixels(w, h, IntArray(w * h) { i ->
                val x = i % w; val y = i / w
                if (x < strip) filterColors[stream[y * (row + 1)].toInt()]
                else lzPixel(tokens, owner, y * (row + 1) + 1 + x * 3, img.data[i])
            })
        }
        // fewer: one misplaced byte puts the row filters out of step, and everything after it falls apart
        lzCorrupt(tokens, e, random, 0.0004)
        val s = lzDecode(tokens, stream.size)
        val out = ByteArray(h * row)
        for (y in 0 until h) {
            val type = (s[y * (row + 1)].toInt() and 0xFF) % 5
            for (x in 0 until row) {
                val a = if (x >= 3) out[y * row + x - 3].toInt() and 0xFF else 0
                val b = if (y > 0) out[(y - 1) * row + x].toInt() and 0xFF else 0
                val c = if (x >= 3 && y > 0) out[(y - 1) * row + x - 3].toInt() and 0xFF else 0
                out[y * row + x] = ((s[y * (row + 1) + 1 + x].toInt() and 0xFF) + predictor(type, a, b, c)).toByte()
            }
        }
        return fromRgb(out, w, h)
    }

    // ---- RLE ----

    fun rle(img: Pixels, quality: Int, e: Double, random: Random, show: Boolean = false): Pixels {
        val n = img.data.size
        // lossy at low quality: a pixel joins the run while it stays this close to the run's color
        val tolerance = ((100 - quality) / 100.0).pow(2) * 100
        val counts = IntArray(n); val colors = IntArray(n)
        var runs = 0
        var i = 0
        while (i < n) {
            val c = img.data[i] or 0xFF000000.toInt()
            var len = 1
            while (len < 128 && i + len < n) {
                val d = img.data[i + len]
                if (max(abs(red(d) - red(c)), max(abs(green(d) - green(c)), abs(blue(d) - blue(c)))) > tolerance) break
                len++
            }
            counts[runs] = len; colors[runs] = c; runs++
            i += len
        }
        if (show) {
            // the runs in their color, alternately lighter and darker; runs of a single pixel red
            val out = IntArray(n)
            var p = 0
            for (k in 0 until runs) {
                val c = if (counts[k] == 1) CodecViews.mix(colors[k], 0xFFFF3040.toInt(), 0.7) else CodecViews.shade(colors[k], if (k % 2 == 0) 1.0 else 0.6)
                for (j in p until p + counts[k]) out[j] = c
                p += counts[k]
            }
            return Pixels(img.width, img.height, out)
        }
        repeat(Codec.errorCount(e, runs * 0.05)) {
            val k = random.nextInt(runs)
            if (random.nextDouble() < 0.6) counts[k] = 1 + random.nextInt(128)
            else {
                val shift = 8 * random.nextInt(3)
                colors[k] = (colors[k] and (0xFF shl shift).inv()) or (random.nextInt(256) shl shift)
            }
        }
        val out = IntArray(n) { 0xFF000000.toInt() }
        var pos = 0
        for (k in 0 until runs) {
            val end = min(n, pos + counts[k])
            for (j in pos until end) out[j] = colors[k]
            pos = end
            if (pos >= n) break
        }
        return Pixels(img.width, img.height, out)
    }
}
