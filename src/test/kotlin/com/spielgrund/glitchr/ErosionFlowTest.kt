package com.spielgrund.glitchr

import com.spielgrund.glitchr.effects.ErosionFlow
import com.spielgrund.glitchr.image.Pixels
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

class ErosionFlowTest {
    private fun run(img: Pixels, vararg c: Pair<String, Int>) = ErosionFlow.apply(img, ErosionFlow.defaultValues(mapOf(*c)), 3L)

    private fun changedRows(src: Pixels, out: Pixels) = (0 until src.height).filter { y -> (0 until src.width).any { x -> src[x, y] != out[x, y] } }

    @Test
    fun `at no progress the picture stays`() {
        val src = testImage(160, 100)
        assertContentEquals(src.data, run(src, "progress" to 0).data)
    }

    @Test
    fun `from the top it reaches further down the more progress`() {
        val src = testImage(120, 200)
        val half = changedRows(src, run(src, "progress" to 400, "lead" to 0, "ragged" to 0))
        val full = changedRows(src, run(src, "progress" to 1000))
        assertTrue(half.isNotEmpty() && half.first() < 10, "starts at the top: ${half.firstOrNull()}")
        assertTrue(half.last() < 150, "half way stops above the bottom: ${half.last()}")
        assertTrue(full.last() > 190, "full reaches the bottom: ${full.last()}")
    }

    @Test
    fun `carry drags the top colors down`() {
        // white at the top, black below
        val src = Pixels(80, 160).also { p ->
            p.data.fill(0xFF000000.toInt())
            for (y in 0 until 30) for (x in 0 until 80) p.data[y * 80 + x] = -1
        }
        fun bright(out: Pixels) = (60 until 100).sumOf { y -> (10 until 70).sumOf { x -> out[x, y] shr 8 and 0xFF } }
        val none = bright(run(src, "progress" to 1000, "carry" to 0, "streak" to 0, "wetEdge" to 0))
        val far = bright(run(src, "progress" to 1000, "carry" to 100, "streak" to 0, "wetEdge" to 0))
        assertTrue(far > none + 5000, "carried $far vs $none")
    }

    @Test
    fun `from the left it starts at the left side`() {
        val src = testImage(200, 100)
        val out = run(src, "source" to 2, "progress" to 300, "lead" to 0, "ragged" to 0)
        val cols = (0 until 200).filter { x -> (0 until 100).any { y -> src[x, y] != out[x, y] } }
        assertTrue(cols.first() < 10 && cols.last() < 120, "columns ${cols.first()}..${cols.last()}")
    }
}
