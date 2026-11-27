package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Pixels
import com.spielgrund.glitchr.image.alpha
import com.spielgrund.glitchr.image.parallelRows
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Pixelsort and Pixelstretch in 2.5D: the picture's depth is estimated (as for Depth blur) and only
 * pixels in a zone between a far and a near plane (or outside it) take part. Along a direction,
 * their runs are sorted – by the depth itself, so the picture is sorted from front to back, or by a
 * value such as brightness or hue – or stretched, over the following pixels or pushing them ahead.
 * With big pixels every block takes the depth at its middle.
 */
object DepthSort : Effect("depthsort", "Depthsort", "Pixelsort and Pixelstretch by the estimated depth: only in a zone between two depth planes, sorted from front to back or by a value, or stretched") {
    private val zones = listOf("Inside the zone", "Outside the zone", "Everywhere")
    private val variants = listOf("Sort", "Stretch over", "Stretch and push")
    private val sortKeys = listOf("Depth: near to far", "Depth: far to near") + thresholdModes

    override val params = listOf(
        Param.Heading("zoneHeading", "Depth zone"),
        Param.Choice("zone", "Where", zones, 0, "Inside: only what lies between the two planes of the estimated depth · Outside: only what lies in front of or behind them · Everywhere: the whole picture (for sorting by depth)"),
        Param.Slider("zoneFar", "Far plane", 0, 100, 0, " %", "Where the zone starts in depth: 0 % the farthest, 100 % the nearest").shownWhen("zone", 0, 1),
        Param.Slider("zoneNear", "Near plane", 0, 100, 45, " %", "Where the zone ends towards the front").shownWhen("zone", 0, 1),
        Param.Heading("sortHeading", "Sorting"),
        Param.Choice("variant", "Variant", variants, 0, "Sort: the runs are sorted · Stretch over: each run is pulled long over the following pixels · Stretch and push: the following pixels are pushed ahead"),
        Param.Slider("angle", "Direction", 0, 35900, 9000, "°", "0° to the right, 90° down, 180° to the left, 270° up", decimals = 2),
        Param.Choice("key", "Sort by", sortKeys, 0, "Depth: along the direction the near pixels first (or the far ones) – the picture sorted from front to back").shownWhen("variant", 0),
        Param.Choice("thresholdMode", "Threshold by", thresholdModes, THRESHOLD_LUMA, THRESHOLD_TIP),
        Param.Slider("lower", "Lower threshold", 0, 255, 0, tip = "Within the zone, pixels with a smaller value stay out"),
        Param.Slider("upper", "Upper threshold", 0, 255, 255, tip = "Within the zone, pixels with a larger value stay out"),
        Param.Toggle("invert", "Invert range", false, "The pixels outside the thresholds take part"),
        Param.Slider("maxLength", "Max. length", 0, 3000, 0, " px", "How long a sorted run gets at most; 0 = unlimited", canvasMax = true).shownWhen("variant", 0),
        Param.Slider("length", "Length", 1, 3000, 60, " px", "Every run gets this many pixels longer", canvasMax = true).shownWhen("variant", 1, 2),
        Param.Slider("maxRun", "Max. run", 0, 3000, 1, " px", "How many pixels are stretched together at most; 1 = every pixel on its own, 0 = unlimited", canvasMax = true).shownWhen("variant", 1, 2),
        Param.Slider("jitter", "Length variation", 0, 100, 0, " %", "Shortens the runs randomly"),
        Param.Choice("block", "Block size", blockOptions, tip = "Big pixels: the runs are built from n×n blocks"),
    ) + Depth.params

