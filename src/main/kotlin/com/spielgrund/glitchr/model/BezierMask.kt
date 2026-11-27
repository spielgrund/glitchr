package com.spielgrund.glitchr.model

import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * A point of a Bézier path with its two handles – where the curve arrives from ([inX], [inY]) and
 * where it leaves towards ([outX], [outY]). All relative to the mask's rectangle (0..1), so the
 * paths move and scale with it. A corner has both handles on the point itself.
 */
data class BezierNode(val x: Double, val y: Double, val inX: Double = x, val inY: Double = y, val outX: Double = x, val outY: Double = y) {
    val isCorner get() = inX == x && inY == y && outX == x && outY == y

    /** Moved by ([dx], [dy]), handles and all. */
    fun moved(dx: Double, dy: Double) = BezierNode(x + dx, y + dy, inX + dx, inY + dy, outX + dx, outY + dy)
}

/**
 * A path of [nodes]; [closed] when its end joins its start. Filled, it adds to the mask, or with
 * [subtract] cuts a hole into what the paths before it filled. An open path with three or more
 * points is filled as if closed, so it shows while it is drawn.
 */
data class BezierPath(val nodes: List<BezierNode>, val closed: Boolean = false, val subtract: Boolean = false) {
    /** The path in pixels of a [width] × [height] rectangle. */
    fun toShape(width: Double, height: Double, close: Boolean = closed || nodes.size >= 3): Path2D.Double {
        val p = Path2D.Double()
        if (nodes.isEmpty()) return p
        p.moveTo(nodes[0].x * width, nodes[0].y * height)
        for (i in 1 until nodes.size) curve(p, nodes[i - 1], nodes[i], width, height)
        if (close && nodes.size >= 2) {
            curve(p, nodes.last(), nodes[0], width, height)
            p.closePath()
        }
        return p
    }

    private fun curve(p: Path2D.Double, a: BezierNode, b: BezierNode, w: Double, h: Double) {
        if (a.outX == a.x && a.outY == a.y && b.inX == b.x && b.inY == b.y) p.lineTo(b.x * w, b.y * h)
        else p.curveTo(a.outX * w, a.outY * h, b.inX * w, b.inY * h, b.x * w, b.y * h)
    }
}

/** Paths turned into mask values: filled, grown or shrunk, softened – and kept for when the same paths come again. */
object BezierRaster {
    private data class Key(val paths: List<BezierPath>, val feather: Int, val expand: Int, val width: Int, val height: Int)
    private val cache = object : LinkedHashMap<Key, FloatArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, FloatArray>?) = size > 6
    }

    /**
     * The mask values (0..1) of [paths] on a [width] × [height] grid covering the mask's rectangle;
     * [expand] grows (+) or shrinks (−) every shape by that many grid pixels, [feather] softens the edge.
     */
    fun raster(paths: List<BezierPath>, feather: Int, expand: Int, width: Int, height: Int): FloatArray {
        val key = Key(paths, feather, expand, width, height)
        synchronized(cache) { cache[key]?.let { return it } }
        val img = BufferedImage(max(1, width), max(1, height), BufferedImage.TYPE_BYTE_GRAY)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
        for (path in paths) {
            if (path.nodes.size < 2) continue
            val shape = path.toShape(width.toDouble(), height.toDouble())
            g.composite = AlphaComposite.Src
            g.color = if (path.subtract) Color.BLACK else Color.WHITE
            g.fill(shape)
            // growing: the outline drawn wide in the same color; shrinking: in the other one
            if (expand != 0) {
                g.stroke = BasicStroke(2f * kotlin.math.abs(expand), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g.color = if ((expand > 0) != path.subtract) Color.WHITE else Color.BLACK
                g.draw(shape)
            }
        }
        g.dispose()
        val bytes = (img.raster.dataBuffer as DataBufferByte).data
        var values = FloatArray(width * height) { (bytes[it].toInt() and 0xFF) / 255f }
        if (feather > 0) values = com.spielgrund.glitchr.effects.Blur.gauss(values, width, height, feather / 2.0)
        synchronized(cache) { cache[key] = values }
        return values
    }

    /** A grid size for a rectangle of [w] × [h] canvas pixels: about one cell per pixel, at most 4096 across. */
    fun gridFor(w: Double, h: Double): Pair<Int, Int> {
        val scale = min(1.0, 4096.0 / max(1.0, max(w, h)))
        return max(1, ceil(w * scale).toInt()) to max(1, ceil(h * scale).toInt())
    }
}
