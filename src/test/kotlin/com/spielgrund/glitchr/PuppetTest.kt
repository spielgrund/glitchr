package com.spielgrund.glitchr

import com.spielgrund.glitchr.effects.Puppet
import com.spielgrund.glitchr.image.Pixels
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PuppetTest {
    /** A grid of thin lines, so moves show. */
    private val src = Pixels(100, 100, IntArray(10000) { i -> if (i % 100 % 10 == 0 || i / 100 % 10 == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() })

    private fun run(vararg m: Pair<String, Int>, pins: String = "0.2000,0.5000;0.8000,0.5000") =
        Puppet.apply(src, Puppet.defaultValues(mapOf(*m), mapOf("pins" to pins)), 0L)

    @Test
    fun `unmoved pins change nothing`() {
        assertContentEquals(src.data, run().data)
    }

    @Test
    fun `a moved pin carries the picture with it, the other holds`() {
        // the right pin (at 80, 50) moved 5 % up – half a grid step: the picture near it comes along, near the left pin it stays
        val out = run("pin2y" to -500)
        // the line that went across at y = 50 now passes about 5 px higher at the right pin
        fun darkest(x: Int, rows: IntRange) = rows.minByOrNull { y -> out.data[y * 100 + x] and 0xFF }!!
        assertTrue(darkest(83, 41..49) in 43..47, "line moved up at the moved pin: ${darkest(83, 41..49)}")
        assertTrue((out.data[50 * 100 + 83] and 0xFF) > 128, "no longer at its old place there")
        // at the held pin it is where it was
        assertEquals(50, darkest(17, 44..56))
    }

    @Test
    fun `one pin moves everything, the amount scales the moves`() {
        val one = run("pin1x" to 1000, pins = "0.5000,0.5000")
        // everything 10 px to the right: the line at x = 50 is now at x = 60
        for (y in listOf(15, 35, 65, 85)) assertEquals(0xFF000000.toInt(), one.data[y * 100 + 60])
        val half = run("pin1x" to 1000, "amount" to 50, pins = "0.5000,0.5000")
        for (y in listOf(15, 35, 65, 85)) assertEquals(0xFF000000.toInt(), half.data[y * 100 + 55])
    }

    @Test
    fun `posing tells the canvas which sliders hold a pin`() {
        assertEquals("pin3x" to "pin3y", Puppet.offsetKeys(2))
        assertEquals(null, Puppet.offsetKeys(Puppet.MAX_PINS))
        assertTrue(Puppet.posing(mapOf("edit" to 1)))
    }
}
