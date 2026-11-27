package com.spielgrund.glitchr

import com.spielgrund.glitchr.effects.DepthSort
import com.spielgrund.glitchr.image.Pixels
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DepthSortTest {
    /** Rows growing brighter downwards, with some noise: the depth comes only from “low is near”. */
    private val picture = Pixels(80, 80, IntArray(6400) { i ->
        val y = i / 80
        val g = (y * 3 + (i * 7919 % 13)).coerceIn(0, 255)
        (0xFF shl 24) or (g shl 16) or (g shl 8) or g
    })

    private fun run(vararg m: Pair<String, Int>) = DepthSort.apply(picture, DepthSort.defaultValues(mapOf(
        "depthSharp" to 0, "depthLow" to 100, "depthLight" to 0, "depthSat" to 0, "depthCenter" to 0, *m,
    )), 1L)

    @Test
    fun `stretched only inside the depth zone`() {
        val out = run("variant" to 1, "angle" to 0, "length" to 20, "zone" to 0, "zoneFar" to 0, "zoneNear" to 30)
        // far is up: the top rows are stretched, the lower half stays as it was
        var top = 0
        for (y in 0 until 15) for (x in 0 until 80) if (out.data[y * 80 + x] != picture.data[y * 80 + x]) top++
        assertTrue(top > 200, "top rows stretched: $top")
        for (y in 45 until 80) for (x in 0 until 80) assertEquals(picture.data[y * 80 + x], out.data[y * 80 + x], "row $y untouched")
    }

    @Test
    fun `outside the zone is the other part`() {
        val out = run("variant" to 1, "angle" to 0, "length" to 20, "zone" to 1, "zoneFar" to 0, "zoneNear" to 30)
        for (y in 0 until 15) for (x in 0 until 80) assertEquals(picture.data[y * 80 + x], out.data[y * 80 + x], "row $y untouched")
        assertTrue((45 until 80).any { y -> (0 until 80).any { x -> out.data[y * 80 + x] != picture.data[y * 80 + x] } })
    }

    @Test
    fun `sorted from front to back`() {
        fun grey(p: Pixels, y: Int) = (0 until 80).sumOf { p.data[y * 80 + it] and 0xFF } / 80
        // sorting downwards with the near (low, bright) pixels first turns the columns over
        val nearFirst = run("zone" to 2, "key" to 0, "angle" to 9000)
        assertTrue(grey(nearFirst, 0) > 180 && grey(nearFirst, 79) < 60, "turned over: ${grey(nearFirst, 0)} / ${grey(nearFirst, 79)}")
        // far first keeps them as they lie
        val farFirst = run("zone" to 2, "key" to 1, "angle" to 9000)
        assertTrue(grey(farFirst, 0) < 60 && grey(farFirst, 79) > 180, "kept: ${grey(farFirst, 0)} / ${grey(farFirst, 79)}")
    }
}
