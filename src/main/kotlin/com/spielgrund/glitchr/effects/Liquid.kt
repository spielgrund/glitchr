package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Edge
import com.spielgrund.glitchr.image.Noise
import com.spielgrund.glitchr.image.Pixels
import com.spielgrund.glitchr.image.parallelRows
import com.spielgrund.glitchr.image.sampleBilinear
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Liquid: the layer's opaque area becomes a vessel, filled with a liquid up to a level – water, mana,
 * health, acid, lava, poison or an own color. Darker the deeper, swirling inside, glowing if it is
 * magic; its surface waves and sloshes, curls up at the walls (the meniscus) and catches a bright line
 * of light; bubbles rise, wobbling, and burst at the surface. The vessel's walls are shaded like glass;
 * above the liquid the vessel shows the picture, darkened glass or nothing. Animate the time and the level.
 */
object Liquid : Effect("liquid", "Liquid", "Fills the opaque area like a vessel with water, mana, health, acid … – a level, a waving surface, rising bubbles, glow and glass – animate the time and the level") {
    /** Surface, deep, highlight; glow; swirl; clarity. */
    private class Kind(val name: String, val surface: Int, val deep: Int, val light: Int, val glow: Int, val swirl: Int, val clarity: Int)
    private val kinds = listOf(
        Kind("Water", 0x6FC8F0, 0x0A3F7A, 0xE8FBFF, 0, 25, 55),
        Kind("Mana", 0x5A7CFF, 0x14086A, 0xCFE0FF, 60, 80, 15),
        Kind("Health", 0xFF3B4A, 0x50000E, 0xFFC2C2, 35, 45, 10),
        Kind("Acid", 0xA8FF2E, 0x1E5A00, 0xF2FFC0, 55, 50, 25),
        Kind("Lava", 0xFFA21E, 0x7A0E00, 0xFFF0A0, 90, 70, 0),
        Kind("Poison", 0xB45AFF, 0x2E0656, 0xEACBFF, 40, 60, 15),
        Kind("Custom", 0, 0, 0, 0, 0, 0),
    )
    private val CUSTOM = kinds.size - 1
    private val empties = listOf("The picture", "Glass", "Transparent")

    override val params = listOf(
        Param.Slider("level", "Fill level", 0, 10000, 6000, " %", "How full the vessel is – from its lowest to its highest point; animate it", decimals = 2),
        Param.Slider("time", "Time", 0, 1000000, 0, " s", "Animate it: the surface waves, the bubbles rise, the liquid swirls", decimals = 3),
        Param.Choice("kind", "Liquid", kinds.map { it.name }, 0),
        Param.Color("surfaceColor", "Color", 0x6FC8F0, "Near the surface").shownWhen("kind", CUSTOM),
        Param.Color("deepColor", "Deep color", 0x0A3F7A, "At the bottom").shownWhen("kind", CUSTOM),
        Param.Color("lightColor", "Light color", 0xE8FBFF, "The surface's bright line and the bubbles' shine").shownWhen("kind", CUSTOM),
        Param.Heading("surfaceHeading", "Surface"),
        Param.Slider("waves", "Waves", 0, 300, 60, " %", "How much the surface waves"),
        Param.Slider("waveSize", "Wave size", 10, 400, 100, " %", "Long slow swells or short ripples"),
        Param.Slider("slosh", "Slosh", -4500, 4500, 0, "°", "Tilts the surface, as if the vessel were swung – animate it", decimals = 2),
        Param.Slider("meniscus", "Meniscus", 0, 300, 100, " %", "The surface curls up at the walls"),
        Param.Slider("shine", "Surface shine", 0, 200, 100, " %", "The bright line along the surface and the light just below it"),
        Param.Slider("foam", "Foam", 0, 100, 0, " %", "A frothy band on the surface"),
        Param.Heading("insideHeading", "Inside"),
        Param.Slider("depth", "Depth shading", 0, 200, 100, " %", "How much darker it gets towards the bottom"),
        Param.Slider("swirl", "Swirl", 0, 200, 100, " %", "Clouds swirling slowly inside – the kind's own amount times this"),
        Param.Slider("glow", "Glow", 0, 300, 100, " %", "Magic liquids shine from within – the kind's own amount times this"),
        Param.Slider("clarity", "See-through", 0, 100, 100, " %", "How much of the picture shows through, wavering – the kind's own amount times this"),
        Param.Heading("bubblesHeading", "Bubbles"),
        Param.Slider("bubbles", "Bubbles", 0, 400, 60, tip = "How many bubbles rise at once"),
        Param.Slider("bubbleSize", "Bubble size", 20, 500, 100, " %"),
        Param.Slider("rise", "Rise speed", 0, 400, 100, " %"),
        Param.Slider("wobble", "Wobble", 0, 200, 60, " %", "How much they sway as they rise"),
        Param.Heading("glassHeading", "Vessel"),
        Param.Slider("walls", "Wall shading", 0, 200, 100, " %", "The liquid darkens towards the walls, the glass catches light at its rim"),
        Param.Slider("wallWidth", "Wall softness", 1, 200, 30, " px"),
        Param.Choice("empty", "Above the liquid", empties, 0, "What the vessel shows above the liquid: the picture as it is, darkened glass, or nothing"),
    )

