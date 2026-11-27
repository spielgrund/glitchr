package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Pixels
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 3D animated: the 3D model, its polygons come loose and move along their normals to the beat. The
 * whole model breathes (every polygon pushed out by the same amount, so it bursts apart and closes
 * again) or every polygon moves on its own – driven by an oscillator (sine, triangle, saw, square,
 * a hit that dies away, a bounce), all together, each its own, or as a wave running across the
 * model; or at random, a new amount on every beat. Polygons can tumble and shrink as they go.
 *
 * A trail is rendered right in: the polygons drawn again at a few earlier moments, fading – depth
 * sorted with the rest, the same when scrubbed. The model's look is the 3D model's.
 */
object Model3DAnimated : Effect("model3danimated", "3D animated", "The 3D model's polygons come loose and move along their normals to the beat – the whole model or each polygon, by oscillator or at random, with trails") {
    private val targets = listOf("Whole model", "Each polygon")
    private val motions = listOf("Oscillator", "Random")
    private val shapes = listOf("Sine", "Triangle", "Saw", "Square", "Hit (dies away)", "Bounce")
    private val phases = listOf("All together", "Each its own", "Wave upwards", "Wave from the middle")
    private val everys = listOf("1/4 beat", "1/2 beat", "1 beat", "2 beats", "4 beats", "8 beats")
    private val everyBeats = doubleArrayOf(0.25, 0.5, 1.0, 2.0, 4.0, 8.0)

    private val animParams = listOf(
        Param.Heading("animHeading", "Animation"),
        Param.Slider("time", "Time", 0, 1000000, 0, " s", "Animate it: the polygons move to the beat", decimals = 3),
        Param.Slider("bpm", "Beats per minute", 300, 3000, 1200, "", decimals = 1),
        Param.Choice("every", "Every", everys, 2, "How long one swing (or one random step) takes"),
        Param.Choice("target", "Moves", targets, 1, "Whole model: every polygon pushed out along its normal by the same amount – it bursts apart and closes · Each polygon: every polygon on its own"),
        Param.Choice("motion", "Driven by", motions, 0, "Oscillator: a regular swing in a shape · Random: a new amount on every step"),
        Param.Choice("shape", "Shape", shapes, 0, "The oscillator's shape over one swing").shownWhen("motion", 0),
        Param.Choice("phase", "Timing", phases, 1, "When each polygon swings: all at once, each at its own time, or as a wave running up or out from the middle").shownWhen("target", 1),
        Param.Slider("waves", "Waves", 10, 800, 100, "", "How many waves run across the model at once", decimals = 2).shownWhen("phase", 2, 3),
        Param.Slider("timingRandom", "Timing variation", 0, 100, 0, " %", "Every polygon swings a little earlier or later, at random – 100 %: up to a whole swing out of step (also for the whole model)"),
        Param.Toggle("smoothRandom", "Glide", true, "Random: glide from one amount to the next – off: jump on the beat").shownWhen("motion", 1),
        Param.Slider("chance", "Moving polygons", 0, 100, 100, " %", "How many of the polygons move at all – Reroll picks others").shownWhen("target", 1),
        Param.Heading("pushHeading", "Push"),
        Param.Slider("push", "Push", -300, 300, 35, " %", "How far a polygon moves along its normal at the full swing, of the model's radius – minus: inwards"),
        Param.Slider("pushRandom", "Push variation", 0, 100, 0, " %", "Every polygon pushed by its own amount, at random – 100 %: anywhere from not at all to the full push"),
        Param.Toggle("bothWays", "Both ways", false, "The swing goes in and out instead of only out"),
        Param.Slider("explode", "Apart", 0, 300, 0, " %", "All polygons moved out this far anyway – the model always a little burst apart"),
        Param.Slider("tumble", "Tumble", -72000, 72000, 0, "°", "How far a polygon turns about itself at the full swing", decimals = 2),
        Param.Slider("shrink", "Shrink", -100, 100, 0, " %", "How much a polygon shrinks at the full swing – minus: grows"),
        Param.Heading("trailHeading", "Trail"),
        Param.Slider("trail", "Trail copies", 0, 16, 0, tip = "The polygons drawn again at earlier moments, fading – depth-sorted with the rest"),
        Param.Slider("trailLength", "Trail length", 1, 200, 25, " %", "How far back the trail reaches, of one swing"),
        Param.Slider("trailFade", "Trail strength", 1, 100, 60, " %", "How visible the first copy is"),
    )

    override val params: List<Param> = Model3D.params + animParams

