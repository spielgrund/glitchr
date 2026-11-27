package com.spielgrund.glitchr

import com.spielgrund.glitchr.effects.Generators
import com.spielgrund.glitchr.effects.Mesh
import com.spielgrund.glitchr.effects.Model3DAnimated
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Model3DAnimatedTest {
    private val gen = Generators.all.first { it.id == "model3danimated" }
    private val still = Generators.all.first { it.id == "model3d" }

    @Test
    fun `at rest it is the 3D model`() {
        // a sine swing is 0 at the start of a beat: nothing has moved
        val base = mapOf("builtin" to 1, "shape" to 0, "phase" to 0, "time" to 0)
        val a = gen.generate(120, 90, gen.defaultValues(base), 1L)
        val b = still.generate(120, 90, still.defaultValues(mapOf("builtin" to 1)), 1L)
        assertContentEquals(b.data, a.data)
    }

    @Test
    fun `the polygons move with the time and burst apart`() {
        val base = mapOf("builtin" to 1, "phase" to 0)
        val a = gen.generate(120, 90, gen.defaultValues(base + mapOf("time" to 0)), 1L)
        // half a beat at 120 bpm (0.25 s): the sine at its peak
        val b = gen.generate(120, 90, gen.defaultValues(base + mapOf("time" to 250, "push" to 80)), 1L)
        assertFalse(a.data.contentEquals(b.data))
        // pushed out, the cube's faces reach further: more of the picture covered
        fun covered(p: com.spielgrund.glitchr.image.Pixels) = p.data.count { it != a.data[0] }
        assertTrue(covered(b) > covered(a), "spread out: ${covered(b)} vs ${covered(a)}")
    }

    @Test
    fun `the cube has six polygons that move apart along their normals`() {
        val cube = Mesh.builtIn(1)
        val v = Model3DAnimated.defaultValues(mapOf("builtin" to 1, "target" to 0, "explode" to 50, "time" to 0, "shape" to 0))
        val (moved, alpha) = Model3DAnimated.animate(cube, v, 1L)
        assertEquals(cube.triangles, moved.triangles)
        assertEquals(null, alpha)
        // every corner moved 0.5 outwards along its face's normal: farther from the middle
        val r0 = (0 until cube.triangles * 3).maxOf { i -> kotlin.math.abs(cube.pos[i * 3].toDouble()) }
        val r1 = (0 until moved.triangles * 3).maxOf { i -> kotlin.math.abs(moved.pos[i * 3].toDouble()) }
        assertTrue(r1 > r0 + 0.4, "apart: $r1 vs $r0")
    }

    @Test
    fun `the trail adds fainter copies`() {
        val cube = Mesh.builtIn(1)
        val (moved, alpha) = Model3DAnimated.animate(cube, Model3DAnimated.defaultValues(mapOf("builtin" to 1, "trail" to 3, "time" to 300)), 1L)
        assertEquals(cube.triangles * 4, moved.triangles)
        assertTrue(alpha != null && alpha.take(cube.triangles).all { it < 1 } && alpha.takeLast(cube.triangles).all { it == 1.0 })
    }

    @Test
    fun `timing and push vary per polygon`() {
        val cube = Mesh.builtIn(1)
        // the whole model at the peak of its swing: all faces equally far out
        val base = mapOf("builtin" to 1, "target" to 0, "time" to 250, "push" to 80, "shape" to 0)
        fun spread(m: Mesh): Double {
            // how far each triangle's middle lies from the centre: the same for all when they move alike
            val d = (0 until m.triangles).map { t -> kotlin.math.sqrt((0..2).sumOf { a -> ((0..2).sumOf { c -> m.pos[t * 9 + c * 3 + a].toDouble() } / 3).let { it * it } }) }
            return d.max() - d.min()
        }
        val alike = spread(Model3DAnimated.animate(cube, Model3DAnimated.defaultValues(base), 1L).first)
        val timing = spread(Model3DAnimated.animate(cube, Model3DAnimated.defaultValues(base + mapOf("timingRandom" to 100)), 1L).first)
        val push = spread(Model3DAnimated.animate(cube, Model3DAnimated.defaultValues(base + mapOf("pushRandom" to 100)), 1L).first)
        assertTrue(timing > alike + 0.1, "timing varies: $timing vs $alike")
        assertTrue(push > alike + 0.1, "push varies: $push vs $alike")
    }
}
