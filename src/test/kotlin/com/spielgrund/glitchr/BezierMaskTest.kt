package com.spielgrund.glitchr

import com.spielgrund.glitchr.effects.Effects
import com.spielgrund.glitchr.model.BezierNode
import com.spielgrund.glitchr.model.BezierPath
import com.spielgrund.glitchr.model.EffectLayer
import com.spielgrund.glitchr.model.Mask
import com.spielgrund.glitchr.model.MaskMode
import com.spielgrund.glitchr.project.ProjectFile
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BezierMaskTest {
    /** A square from 25 % to 75 % of the mask, with straight sides. */
    private val square = BezierPath(listOf(BezierNode(0.25, 0.25), BezierNode(0.75, 0.25), BezierNode(0.75, 0.75), BezierNode(0.25, 0.75)), closed = true)

    private fun values(mask: Mask, w: Int = 100, h: Int = 100): Array<FloatArray> {
        val shape = mask.shape()
        return Array(h) { y -> FloatArray(w).also { shape.row(y, w, h, it) } }
    }

    private fun mask(vararg paths: BezierPath) = Mask().apply { mode = MaskMode.BEZIER; this.paths = paths.toList() }

    @Test
    fun `a closed path fills its inside`() {
        val v = values(mask(square))
        assertEquals(1f, v[50][50])
        assertEquals(0f, v[10][10])
        assertEquals(0f, v[50][90])
        // inverted: the outside gets the effect
        val inv = values(mask(square).apply { invert = true })
        assertEquals(0f, inv[50][50]); assertEquals(1f, inv[10][10])
    }

    @Test
    fun `curved handles bulge the side out`() {
        // the right side bowed out to x = 0.95 at its middle
        val bulged = BezierPath(listOf(
            BezierNode(0.25, 0.25), BezierNode(0.75, 0.25, outX = 1.0, outY = 0.25),
            BezierNode(0.75, 0.75, inX = 1.0, inY = 0.75), BezierNode(0.25, 0.75),
        ), closed = true)
        val v = values(mask(bulged))
        assertTrue(v[50][85] > 0.5f, "bulged out at the right: ${v[50][85]}")
        assertEquals(0f, values(mask(square))[50][85])
    }

    @Test
    fun `a subtracting path cuts a hole`() {
        val hole = BezierPath(listOf(BezierNode(0.4, 0.4), BezierNode(0.6, 0.4), BezierNode(0.6, 0.6), BezierNode(0.4, 0.6)), closed = true, subtract = true)
        val v = values(mask(square, hole))
        assertEquals(0f, v[50][50], "the hole")
        assertEquals(1f, v[30][30], "the rest of the square")
    }

    @Test
    fun `feather softens and expand grows the shape`() {
        val soft = values(mask(square).apply { feather = 20 })
        assertTrue(soft[50][25] in 0.2f..0.8f, "soft at the edge: ${soft[50][25]}")
        val grown = values(mask(square).apply { expand = 10 })
        assertEquals(1f, grown[50][18], "grown out by 10 px")
        val shrunk = values(mask(square).apply { expand = -10 })
        assertEquals(0f, shrunk[50][30], "shrunk in by 10 px")
    }

    @Test
    fun `curves survive undo and saving`() {
        val m = mask(square).apply { feather = 7; expand = -3 }
        val copy = Mask().apply { restore(m.memento()) }
        assertEquals(m.paths, copy.paths)
        assertEquals(7, copy.feather)

        val layer = EffectLayer(Effects.byId("pixelsort")).apply { mask.mode = MaskMode.BEZIER; mask.paths = listOf(square.copy(subtract = true)); mask.feather = 5; mask.expand = 2 }
        val src = testImage(40, 30)
        val state = docState(src, "curves", listOf(layer.memento()))
        val file = File("target/test-output/curves.glitchr").apply { parentFile.mkdirs() }
        ProjectFile.save(state, file)
        val loaded = ProjectFile.load(file).layers.last().mask
        assertEquals(listOf(square.copy(subtract = true)), loaded.paths)
        assertEquals(5, loaded.feather)
        assertEquals(2, loaded.expand)
    }
}
