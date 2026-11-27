package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Edge
import com.spielgrund.glitchr.image.Noise
import com.spielgrund.glitchr.image.Pixels
import com.spielgrund.glitchr.image.argb
import com.spielgrund.glitchr.image.lerpArgb
import com.spielgrund.glitchr.image.parallelRows
import com.spielgrund.glitchr.image.sampleBilinear
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * [ErosionFast] that starts at one side of the picture and flows across it: the landscape is
 * tilted away from that side, and a flow front moves over the picture with the progress. The
 * rivers run ahead of the front, which is ragged and wet at its edge. Behind it the colors are
 * dragged downstream, and with "Carry" the colors from the start are carried all the way along.
 * Animating the progress lets the picture run down.
 */
object ErosionFlow : Effect("erosionflow", "Erosion Flow", "Erosion that starts at one side and flows across the whole picture: animate the progress to let it run down") {
    private val riverModes = listOf("Off", "Dark", "Bright", "Color")

    override val params = listOf(
        Param.Choice("source", "Starts at", listOf("Top", "Bottom", "Left", "Right", "Angle"), 0, "The side the flow starts at; it runs over to the opposite side"),
        Param.Slider("angle", "Flow direction", 0, 35900, 9000, "°", "0° = to the right, 90° = downwards", decimals = 2).shownWhen("source", 4),
        Param.Slider("progress", "Progress", 0, 1000, 600, " %", "How far the flow has come: 0 % untouched, 100 % across the whole picture – animate it to let the picture run", decimals = 1),
        Param.Slider("lead", "River lead", 0, 1000, 120, " px", "How far the rivers run ahead of the front"),
        Param.Slider("ragged", "Ragged front", 0, 300, 40, " px", "Makes the front uneven"),
        Param.Slider("soft", "Front softness", 1, 300, 30, " px", "How gradually the flow sets in behind the front"),
        Param.Slider("wetEdge", "Wet edge", 0, 100, 35, " %", "Darkens a wet seam just behind the front"),
        Param.Slider("carry", "Carry", 0, 100, 35, " %", "How far the colors are carried from upstream: at 100 % the colors of the start flow all the way down"),
        Param.Slider("streak", "Streak length", 0, 500, 100, " px", "How far the colors are dragged downstream on top of that; large rivers drag furthest"),
        Param.Heading("landscape", "Landscape"),
        Param.Slider("relief", "Relief", 0, 100, 25, " %", "How strongly the picture brightness deflects the water"),
        Param.Slider("generations", "Generations", 1, 50, 13, "", "How often the rivers dig in; more gives deeper valleys"),
        Param.Slider("strength", "Strength", 0, 100, 100, " %", "How deep the rivers dig in per generation"),
        Param.Slider("terrain", "Smooth terrain", 0, 30, 7, " px", "Smooths the picture height first: larger, calmer river systems"),
        Param.Slider("density", "River density", 0, 100, 80, " %", "From how much water a river becomes visible: more also shows the fine streams"),
        Param.Slider("detail", "Detail", 128, 1024, 512, " px", "Resolution the river network is computed at (longer side of the picture); higher is finer but slower"),
        Param.Heading("look", "Look"),
        Param.Slider("light", "Relief light", 0, 100, 0, " %", "Lights the eroded landscape from the side"),
        Param.Slider("lightAngle", "Light direction", 0, 35900, 22500, "°", "225° = light from the top left", decimals = 2),
        Param.Choice("rivers", "Rivers", riverModes, 0, "Draw the rivers themselves"),
        Param.Color("riverColor", "River color", 0x2A6FDB, "For “Color”"),
        Param.Slider("riverStrength", "River opacity", 0, 100, 50, " %"),
    )

