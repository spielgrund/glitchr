package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Edge
import com.spielgrund.glitchr.image.Pixels
import com.spielgrund.glitchr.image.parallelRows
import com.spielgrund.glitchr.image.sampleBilinear
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Puppet: pins set in the picture, then moved – the picture follows them, bending smoothly between
 * them and staying as stiff as it can (it turns rather than squashes), like a puppet on pins. The
 * pins are placed in "Place pins"; in "Pose" dragging a pin moves it, and its offset sits in two
 * sliders that can be animated with keyframes like any other setting.
 *
 * The bend is a moving-least-squares warp: every point of the picture follows the pins near it the
 * most, by a turn (rigid) or a turn and a scale (similar) that fits them best. It is worked out
 * backwards – from the posed pins to the resting ones – on a coarse grid, and smoothed in between.
 */
object Puppet : Effect("puppet", "Puppet", "Set pins in the picture and move them – the picture bends with them like a puppet; every pin's move can be animated"), PosablePoints {
    /** How many pins have their own sliders. */
    const val MAX_PINS = 16

    override val params: List<Param> = listOf(
        Param.Choice("edit", "Dragging", listOf("Places the pins", "Poses the pins"), 0, "Places the pins: set them where they hold the picture (add them in the list, drag them in the picture) · Poses the pins: dragging a pin moves it and bends the picture – animate it with the pin's sliders"),
        Param.Points("pins", "Pins", "0.3000,0.5000;0.7000,0.5000", "Where the pins hold the picture – up to $MAX_PINS"),
        Param.Choice("style", "Bending", listOf("Stiff", "Stretchy"), 0, "Stiff: the picture only turns and bends, like rubber that keeps its size · Stretchy: it may also grow and shrink between the pins"),
        Param.Slider("falloff", "Locality", 50, 400, 100, " %", "How much each pin pulls only the picture near it: more = more local bends"),
        Param.Slider("amount", "Amount", 0, 300, 100, " %", "All the pins' moves at once – animate it to blend the pose in and out"),
        Param.Choice("edge", "Edge", listOf("Transparent", "Stretch edge", "Mirror"), 0, "What comes in from beyond the picture"),
        Param.Heading("poseHeading", "Pin moves"),
        Param.Choice("pin", "Pin", (1..MAX_PINS).map { "Pin $it" }, 0, "Which pin's move the sliders below show – keyframe them to animate it"),
    ) + (0 until MAX_PINS).flatMap { i ->
        listOf(
            Param.Slider("pin${i + 1}x", "Move X", -20000, 20000, 0, " %", "Pin ${i + 1} moved across, of the canvas width", decimals = 2).shownWhen("pin", i),
            Param.Slider("pin${i + 1}y", "Move Y", -20000, 20000, 0, " %", "Pin ${i + 1} moved down, of the canvas height", decimals = 2).shownWhen("pin", i),
        )
    }

    override val random = false

    override fun posing(values: Map<String, Int>) = values["edit"] == 1

    override fun offsetKeys(index: Int) = if (index in 0 until MAX_PINS) "pin${index + 1}x" to "pin${index + 1}y" else null

    override val pointsKey = "pins"

    override val pointChoiceKey = "pin"

    override fun apply(src: Pixels, v: Values, seed: Long): Pixels {
        val w = src.width
        val h = src.height
        val rest = PointList.parse(v.text("pins")).take(MAX_PINS)
        if (rest.isEmpty()) return src.copy()
        val amount = v["amount"] / 100.0
        // resting and posed pins, in pixels
        val qx = DoubleArray(rest.size) { rest[it].x * w }
        val qy = DoubleArray(rest.size) { rest[it].y * h }
        val px = DoubleArray(rest.size) { qx[it] + v["pin${it + 1}x"] / 10000.0 * w * amount }
        val py = DoubleArray(rest.size) { qy[it] + v["pin${it + 1}y"] / 10000.0 * h * amount }
        if (rest.indices.all { px[it] == qx[it] && py[it] == qy[it] }) return src.copy()
        val stiff = v["style"] == 0
        val alpha = v["falloff"] / 100.0
        val edge = when (v["edge"]) { 1 -> Edge.CLAMP; 2 -> Edge.MIRROR; else -> null }
        val n = rest.size

        /** Where output point ([x], [y]) comes from in the picture: the posed pins mapped back to the resting ones. */
        fun back(x: Double, y: Double, out: DoubleArray) {
            var sw = 0.0; var psx = 0.0; var psy = 0.0; var qsx = 0.0; var qsy = 0.0
            val wts = DoubleArray(n)
            for (i in 0 until n) {
                val d2 = (px[i] - x) * (px[i] - x) + (py[i] - y) * (py[i] - y)
                if (d2 < 1e-9) { out[0] = qx[i]; out[1] = qy[i]; return }
                val wt = 1 / d2.pow(alpha)
                wts[i] = wt; sw += wt
                psx += wt * px[i]; psy += wt * py[i]; qsx += wt * qx[i]; qsy += wt * qy[i]
            }
            psx /= sw; psy /= sw; qsx /= sw; qsy /= sw
            // the best turn (and scale): sum of q̂ · conj(p̂), as complex numbers
            var mr = 0.0; var mi = 0.0; var pp = 0.0
            for (i in 0 until n) {
                val ax = px[i] - psx; val ay = py[i] - psy
                val bx = qx[i] - qsx; val by = qy[i] - qsy
                mr += wts[i] * (bx * ax + by * ay)
                mi += wts[i] * (by * ax - bx * ay)
                pp += wts[i] * (ax * ax + ay * ay)
            }
            val vx = x - psx; val vy = y - psy
            if (stiff) {
                val m = sqrt(mr * mr + mi * mi)
                if (m < 1e-12) { out[0] = vx + qsx; out[1] = vy + qsy; return }
                mr /= m; mi /= m
            } else {
                if (pp < 1e-12) { out[0] = vx + qsx; out[1] = vy + qsy; return }
                mr /= pp; mi /= pp
            }
            out[0] = qsx + mr * vx - mi * vy
            out[1] = qsy + mi * vx + mr * vy
        }

        // worked out on a coarse grid, smoothed in between
        val step = max(2, min(w, h) / 120)
        val gw = w / step + 2
        val gh = h / step + 2
        val gx = DoubleArray(gw * gh)
        val gy = DoubleArray(gw * gh)
        parallelRows(gh) { j ->
            val o = DoubleArray(2)
            for (i in 0 until gw) {
                back(i * step.toDouble(), j * step.toDouble(), o)
                gx[j * gw + i] = o[0]; gy[j * gw + i] = o[1]
            }
        }
        val out = Pixels(w, h)
        parallelRows(h) { y ->
            val fy = (y + 0.5) / step
            val j0 = min(gh - 2, fy.toInt()); val ty = fy - j0
            for (x in 0 until w) {
                val fx = (x + 0.5) / step
                val i0 = min(gw - 2, fx.toInt()); val tx = fx - i0
                fun lerp(a: DoubleArray): Double {
                    val k = j0 * gw + i0
                    return (a[k] * (1 - tx) + a[k + 1] * tx) * (1 - ty) + (a[k + gw] * (1 - tx) + a[k + gw + 1] * tx) * ty
                }
                val sx = lerp(gx)
                val sy = lerp(gy)
                out.data[y * w + x] = if (edge == null) {
                    if (sx < 0 || sy < 0 || sx >= w || sy >= h) 0 else sampleBilinear(src, sx, sy, Edge.CLAMP)
                } else sampleBilinear(src, sx, sy, edge)
            }
        }
        return out
    }
}