    /** One swing's value 0..1 at phase [p] (0..1). */
    private fun oscillate(shape: Int, p: Double): Double = when (shape) {
        1 -> 1 - abs(2 * p - 1)
        2 -> p
        3 -> if (p < 0.5) 1.0 else 0.0
        4 -> exp(-p * 6)
        5 -> abs(sin(PI * p)).let { 1 - (1 - it) * (1 - it) }
        else -> 0.5 - 0.5 * cos(2 * PI * p)
    }

    private fun rnd(a: Int, b: Int, s: Int): Double {
        var h = a * 374761393 + b * 668265263 + s * 1274126177
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return (h and 0xFFFFFF) / 16777216.0
    }

    override fun apply(src: Pixels, v: Values, seed: Long): Pixels {
        val mesh = Mesh.of(v.text("model")) ?: Mesh.builtIn(v["builtin"])
        val animated = animate(mesh, v, seed)
        val ground = if (v.bool("transparent")) Pixels(src.width, src.height) else src
        return Model3D.render(ground, src, animated.first, v, seed, animated.second)
    }

    /** The mesh with its polygons moved for the current time – and the trail copies behind, with their opacities. */
    internal fun animate(mesh: Mesh, v: Values, seed: Long): Pair<Mesh, DoubleArray?> {
        val tris = mesh.triangles
        val s = seed.toInt() xor (seed ushr 32).toInt()
        // the polygons: a new one starts with every triangle that has its first edge (see Mesh.Builder.face)
        val poly = IntArray(tris)
        var count = -1
        for (t in 0 until tris) { if (mesh.edges[t].toInt() and 1 != 0 || count < 0) count++; poly[t] = count }
        val polys = count + 1
        // each polygon's middle, normal and an axis to tumble about
        val mid = Array(polys) { DoubleArray(3) }
        val nrm = Array(polys) { DoubleArray(3) }
        val axis = Array(polys) { DoubleArray(3) }
        val corners = IntArray(polys)
        for (t in 0 until tris) {
            val p = poly[t]; val o = t * 9
            for (c in 0..2) for (a in 0..2) mid[p][a] += mesh.pos[o + c * 3 + a].toDouble()
            corners[p] += 3
            val ax = (mesh.pos[o + 3] - mesh.pos[o]).toDouble(); val ay = (mesh.pos[o + 4] - mesh.pos[o + 1]).toDouble(); val az = (mesh.pos[o + 5] - mesh.pos[o + 2]).toDouble()
            val bx = (mesh.pos[o + 6] - mesh.pos[o]).toDouble(); val by = (mesh.pos[o + 7] - mesh.pos[o + 1]).toDouble(); val bz = (mesh.pos[o + 8] - mesh.pos[o + 2]).toDouble()
            nrm[p][0] += ay * bz - az * by; nrm[p][1] += az * bx - ax * bz; nrm[p][2] += ax * by - ay * bx
            if (axis[p][0] == 0.0 && axis[p][1] == 0.0 && axis[p][2] == 0.0) { axis[p][0] = ax; axis[p][1] = ay; axis[p][2] = az }
        }
        for (p in 0 until polys) {
            for (a in 0..2) mid[p][a] /= corners[p].coerceAtLeast(1)
            val nl = sqrt(nrm[p][0] * nrm[p][0] + nrm[p][1] * nrm[p][1] + nrm[p][2] * nrm[p][2]).coerceAtLeast(1e-12)
            for (a in 0..2) nrm[p][a] /= nl
            val al = sqrt(axis[p][0] * axis[p][0] + axis[p][1] * axis[p][1] + axis[p][2] * axis[p][2]).coerceAtLeast(1e-12)
            for (a in 0..2) axis[p][a] /= al
        }

        val beats = everyBeats[v["every"].coerceIn(0, everyBeats.size - 1)]
        val swing = 60.0 / (v["bpm"] / 10.0) * beats
        val time = v["time"] / 1000.0
        val whole = v["target"] == 0
        val random = v["motion"] == 1
        val shape = v["shape"]
        val phase = v["phase"]
        val waves = v["waves"] / 100.0
        val glide = v.bool("smoothRandom")
        val chance = v["chance"] / 100.0
        val push = v["push"] / 100.0
        val bothWays = v.bool("bothWays")
        val explode = v["explode"] / 100.0
        val tumble = Math.toRadians(v["tumble"] / 100.0)
        val shrink = v["shrink"] / 100.0
        val timingRandom = v["timingRandom"] / 100.0
        val pushRandom = v["pushRandom"] / 100.0
        // each polygon's own share of the push
        val pushShare = DoubleArray(polys) { 1 - pushRandom * rnd(it, 13, s) }

        /** Polygon [p]'s swing (0..1, or −1..1 both ways) at time [at]. */
        fun value(p: Int, at: Double): Double {
            if (!whole && chance < 1 && rnd(p, 99, s) >= chance) return 0.0
            val offset = (if (whole) 0.0 else when (phase) {
                1 -> rnd(p, 7, s)
                2 -> -(mid[p][1] + 1) / 2 * waves
                3 -> -sqrt(mid[p][0] * mid[p][0] + mid[p][1] * mid[p][1] + mid[p][2] * mid[p][2]) * waves
                else -> 0.0
            }) - timingRandom * rnd(p, 17, s)
            val cycles = at / swing + offset
            val n = floor(cycles)
            val f = cycles - n
            // random steps: the same for all only while the whole model moves in step
            val id = if (whole && timingRandom == 0.0) 0 else p
            val x = if (random) {
                val a = rnd(id, n.toInt(), s + 31)
                if (!glide) a else { val b = rnd(id, n.toInt() + 1, s + 31); val k = f * f * (3 - 2 * f); a + (b - a) * k }
            } else oscillate(shape, f)
            return if (bothWays) x * 2 - 1 else x
        }

        val copies = v["trail"]
        val back = v["trailLength"] / 100.0 * swing
        val fade = v["trailFade"] / 100.0
        val layers = copies + 1
        val pos = FloatArray(tris * 9 * layers)
        val nr = FloatArray(tris * 9 * layers)
        val uv = mesh.uv?.let { FloatArray(tris * 6 * layers) }
        val edges = ByteArray(tris * layers)
        val colors = mesh.colors?.let { IntArray(tris * layers) }
        val alpha = if (copies > 0) DoubleArray(tris * layers) else null
        // the oldest copies first, the model itself last
        for (layer in 0 until layers) {
            val age = copies - layer
            val at = time - back * age / copies.coerceAtLeast(1)
            val opacity = if (age == 0) 1.0 else fade * (1 - age / (copies + 1.0))
            val values = DoubleArray(polys) { value(it, at) }
            for (t in 0 until tris) {
                val p = poly[t]
                val x = values[p]
                val dist = push * x * pushShare[p] + explode
                val turn = tumble * x
                val size = 1 - shrink * x
                val ct = cos(turn); val st = sin(turn)
                val k = axis[p]
                val o = t * 9
                val q = (layer * tris + t) * 9
                for (c in 0..2) {
                    // about its middle: shrunk, tumbled about its axis (Rodrigues), then pushed along its normal
                    var rx = (mesh.pos[o + c * 3] - mid[p][0]) * size
                    var ry = (mesh.pos[o + c * 3 + 1] - mid[p][1]) * size
                    var rz = (mesh.pos[o + c * 3 + 2] - mid[p][2]) * size
                    var nx = mesh.nrm[o + c * 3].toDouble(); var ny = mesh.nrm[o + c * 3 + 1].toDouble(); var nz = mesh.nrm[o + c * 3 + 2].toDouble()
                    if (turn != 0.0) {
                        fun rot(x0: Double, y0: Double, z0: Double): DoubleArray {
                            val dot = k[0] * x0 + k[1] * y0 + k[2] * z0
                            val cx = k[1] * z0 - k[2] * y0; val cy = k[2] * x0 - k[0] * z0; val cz = k[0] * y0 - k[1] * x0
                            return doubleArrayOf(x0 * ct + cx * st + k[0] * dot * (1 - ct), y0 * ct + cy * st + k[1] * dot * (1 - ct), z0 * ct + cz * st + k[2] * dot * (1 - ct))
                        }
                        rot(rx, ry, rz).let { rx = it[0]; ry = it[1]; rz = it[2] }
                        rot(nx, ny, nz).let { nx = it[0]; ny = it[1]; nz = it[2] }
                    }
                    pos[q + c * 3] = (mid[p][0] + rx + nrm[p][0] * dist).toFloat()
                    pos[q + c * 3 + 1] = (mid[p][1] + ry + nrm[p][1] * dist).toFloat()
                    pos[q + c * 3 + 2] = (mid[p][2] + rz + nrm[p][2] * dist).toFloat()
                    nr[q + c * 3] = nx.toFloat(); nr[q + c * 3 + 1] = ny.toFloat(); nr[q + c * 3 + 2] = nz.toFloat()
                }
                if (uv != null) System.arraycopy(mesh.uv!!, t * 6, uv, (layer * tris + t) * 6, 6)
                edges[layer * tris + t] = mesh.edges[t]
                if (colors != null) colors[layer * tris + t] = mesh.colors!![t]
                if (alpha != null) alpha[layer * tris + t] = opacity
            }
        }
        return Mesh(pos, nr, uv, edges, mesh.faces * layers, colors) to alpha
    }
}
