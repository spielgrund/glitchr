package com.spielgrund.glitchr

import com.spielgrund.glitchr.effects.Liquid
import com.spielgrund.glitchr.image.Pixels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiquidTest {
    /** A grey round flask (radius 40 around 50, 55) on transparency. */
    private val flask = Pixels(100, 100, IntArray(10000) { i ->
        val x = i % 100; val y = i / 100
        if ((x - 50) * (x - 50) + (y - 55) * (y - 55) <= 40 * 40) 0xFF808080.toInt() else 0
    })

    private fun run(vararg m: Pair<String, Int>) = Liquid.apply(flask, Liquid.defaultValues(mapOf("bubbles" to 0, *m)), 1L)

    @Test
    fun `outside the vessel nothing changes`() {
        val out = run("bubbles" to 80, "time" to 2500)
        for (i in 0 until 10000) if (flask.data[i] == 0) assertEquals(0, out.data[i])
    }

    @Test
    fun `liquid below the level, the picture above it`() {
        // half full: the vessel spans rows 15..95, so the surface lies around row 55
        val out = run("level" to 5000, "waves" to 0, "walls" to 0, "clarity" to 0, "shine" to 0)
        // up high the picture as it was, down low water: bluer than the grey
        assertEquals(flask.data[30 * 100 + 50], out.data[30 * 100 + 50])
        val low = out.data[80 * 100 + 50]
        assertTrue((low and 0xFF) > (low shr 16 and 0xFF) + 40, "blue water below")
        // the vessel keeps its alpha
        assertEquals(0xFF, low ushr 24)
    }

    @Test
    fun `the level fills the vessel`() {
        fun liquidRows(level: Int): Int {
            val out = run("level" to level, "waves" to 0, "walls" to 0, "clarity" to 0, "shine" to 0)
            return (15 until 96).count { y -> out.data[y * 100 + 50] != flask.data[y * 100 + 50] }
        }
        assertEquals(0, liquidRows(0))
        assertTrue(liquidRows(10000) > 75, "full: ${liquidRows(10000)}")
        assertTrue(liquidRows(3000) in 15..35, "a third: ${liquidRows(3000)}")
    }

    @Test
    fun `bubbles rise with the time and the kinds differ`() {
        val a = run("bubbles" to 120, "time" to 1000, "waves" to 0)
        val b = run("bubbles" to 120, "time" to 1400, "waves" to 0)
        assertFalse(a.data.contentEquals(b.data), "bubbles moved")
        assertFalse(run("kind" to 0).data.contentEquals(run("kind" to 2).data), "water and health differ")
    }
}