    override fun apply(src: Pixels, v: Values, seed: Long): Pixels {
        val w = src.width
        val h = src.height
        val dir = when (v["source"]) {
            0 -> 90.0
            1 -> 270.0
            2 -> 0.0
            3 -> 180.0
            else -> v["angle"] / 100.0
        }
        val net = ErosionFast.network(
            src, 2, dir, v["relief"], v["generations"], v["strength"], v["terrain"],
            v["density"], v["lightAngle"] / 100.0, v["detail"], null, seed,
        )
        // distance along the flow from the side it starts at
        val ux = cos(Math.toRadians(dir))
        val uy = sin(Math.toRadians(dir))
        val corners = listOf(0.0 to 0.0, w.toDouble() to 0.0, 0.0 to h.toDouble(), w.toDouble() to h.toDouble()).map { (x, y) -> x * ux + y * uy }
        val start = corners.min()
        val extent = corners.max() - start
        val lead = v["lead"].toDouble()
        val ragged = v["ragged"].toDouble()
        val soft = v["soft"].toDouble()
        // the front comes in from before the start and has passed every river tip at 100 %
        val front = v["progress"] / 1000.0 * (extent + lead + ragged + soft) - lead - ragged
        val noise = Noise(seed xor 0x7F0E)
        val cell = max(8.0, max(w, h) / 9.0)

        val wetEdge = v["wetEdge"] / 100.0
        val carry = v["carry"] / 100.0
        val streak = v["streak"].toDouble()
        val maxLen = 2.0 * max(w, h)
        val light = v["light"] / 100.0
        val rivers = v["rivers"]
        val riverStrength = v["riverStrength"] / 100.0
        val riverColor = v["riverColor"]
        val out = Pixels(w, h)
        parallelRows(h) { y ->
            for (x in 0 until w) {
                val cx = x + 0.5
                val cy = y + 0.5
                val rv = net.river(cx, cy)
                val along = cx * ux + cy * uy - start
                // how far behind the front this pixel lies: rivers are reached first
                val behind = front + lead * rv + ragged * 2 * noise.fbm(cx / cell, cy / cell, 3) - along
                if (behind <= 0) { out.data[y * w + x] = src.data[y * w + x]; continue }
                val t = (behind / soft).coerceAtMost(1.0).let { it * it * (3 - 2 * it) }

                // colors pulled downstream; carried further the longer the way from the start
                val len = (t * (streak * (0.15 + 0.85 * rv) + carry * along)).coerceAtMost(maxLen)
                val taps = if (len < 1) 1 else (len / 4).toInt().coerceIn(8, 64)
                var r = 0.0
                var g = 0.0
                var b = 0.0
                var a = 0.0
                var weights = 0.0
                var px = cx
                var py = cy
                for (i in 0 until taps) {
                    val c = sampleBilinear(src, px, py, Edge.CLAMP)
                    val weight = 1.0 - 0.7 * i / taps
                    val ca = (c ushr 24) / 255.0 * weight
                    r += (c shr 16 and 0xFF) * ca
                    g += (c shr 8 and 0xFF) * ca
                    b += (c and 0xFF) * ca
                    a += ca
                    weights += weight
                    if (taps > 1) {
                        val dx = net.dirX(px, py)
                        val dy = net.dirY(px, py)
                        px -= dx * len / taps
                        py -= dy * len / taps
                    }
                }
                if (a > 1e-9) { r /= a; g /= a; b /= a }
                val alpha = a / weights
                // relief light, and the wet seam behind the front
                val seam = wetEdge * 0.6 * t * exp(-behind / (soft * 1.5 + 4))
                val lit = (1 + light * t * net.shade(cx, cy)) * (1 - seam)
                r *= lit; g *= lit; b *= lit
                val m = rv * riverStrength * t
                if (rivers != 0 && m > 0) {
                    val (tr, tg, tb) = when (rivers) {
                        1 -> Triple(r * 0.25, g * 0.25, b * 0.25)
                        2 -> Triple(r + (255 - r) * 0.75, g + (255 - g) * 0.75, b + (255 - b) * 0.75)
                        else -> Triple((riverColor shr 16 and 0xFF).toDouble(), (riverColor shr 8 and 0xFF).toDouble(), (riverColor and 0xFF).toDouble())
                    }
                    r += (tr - r) * m; g += (tg - g) * m; b += (tb - b) * m
                }
                val flowed = argb(
                    (alpha * 255).roundToInt().coerceIn(0, 255),
                    r.roundToInt().coerceIn(0, 255),
                    g.roundToInt().coerceIn(0, 255),
                    b.roundToInt().coerceIn(0, 255),
                )
                out.data[y * w + x] = lerpArgb(src.data[y * w + x], flowed, min(1.0, t * 1.5).toFloat())
            }
        }
        return out
    }
}