    override fun apply(src: Pixels, v: Values, seed: Long): Pixels {
        val depthFull = Depth.estimate(src, v)
        if (v.bool("depthShow")) return Depth.show(src, depthFull)
        val zone = v["zone"]
        val far = min(v["zoneFar"], v["zoneNear"]) / 100f
        val near = max(v["zoneFar"], v["zoneNear"]) / 100f
        val mode = v["thresholdMode"]
        val lower = v["lower"]
        val upper = v["upper"]
        val invert = v.bool("invert")
        val variant = v["variant"]
        val key = v["key"]
        val jitter = v["jitter"] / 100f
        val angle = v["angle"] / 100.0
        val a = Math.toRadians(angle)

        return withBlocks(src, v["block"], seed, horizontalBands = abs(cos(a)) >= abs(sin(a))) { img, n ->
            val depth = reduce(depthFull, src.width, src.height, n)
            val out = Pixels(img.width, img.height)
            val changed = BooleanArray(img.data.size)
            val lines = PixelSort.Lines(img.width, img.height, angle)
            parallelRows(lines.count) { k ->
                val indices = lines.indices(k)
                if (indices.isEmpty()) return@parallelRows
                val line = IntArray(indices.size) { img.data[indices[it]] }
                val lineDepth = FloatArray(indices.size) { depth[indices[it]] }
                // fully transparent pixels (outside the picture) never take part
                val selected = BooleanArray(line.size) { j ->
                    alpha(line[j]) != 0 && thresholdSelects(line[j], mode, lower, upper, invert) &&
                        (zone == 2 || (lineDepth[j] in far..near) == (zone == 0))
                }
                val random = Random(seed + k * 7919L)
                val result = line.copyOf()
                val moved = BooleanArray(line.size)
                if (variant == 0) {
                    val maxLength = if (v["maxLength"] == 0) Int.MAX_VALUE else max(1, v["maxLength"] / n)
                    sortLine(line, lineDepth, selected, result, moved, key, maxLength, jitter, random)
                } else {
                    val length = max(1, v["length"] / n)
                    val maxRun = if (v["maxRun"] == 0) Int.MAX_VALUE else max(1, v["maxRun"] / n)
                    fun extra() = max(0, (length * (1f - random.nextFloat() * jitter)).toInt())
                    if (variant == 2) pushLine(line, selected, result, moved, maxRun, ::extra)
                    else coverLine(line, selected, result, moved, maxRun, ::extra)
                }
                for (i in indices.indices) {
                    out.data[indices[i]] = result[i]
                    changed[indices[i]] = moved[i]
                }
            }
            Changed(out, changed)
        }
    }

    /** The [depth] of a [w]×[h] picture taken down to its n×n blocks: the depth at each block's middle. */
    private fun reduce(depth: FloatArray, w: Int, h: Int, n: Int): FloatArray {
        if (n == 1) return depth
        val cw = (w + n - 1) / n
        val ch = (h + n - 1) / n
        return FloatArray(cw * ch) { k ->
            depth[min(h - 1, k / cw * n + n / 2) * w + min(w - 1, k % cw * n + n / 2)]
        }
    }

    /** The end of the run of selected pixels starting at [from], at most [maxRun] long. */
    private fun runEnd(selected: BooleanArray, from: Int, maxRun: Int): Int {
        var end = from
        while (end < selected.size && end - from < maxRun && selected[end]) end++
        return end
    }

    /** Sorts every run by its key: the depth (near or far first) or a threshold value. */
    private fun sortLine(
        line: IntArray, depth: FloatArray, selected: BooleanArray, out: IntArray, moved: BooleanArray,
        key: Int, maxLength: Int, jitter: Float, random: Random,
    ) {
        var i = 0
        while (i < line.size) {
            if (!selected[i]) { i++; continue }
            val limit = if (maxLength == Int.MAX_VALUE) maxLength
            else max(1, (maxLength * (1f - random.nextFloat() * jitter)).toInt())
            val end = runEnd(selected, i, limit)
            if (end - i > 1) {
                val packed = LongArray(end - i) { k ->
                    val j = i + k
                    val sortKey = when (key) {
                        0 -> 1_000_000 - (depth[j] * 1_000_000).toLong()
                        1 -> (depth[j] * 1_000_000).toLong()
                        else -> thresholdValue(line[j], key - 2).toLong()
                    }
                    (sortKey shl 32) or k.toLong()
                }
                packed.sort()
                for (k in packed.indices) out[i + k] = line[i + (packed[k] and 0xFFFFFFFFL).toInt()]
                moved.fill(true, i, end)
            }
            i = end
        }
    }

    /** Pixel [j] of the run line[from until to] spread over [total] pixels. */
    private fun stretched(line: IntArray, from: Int, to: Int, total: Int, j: Int) =
        line[from + (j.toLong() * (to - from) / total).toInt()]

    /** Each run is stretched over the pixels after it; covered pixels start no run. */
    private inline fun coverLine(line: IntArray, selected: BooleanArray, out: IntArray, moved: BooleanArray, maxRun: Int, extra: () -> Int) {
        var i = 0
        while (i < line.size) {
            if (!selected[i]) { i++; continue }
            val end = runEnd(selected, i, maxRun)
            val total = end - i + extra()
            val stop = min(line.size, i + total)
            for (j in 0 until stop - i) out[i + j] = stretched(line, i, end, total, j)
            moved.fill(true, i, stop)
            i = max(stop, end)
        }
    }

    /** Each run is stretched and pushes everything after it along. */
    private inline fun pushLine(line: IntArray, selected: BooleanArray, out: IntArray, moved: BooleanArray, maxRun: Int, extra: () -> Int) {
        var i = 0
        var pos = 0
        while (i < line.size && pos < out.size) {
            if (!selected[i]) {
                out[pos] = line[i]
                moved[pos] = pos != i
                i++; pos++
                continue
            }
            val end = runEnd(selected, i, maxRun)
            val total = end - i + extra()
            for (j in 0 until total) {
                if (pos >= out.size) break
                out[pos] = stretched(line, i, end, total, j)
                moved[pos] = true
                pos++
            }
            i = end
        }
    }
}