    override fun apply(src: Pixels, v: Values, seed: Long): Pixels {
        val w = src.width
        val h = src.height
        val inside = BooleanArray(w * h) { (src.data[it] ushr 24) > 128 }
        // the vessel's top and bottom (and sides)
        var top = h; var bottom = -1; var left = w; var right = -1
        for (i in 0 until w * h) if (inside[i]) {
            val x = i % w; val y = i / w
            top = min(top, y); bottom = max(bottom, y); left = min(left, x); right = max(right, x)
        }
        if (bottom < 0) return src.copy()
        val kind = kinds[v["kind"].coerceIn(0, kinds.size - 1)]
        val custom = v["kind"] == CUSTOM
        val surfaceC = if (custom) v["surfaceColor"] else kind.surface
        val deepC = if (custom) v["deepColor"] else kind.deep
        val lightC = if (custom) v["lightColor"] else kind.light
        fun ch(c: Int, sh: Int) = (c shr sh and 0xFF).toDouble()
        val time = v["time"] / 1000.0
        val noise = Noise(seed)
        val level = bottom + 1 - (bottom + 1 - top) * v["level"] / 10000.0
        val height = (bottom + 1 - top).toDouble()
        val cx = (left + right) / 2.0
        val wavesK = v["waves"] / 100.0 * height * 0.025
        val waveLen = (right - left + 1) * 0.35 * v["waveSize"] / 100.0
        val tilt = kotlin.math.tan(Math.toRadians(v["slosh"] / 100.0))
        // the meniscus grows with the liquid: an empty vessel stays empty
        val meniscus = v["meniscus"] / 100.0 * height * 0.03 * ((bottom + 1 - level) / (height * 0.1)).coerceIn(0.0, 1.0)
        val shine = v["shine"] / 100.0
        val foam = v["foam"] / 100.0
        val depthK = v["depth"] / 100.0
        val swirl = kind.swirl / 100.0 * v["swirl"] / 100.0
        val glow = (if (custom) 0.3 else kind.glow / 100.0) * v["glow"] / 100.0
        val clarity = (if (custom) 0.3 else kind.clarity / 100.0) * v["clarity"] / 100.0
        val walls = v["walls"] / 100.0
        val wallWidth = v["wallWidth"].toDouble()
        val empty = v["empty"]
        val dist = RisingPixels.edgeDistance(inside, w, h)

        /** Where the surface is in column [x]: the level, waving and tilted. */
        fun surfaceAt(x: Double): Double {
            val k = 2 * PI / max(4.0, waveLen)
            val wave = sin(x * k - time * 1.7) * 0.6 + sin(x * k * 2.3 + time * 2.6 + 1.3) * 0.3 + noise.perlin(x / max(4.0, waveLen) * 1.5, time * 0.6) * 0.5
            return level + wave * wavesK + (x - cx) * tilt
        }
        val surface = DoubleArray(w) { if (v["level"] <= 0) Double.POSITIVE_INFINITY else surfaceAt(it + 0.5) }

        // the bubbles: rising from the bottom through the liquid, each its own way
        val count = v["bubbles"]
        val sizeK = v["bubbleSize"] / 100.0
        val rise = v["rise"] / 100.0
        val wobble = v["wobble"] / 100.0
        val s32 = seed.toInt() xor (seed ushr 32).toInt()
        fun rnd(a: Int, b: Int): Double {
            var hh = a * 374761393 + b * 668265263 + s32 * 1274126177
            hh = (hh xor (hh ushr 13)) * 1274126177
            hh = hh xor (hh ushr 16)
            return (hh and 0xFFFFFF) / 16777216.0
        }
        class Bubble(val x: Double, val y: Double, val r: Double, val pop: Double)
        val bubbles = ArrayList<Bubble>()
        val baseR = max(1.2, height * 0.012) * sizeK
        for (n in 0 until count) {
            val speed = height * (0.12 + rnd(n, 1) * 0.25) * rise
            val r = baseR * (0.4 + rnd(n, 2).pow(2) * 1.8)
            // a column inside the vessel
            var bx = left + rnd(n, 3) * (right - left + 1)
            val travel = height + r * 4
            val clock = (time * speed / travel + rnd(n, 4))
            val round = floor(clock).toInt()
            bx = left + rnd(n * 7 + round, 5) * (right - left + 1)
            val by = bottom + r * 2 - (clock - round) * travel
            val x = bx + sin(by / (height * 0.08 + 1) + rnd(n, 6) * 6.0) * wobble * r * 2.5
            val col = x.toInt().coerceIn(0, w - 1)
            val iy = by.toInt().coerceIn(0, h - 1)
            if (!inside[iy * w + col]) continue
            val surf = surface[col]
            if (by < surf - r) continue
            // near the surface it swells a little and bursts
            val pop = ((surf + r * 2.5 - by) / (r * 2.5)).coerceIn(0.0, 1.0)
            bubbles.add(Bubble(x, by, r * (1 + pop * 0.4), pop))
        }

        val out = Pixels(w, h)
        val light = DoubleArray(3) { ch(lightC, 16 - 8 * it) }
        parallelRows(h) { y ->
            for (x in 0 until w) {
                val i = y * w + x
                val c0 = src.data[i]
                if (!inside[i]) { out.data[i] = c0; continue }
                val d = dist[i].toDouble()
                // the meniscus: near the walls the surface curls up
                val surf = surface[x] - meniscus * exp(-d / max(1.0, meniscus * 1.5))
                val below = y + 0.5 - surf
                var r: Double; var g: Double; var b: Double
                if (below < 0) {
                    // above the liquid: the picture, darkened glass or nothing
                    when (empty) {
                        2 -> { out.data[i] = 0; continue }
                        1 -> { r = ch(c0, 16) * 0.35 + 20; g = ch(c0, 8) * 0.35 + 24; b = ch(c0, 0) * 0.35 + 30 }
                        else -> { r = ch(c0, 16); g = ch(c0, 8); b = ch(c0, 0) }
                    }
                    // a faint film above the surface
                    val film = exp(below / 2.5) * shine * 0.25
                    r += (light[0] - r) * film; g += (light[1] - g) * film; b += (light[2] - b) * film
                } else {
                    // deeper is darker
                    val t = (below / max(1.0, bottom + 1 - surf)).coerceIn(0.0, 1.0)
                    val k = (t * depthK).coerceIn(0.0, 1.0)
                    r = ch(surfaceC, 16) * (1 - k) + ch(deepC, 16) * k
                    g = ch(surfaceC, 8) * (1 - k) + ch(deepC, 8) * k
                    b = ch(surfaceC, 0) * (1 - k) + ch(deepC, 0) * k
                    // swirling clouds inside
                    if (swirl > 0) {
                        val n1 = noise.fbm(x / (height * 0.25) + time * 0.08, y / (height * 0.25) - time * 0.05, 3)
                        val sw = (n1 - 0.5) * 2 * swirl
                        r *= 1 + sw * 0.45; g *= 1 + sw * 0.45; b *= 1 + sw * 0.45
                    }
                    // the picture showing through, wavering
                    if (clarity > 0) {
                        val ox = noise.perlin(x * 0.04 + time * 0.5, y * 0.04) * 3
                        val oy = noise.perlin(x * 0.04 - 9.0, y * 0.04 + time * 0.5) * 3
                        val behind = sampleBilinear(src, x + 0.5 + ox, y + 0.5 + oy, Edge.CLAMP)
                        val see = clarity * (1 - t * 0.6)
                        r = r * (1 - see) + ch(behind, 16) * see * (ch(surfaceC, 16) / 255.0 * 0.6 + 0.4)
                        g = g * (1 - see) + ch(behind, 8) * see * (ch(surfaceC, 8) / 255.0 * 0.6 + 0.4)
                        b = b * (1 - see) + ch(behind, 0) * see * (ch(surfaceC, 0) / 255.0 * 0.6 + 0.4)
                    }
                    // glowing from within, brightest in the middle
                    if (glow > 0) {
                        val core = (d / max(4.0, height * 0.25)).coerceAtMost(1.0)
                        val gl = glow * (0.35 + 0.65 * core) * 0.55
                        r += ch(surfaceC, 16) * gl; g += ch(surfaceC, 8) * gl; b += ch(surfaceC, 0) * gl
                    }
                    // the surface: a bright line and light just below; foam on top
                    val line = exp(-below * below / 1.6) * shine * 0.9 + exp(-below / max(2.0, height * 0.04)) * shine * 0.25
                    r += (light[0] - r) * line.coerceAtMost(1.0); g += (light[1] - g) * line.coerceAtMost(1.0); b += (light[2] - b) * line.coerceAtMost(1.0)
                    if (foam > 0) {
                        val band = max(2.0, height * 0.035) * foam
                        if (below < band) {
                            val f = (1 - below / band) * (0.55 + 0.45 * noise.perlin(x * 0.35 + time, y * 0.35))
                            r += (245 - r) * f; g += (248 - g) * f; b += (250 - b) * f
                        }
                    }
                }
                // the walls: darker towards the glass, the glass catching light at its rim
                if (walls > 0) {
                    val e = exp(-d / wallWidth)
                    val shade = 1 - walls * 0.45 * e
                    r *= shade; g *= shade; b *= shade
                    val rim = exp(-d / 1.5) * walls * 0.35
                    r += (255 - r) * rim; g += (255 - g) * rim; b += (255 - b) * rim
                }
                out.data[i] = (c0 and 0xFF000000.toInt()) or (r.roundToInt().coerceIn(0, 255) shl 16) or (g.roundToInt().coerceIn(0, 255) shl 8) or b.roundToInt().coerceIn(0, 255)
            }
        }

        // the bubbles over it: a dark-edged ring, lighter inside, a bright glint at the top left
        for (bb in bubbles) {
            val reach = (bb.r + 2).toInt()
            for (yy in max(0, (bb.y - reach).toInt())..min(h - 1, (bb.y + reach).toInt())) for (xx in max(0, (bb.x - reach).toInt())..min(w - 1, (bb.x + reach).toInt())) {
                val i = yy * w + xx
                if (!inside[i]) continue
                val ox = xx + 0.5 - bb.x; val oy = yy + 0.5 - bb.y
                val rr = hypot(ox, oy)
                if (rr > bb.r + 1) continue
                val cover = (bb.r + 0.5 - rr).coerceIn(0.0, 1.0)
                if (cover <= 0) continue
                val k = rr / bb.r
                val ring = exp(-((k - 0.88) / 0.12).pow(2))
                val glint = exp(-(hypot(ox + bb.r * 0.38, oy + bb.r * 0.38) / max(0.6, bb.r * 0.22)).pow(2))
                // bursting: the ring thins out as it pops
                val fade = (1 - bb.pop * bb.pop) * cover
                val c = out.data[i]
                fun mix(sh: Int, li: Double): Int {
                    var cc = ch(c, sh)
                    cc += (li - cc) * (0.14 + ring * 0.55) * fade
                    cc += (255 - cc) * glint * 0.85 * fade
                    return cc.roundToInt().coerceIn(0, 255)
                }
                out.data[i] = (c and 0xFF000000.toInt()) or (mix(16, light[0]) shl 16) or (mix(8, light[1]) shl 8) or mix(0, light[2])
            }
        }
        return out
    }
}
