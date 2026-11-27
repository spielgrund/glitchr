package com.spielgrund.glitchr

import com.spielgrund.glitchr.effects.Codec
import com.spielgrund.glitchr.image.Pixels
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodecTest {
    /** A soft color gradient with a few hard shapes and some noise; odd size so no codec fits it exactly. */
    private val picture = Pixels(101, 77, IntArray(101 * 77) { i ->
        val x = i % 101; val y = i / 101
        val box = x in 30..60 && y in 20..50
        val r = if (box) 230 else x * 2
        val g = if (box) 40 else y * 3
        val b = ((x + y) * 1.2).toInt() + (i * 7919 % 9)
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    })

    private fun run(codec: Int, vararg m: Pair<String, Int>, seed: Long = 1L) =
        Codec.apply(picture, Codec.defaultValues(mapOf("codec" to codec, *m)), seed)

    /** Mean difference per channel. */
    private fun diff(a: Pixels, b: Pixels): Double {
        var s = 0L
        for (i in a.data.indices) for (sh in intArrayOf(0, 8, 16)) s += abs((a.data[i] shr sh and 0xFF) - (b.data[i] shr sh and 0xFF))
        return s / (a.data.size * 3.0)
    }

    @Test
    fun `every codec keeps the picture at high quality`() {
        for (codec in 0..8) {
            val out = run(codec, "quality" to 100, "dither" to 0)
            assertEquals(picture.width, out.width)
            // DXT and GIF lose something even at their best, but the picture stays recognisable
            assertTrue(diff(out, picture) < 12, "codec $codec: ${diff(out, picture)}")
        }
    }

    @Test
    fun `lower quality loses more`() {
        for (codec in 0..8) {
            val good = diff(run(codec, "quality" to 90, "dither" to 0), picture)
            val bad = diff(run(codec, "quality" to 5, "dither" to 0), picture)
            assertTrue(bad > good, "codec $codec: $bad vs $good")
        }
    }

    @Test
    fun `data errors break the picture and differ with the seed`() {
        for (codec in 0..8) {
            val clean = run(codec, "quality" to 60)
            val broken = run(codec, "quality" to 60, "errors" to 60)
            assertTrue(diff(broken, clean) > 0.5, "codec $codec broken: ${diff(broken, clean)}")
            assertFalse(broken.data.contentEquals(run(codec, "quality" to 60, "errors" to 60, seed = 2L).data), "codec $codec reroll")
        }
    }

    @Test
    fun `repeats wear the picture down`() {
        val once = diff(run(1, "quality" to 40), picture)
        val often = diff(run(1, "quality" to 40, "repeats" to 12), picture)
        assertTrue(often > once, "$often vs $once")
    }

    @Test
    fun `every codec can show how it codes`() {
        for (codec in 0..8) {
            val view = run(codec, "show" to 1, "quality" to 40)
            assertEquals(picture.data.size, view.data.size)
            assertTrue(diff(view, run(codec, "quality" to 40)) > 3, "codec $codec view differs from the picture")
        }
    }

    @Test
    fun `influence blends with the original and alpha stays`() {
        val none = run(1, "quality" to 0, "mix" to 0)
        assertTrue(diff(none, picture) < 0.01)
        val see = Pixels(picture.width, picture.height, IntArray(picture.data.size) { (picture.data[it] and 0xFFFFFF) or (0x80 shl 24) })
        val out = Codec.apply(see, Codec.defaultValues(mapOf("codec" to 2)), 1L)
        assertTrue(out.data.all { it ushr 24 == 0x80 })
    }
}
