package com.spielgrund.glitchr.ui

import com.spielgrund.glitchr.effects.FlowStrokes
import com.spielgrund.glitchr.effects.Param
import com.spielgrund.glitchr.image.parallelRows
import com.spielgrund.glitchr.model.EffectLayer
import com.spielgrund.glitchr.model.ImageLayer
import com.spielgrund.glitchr.model.Layer
import com.spielgrund.glitchr.model.MaskMode
import com.spielgrund.glitchr.model.MaskPatch
import com.spielgrund.glitchr.model.MaskSpace
import com.spielgrund.glitchr.model.RelPoint
import com.spielgrund.glitchr.model.Selection
import com.spielgrund.glitchr.image.Pixels
import java.awt.Shape
import java.awt.geom.AffineTransform
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Point2D
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import javax.swing.JComponent
import javax.swing.JViewport
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Brush settings for painting masks; size in image pixels, the others in percent. */
/** Tools for the painted mask. */
enum class MaskTool(val label: String) {
    BRUSH("Brush"), RECT("Rectangle"), ELLIPSE("Ellipse"), LASSO("Lasso"), WAND("Magic wand");

    override fun toString() = label
}

/**
 * What the active layer's mask is edited against: the canvas rectangle it spans
 * ([space]), its resolution ([width]×[height], the picture's own size) and the
 * picture itself for the magic wand ([image], null for layers without picture).
 */
class MaskTarget(val space: MaskSpace, val width: Int, val height: Int, val image: Pixels?)

/** Settings of the mask tools; sizes in image pixels, the others in percent unless noted. */
class Brush {
    var tool = MaskTool.BRUSH
    var size = 120
    var hardness = 40
    var strength = 60

    /** Soft edge of selections in px. */
    var feather = 0

    /** Magic wand: allowed difference per channel (0..255), and whether only connected pixels count. */
    var tolerance = 32
    var contiguous = true

    /** Magic wand: grow along soft gradients (light falling across a surface), stopping at hard edges. */
    var gradients = true

    /** The last magic wand selection, while it can still be refined; null after any other mask edit. */
    var lastSelection: SelectionOp? = null
}

/**
 * The last selection made on a painted [mask], kept so it can be refined afterwards:
 * [compute] gives its raw values (0..1, [width] × [height]) for a tolerance; refining puts
 * back the painted pixels from [before] it and lays the refined values in again – replacing
 * ([mode] 0), added (1) or taken away (2).
 */
class SelectionOp(
    val mask: com.spielgrund.glitchr.model.Mask,
    private val before: ByteArray?,
    val width: Int,
    val height: Int,
    val mode: Int,
    /** Whether it came from the magic wand: then its tolerance can change. */
    val wand: Boolean,
    var tolerance: Int,
    /** The color clicked with the wand, to notice clicks on the same color again. */
    val seedColor: Int,
    private val compute: (Int) -> FloatArray,
) {
    /** −100..100: less or more selected. */
    var amount = 0

    /** Smoothing of the outline, in mask pixels. */
    var smooth = 0

    /** Soft edge, in mask pixels. */
    var feather = 0

    private var raw: FloatArray? = null
    private var rawTolerance = -1

    fun apply() {
        if (raw == null || rawTolerance != tolerance) {
            raw = compute(tolerance)
            rawTolerance = tolerance
        }
        val values = refine(raw!!, width, height, amount, smooth, feather)
        mask.restorePainted(before, width, height)
        mask.fromValues(values, width, height, mode)
    }

    companion object {
        /**
         * [values] grown or shrunk ([amount] −100..100: blurred, then cut at a lower or higher
         * level), with a smoothed outline ([smooth]) and a soft edge ([feather]).
         */
        fun refine(values: FloatArray, w: Int, h: Int, amount: Int, smooth: Int, feather: Int): FloatArray {
            var out = values
            if (amount != 0 || smooth > 0) {
                // at ±100 % the outline moves by about a fortieth of the picture
                val reach = kotlin.math.max(2.0, kotlin.math.min(w, h) / 40.0)
                val sigma = kotlin.math.max(smooth.toDouble(), kotlin.math.abs(amount) / 100.0 * reach)
                val blurred = if (sigma > 0.3) com.spielgrund.glitchr.effects.Blur.gauss(out, w, h, sigma) else out
                val level = 0.5f - amount / 100f * 0.45f
                out = FloatArray(blurred.size) { ((blurred[it] - level) / 0.08f + 0.5f).coerceIn(0f, 1f) }
            }
            if (feather > 0) out = com.spielgrund.glitchr.effects.Blur.gauss(out, w, h, feather / 2.0)
            return out
        }
    }
}

/**
 * Shows the rendered image at a zoom level. Depending on the mask mode of the active
 * [layer], dragging paints the mask (right button or Alt erases) or moves the gradient
 * handles. Space + drag or the middle button pans. Meant to live in a JScrollPane.
 */
class GlitchCanvas(private val brush: Brush) : JComponent(), Scrollable {

    /** The image shown; same size as the source, so the zoom stays when it's replaced. */
    var image: BufferedImage? = null
        set(value) {
            val resized = value?.width != field?.width || value?.height != field?.height
            field = value
            if (resized) {
                revalidate()
                refreshOverlay()
            }
            repaint()
        }

    /** Layer whose mask is edited and shown. */
    var layer: Layer? = null
        set(value) {
            field = value
            refreshOverlay()
            updateCursor(null)
        }

    /** Tint the parts of the image where the active layer's effect doesn't show. */
    var showMask = false
        set(value) {
            field = value
            refreshOverlay()
            // for image layers this switches between editing the mask and moving the picture
            updateCursor(mouse)
        }

    /**
     * Whether dragging edits the active layer's mask. For image layers only while the
     * mask is shown; with the mask hidden, dragging moves and scales the picture.
     */
    private val editsMask get() = layer.let {
        it != null && it.mask.mode != MaskMode.OFF && (it !is ImageLayer && flowParam(it) == null && handleOf(it) == null || showMask)
    }

    /**
     * The handle the active effect layer puts on the canvas, if any (see [CanvasHandle]) – not while
     * its settings are hidden in the current mode (then dragging draws arrows, say).
     */
    private fun handleOf(l: Layer?): com.spielgrund.glitchr.effects.CanvasHandle? {
        val handle = when (l) {
            is EffectLayer -> l.effect.canvasHandle
            // generators can have one too (e.g. Lightning's point)
            is com.spielgrund.glitchr.model.GeneratorLayer -> l.generator.effect?.canvasHandle
            else -> null
        } ?: return null
        val p = l as com.spielgrund.glitchr.model.ParamLayer
        val rule = p.params.firstOrNull { it.key == handle.xKey }?.shownFor ?: return handle
        return handle.takeIf { p.values[rule.first] in rule.second }
    }

    /**
     * Stored steps per pixel of a handle's setting: sliders with decimals keep fractions of a pixel; in percent,
     * 100 % is half the canvas along that axis.
     */
    private fun handleStep(l: com.spielgrund.glitchr.model.ParamLayer, h: com.spielgrund.glitchr.effects.CanvasHandle, key: String): Double {
        val step = Math.pow(10.0, (l.params.firstOrNull { it.key == key } as? Param.Slider)?.decimals?.toDouble() ?: 0.0)
        if (!h.percent) return step
        val img = image ?: return step
        val half = (if (key == h.xKey) img.width else img.height) / 2.0
        return step * 100 / kotlin.math.max(0.5, half)
    }

    /** The handle that dragging moves, or null when dragging does something else. */
    private val activeHandle get() = if (editsMask || layer is ImageLayer) null else handleOf(layer)

    /** The point selected in the layer's point list; -1 none. */
    var selectedPoint = -1
        set(value) {
            field = value
            repaint()
        }

    /** Key of the active layer's points (see [Param.Points]), or null. */
    private fun pointsKey(l: Layer?): String? {
        if (editsMask || l is ImageLayer) return null
        val p = l as? com.spielgrund.glitchr.model.ParamLayer ?: return null
        // only in the mode the points belong to
        return p.params.filterIsInstance<Param.Points>().firstOrNull { pt -> pt.activeWhen?.let { (k, v) -> p.values[k] == v } ?: true }?.key
    }

    /** Called while the effect's handle is dragged; [finished] on mouse release. */
    var onHandleEdited: (finished: Boolean) -> Unit = {}

    /** The layer's effect if its points [key] are being posed right now (see [com.spielgrund.glitchr.effects.PosablePoints]). */
    private fun posing(l: Any?, key: String): com.spielgrund.glitchr.effects.PosablePoints? {
        val effect = when (l) {
            is EffectLayer -> l.effect
            is com.spielgrund.glitchr.model.GeneratorLayer -> l.generator.effect
            else -> null
        } as? com.spielgrund.glitchr.effects.PosablePoints ?: return null
        val p = l as? com.spielgrund.glitchr.model.ParamLayer ?: return null
        return effect.takeIf { it.pointsKey == key && it.posing(p.values) }
    }

    /** The layer's points [key] where they are shown: their posed places while posing, else where they rest. */
    private fun shownPoints(l: com.spielgrund.glitchr.model.ParamLayer, key: String): List<Point2D.Double> {
        val points = com.spielgrund.glitchr.effects.PointList.parse(l.texts[key] ?: "")
        val pose = posing(l, key) ?: return points
        return points.mapIndexed { i, p ->
            pose.offsetKeys(i)?.let { (kx, ky) -> Point2D.Double(p.x + (l.values[kx] ?: 0) / 10000.0, p.y + (l.values[ky] ?: 0) / 10000.0) } ?: p
        }
    }

    /** The flow strokes of the active layer, if it has some to draw (see [Param.Flow]). */
    // effects and generators (e.g. Tribal) can have drawn arrows
    private fun flowParam(l: Layer?): Param.Flow? {
        val p = l as? com.spielgrund.glitchr.model.ParamLayer ?: return null
        // only in the mode the strokes belong to
        return p.params.filterIsInstance<Param.Flow>().firstOrNull { f -> f.activeWhen?.let { (k, v) -> p.values[k] == v } ?: true }
    }

    /** Key of the flow strokes that dragging draws, or null when dragging does something else. */
    private val flowKey get() = if (editsMask || layer is ImageLayer) null else flowParam(layer)?.key

    /** Where the active layer's mask lies and which picture it belongs to. */
    var maskTarget: () -> MaskTarget? = { null }

    /** Called while an image layer is moved or scaled on the canvas; [finished] on mouse release. */
    var onTransformEdited: (finished: Boolean) -> Unit = {}

    /** Show the drawn flow strokes as arrows; the stroke being drawn always shows. */
    var showFlow = true
        set(value) {
            field = value
            repaint()
        }

    /** Called while flow strokes are drawn or wiped; [finished] on mouse release. */
    var onFlowEdited: (finished: Boolean) -> Unit = {}

    /** Called after every mask edit on the canvas. */
    var onMaskEdited: () -> Unit = {}

    /** Called when the zoom changes. */
    var onZoom: () -> Unit = {}

    /**
     * Cropping: the part of the canvas to keep (canvas pixels), shown with handles to move
     * and resize it; null when not cropping. Enter or a double-click inside crops
     * ([onCropFinish] with true), Escape cancels.
     */
    var cropRect: Rectangle2D.Double? = null
        set(value) {
            field = value
            updateCursor(mouse)
        }
    var onCropFinish: (apply: Boolean) -> Unit = {}

    var zoom = 1.0
        private set

    private var overlay: BufferedImage? = null
    private var mouse: Point? = null
    private var spaceDown = false
    private var drag: Drag? = null

    /** Whether a brush stroke or handle drag is in progress. */
    val isEditing get() = drag != null && drag !is Pan

    init {
        isOpaque = true
        background = Color(0x1E1F22)
        isFocusable = true
        val handler = Mouse()
        addMouseListener(handler)
        addMouseMotionListener(handler)
        addMouseWheelListener(handler)
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher { e ->
            if (cropRect != null && e.id == KeyEvent.KEY_PRESSED && (e.keyCode == KeyEvent.VK_ENTER || e.keyCode == KeyEvent.VK_ESCAPE) &&
                KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner !is JTextComponent
            ) {
                onCropFinish(e.keyCode == KeyEvent.VK_ENTER)
                return@addKeyEventDispatcher true
            }
            // Bézier masks: Enter, Escape and Delete while the canvas has the focus
            if (e.id == KeyEvent.KEY_PRESSED && KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner === this@GlitchCanvas && bezierKey(e.keyCode)) {
                return@addKeyEventDispatcher true
            }
            // Ctrl or Alt pressed or let go: the brush circles show or hide at once
            if ((e.keyCode == KeyEvent.VK_CONTROL || e.keyCode == KeyEvent.VK_ALT) && (e.id == KeyEvent.KEY_PRESSED || e.id == KeyEvent.KEY_RELEASED) && flowKey != null) {
                brushHeld = e.isControlDown
                eraseHeld = e.isAltDown
                repaint()
            }
            if (e.keyCode == KeyEvent.VK_SPACE && KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner !is JTextComponent) {
                val down = e.id == KeyEvent.KEY_PRESSED
                if (down != spaceDown && (e.id == KeyEvent.KEY_PRESSED || e.id == KeyEvent.KEY_RELEASED)) {
                    spaceDown = down
                    updateCursor(mouse)
                }
            }
            false
        }
    }

    // ---------------------------------------------------------------- zoom

    /** Sets the zoom, keeping the image point under [anchor] (canvas coordinates) in place. */
    fun setZoom(newZoom: Double, anchor: Point? = null) {
        val z = newZoom.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val viewport = parent as? JViewport
        if (viewport == null || image == null) {
            zoom = z
            revalidate(); repaint(); onZoom()
            return
        }
        val view = viewport.viewRect
        val a = anchor ?: Point(view.x + view.width / 2, view.y + view.height / 2)
        val imgX = (a.x - originX()) / zoom
        val imgY = (a.y - originY()) / zoom
        val offsetX = a.x - view.x
        val offsetY = a.y - view.y

        zoom = z
        invalidate()
        (viewport.parent ?: viewport).validate()
        val newX = (imgX * zoom + originX() - offsetX).roundToInt()
        val newY = (imgY * zoom + originY() - offsetY).roundToInt()
        val maxX = max(0, viewport.viewSize.width - viewport.extentSize.width)
        val maxY = max(0, viewport.viewSize.height - viewport.extentSize.height)
        viewport.viewPosition = Point(newX.coerceIn(0, maxX), newY.coerceIn(0, maxY))
        repaint()
        onZoom()
    }

    /** Zoom that fits the whole image into the visible area, never above 100 %. */
    fun fitZoom(): Double {
        val img = image ?: return 1.0
        val view = (parent as? JViewport)?.extentSize ?: return 1.0
        return min(1.0, min((view.width - 2.0 * MARGIN) / img.width, (view.height - 2.0 * MARGIN) / img.height))
            .coerceAtLeast(MIN_ZOOM)
    }

    fun zoomIn(anchor: Point? = null) = setZoom(nextZoom(zoom, up = true), anchor)
    fun zoomOut(anchor: Point? = null) = setZoom(nextZoom(zoom, up = false), anchor)

    // ---------------------------------------------------------------- mask overlay

    /** Recomputes the red mask tint, in [region] (image pixels) or everywhere. */
    fun refreshOverlay(region: Rectangle? = null) {
        val img = image
        val mask = layer?.mask
        if (!showMask || img == null || mask == null || mask.mode == MaskMode.OFF) {
            overlay = null
            repaint()
            return
        }
        val w = img.width
        val h = img.height
        var ov = overlay
        val full = ov == null || ov.width != w || ov.height != h || region == null
        if (ov == null || ov.width != w || ov.height != h) {
            ov = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            overlay = ov
        }
        val data = (ov.raster.dataBuffer as DataBufferInt).data
        val shape = mask.shape()
        val space = maskSpace()
        val r = if (full) Rectangle(0, 0, w, h) else region!!.intersection(Rectangle(0, 0, w, h))
        if (r.isEmpty) return
        parallelRows(r.height) { dy ->
            val y = r.y + dy
            val m = FloatArray(w)
            shape.row(y, w, h, m, space)
            // a light tint where the effect doesn't work, so the picture stays visible
            for (x in r.x until r.x + r.width) data[y * w + x] = (((1f - m[x]) * 95).toInt() shl 24) or 0xFF2828
        }
        repaint()
    }

    // ---------------------------------------------------------------- painting

    override fun getPreferredSize(): Dimension {
        val img = image ?: return Dimension(0, 0)
        return Dimension(ceil(img.width * zoom).toInt() + 2 * MARGIN, ceil(img.height * zoom).toInt() + 2 * MARGIN)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.color = background
        g2.fillRect(0, 0, width, height)
        val img = image
        if (img == null) {
            paintHint(g2)
            g2.dispose()
            return
        }
        val bounds = imageBounds()
        paintChecker(g2, bounds)
        g2.setRenderingHint(
            RenderingHints.KEY_INTERPOLATION,
            if (zoom >= 2.0) RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR
            else RenderingHints.VALUE_INTERPOLATION_BILINEAR,
        )
        g2.drawImage(img, bounds.x, bounds.y, bounds.width, bounds.height, null)
        overlay?.let { g2.drawImage(it, bounds.x, bounds.y, bounds.width, bounds.height, null) }

        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val mode = layer?.mask?.mode
        (layer as? ImageLayer)?.let { paintLayerFrame(g2, it) }
        if (editsMask && mode != null && mode.isGradient) paintGradientHandles(g2)
        if (editsMask && mode == MaskMode.BEZIER) paintBezier(g2)
        if (editsMask && mode == MaskMode.BRUSH && brush.tool == MaskTool.BRUSH && !spaceDown) mouse?.let { paintBrushCursor(g2, it) }
        flowKey?.let { paintFlow(g2, it) }
        activeHandle?.let { paintHandle(g2, it) }
        pointsKey(layer)?.let { paintPoints(g2, it) }
        selectionOutline()?.let { paintSelectionOutline(g2, it) }
        cropRect?.let { paintCrop(g2, it) }
        g2.dispose()
    }

    /** The crop area: everything outside darkened, a frame with thirds, handles and its size. */
    private fun paintCrop(g: Graphics2D, r: Rectangle2D.Double) {
        val s = cropScreen(r)
        val outside = java.awt.geom.Area(imageBounds()).apply { subtract(java.awt.geom.Area(s)) }
        g.color = Color(0, 0, 0, 150)
        g.fill(outside)
        g.stroke = BasicStroke(1f)
        g.color = Color(255, 255, 255, 90)
        for (k in 1..2) {
            val x = s.x + s.width * k / 3
            val y = s.y + s.height * k / 3
            g.draw(Line2D.Double(x, s.y, x, s.y + s.height))
            g.draw(Line2D.Double(s.x, y, s.x + s.width, y))
        }
        g.color = Color.WHITE
        g.stroke = BasicStroke(1.5f)
        g.draw(s)
        for ((hx, hy) in cropHandles(s)) {
            val h = Rectangle2D.Double(hx - 4, hy - 4, 8.0, 8.0)
            g.color = Color.WHITE
            g.fill(h)
            g.color = Color(0x1E1F22)
            g.draw(h)
        }
        val label = "${r.width.roundToInt()} × ${r.height.roundToInt()} px   ·   Enter: crop   ·   Esc: cancel"
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val fm = g.fontMetrics
        val tx = s.x.toInt() + 4
        val ty = (s.y + s.height).toInt() + fm.ascent + 6
        g.color = Color(0, 0, 0, 170)
        g.fillRect(tx - 4, ty - fm.ascent - 2, fm.stringWidth(label) + 8, fm.height + 4)
        g.color = Color.WHITE
        g.drawString(label, tx, ty)
    }

    private fun cropScreen(r: Rectangle2D.Double) =
        Rectangle2D.Double(originX() + r.x * zoom, originY() + r.y * zoom, r.width * zoom, r.height * zoom)

    /** Corners and edge middles of the crop frame on screen. */
    private fun cropHandles(s: Rectangle2D.Double) = listOf(
        s.x to s.y, s.centerX to s.y, s.x + s.width to s.y, s.x + s.width to s.centerY,
        s.x + s.width to s.y + s.height, s.centerX to s.y + s.height, s.x to s.y + s.height, s.x to s.centerY,
    )

    /** Which edges of the crop frame are under screen point [p]: bits left 1, right 2, top 4, bottom 8; 16 inside, 0 outside. */
    private fun cropPart(p: Point): Int {
        val r = cropRect ?: return 0
        val s = cropScreen(r)
        val near = 7.0
        var edges = 0
        val inY = p.y >= s.y - near && p.y <= s.y + s.height + near
        val inX = p.x >= s.x - near && p.x <= s.x + s.width + near
        if (inY && kotlin.math.abs(p.x - s.x) <= near) edges = edges or 1
        if (inY && kotlin.math.abs(p.x - (s.x + s.width)) <= near) edges = edges or 2
        if (inX && kotlin.math.abs(p.y - s.y) <= near) edges = edges or 4
        if (inX && kotlin.math.abs(p.y - (s.y + s.height)) <= near) edges = edges or 8
        if (edges != 0) return edges
        return if (s.contains(p.x.toDouble(), p.y.toDouble())) 16 else 0
    }

    private fun paintHint(g: Graphics2D) {
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = Color(0x8C8F94)
        g.font = font.deriveFont(15f)
        val lines = listOf("Open an image (Ctrl+O), paste one (Ctrl+V)", "or drag it here")
        val fm = g.fontMetrics
        var y = height / 2 - fm.height * lines.size / 2 + fm.ascent
        for (line in lines) {
            g.drawString(line, (width - fm.stringWidth(line)) / 2, y)
            y += fm.height
        }
    }

    private fun paintChecker(graphics: Graphics2D, r: Rectangle) {
        val clip = r.intersection(graphics.clipBounds ?: r)
        if (clip.isEmpty) return
        val g = graphics.create() as Graphics2D
        g.clip(clip)
        g.color = Color(0xCCCCCC)
        g.fill(clip)
        g.color = Color(0x999999)
        val s = CHECKER
        var y = r.y + (clip.y - r.y) / s * s
        while (y < clip.maxY) {
            var x = r.x + (clip.x - r.x) / s * s
            while (x < clip.maxX) {
                if (((x - r.x) / s + (y - r.y) / s) % 2 == 1) g.fillRect(x, y, s, s)
                x += s
            }
            y += s
        }
        g.dispose()
    }

    /** A point relative to the mask's rectangle on screen. */
    private fun relScreen(x: Double, y: Double) = toScreen(RelPoint(x, y))

    /** A Bézier path on screen (the mask's rectangle may be turned, so every control point is placed on its own). */
    private fun bezierScreenPath(path: com.spielgrund.glitchr.model.BezierPath, close: Boolean): Path2D.Double {
        val p = Path2D.Double()
        val n = path.nodes
        if (n.isEmpty()) return p
        val first = relScreen(n[0].x, n[0].y)
        p.moveTo(first.x, first.y)
        fun seg(a: com.spielgrund.glitchr.model.BezierNode, b: com.spielgrund.glitchr.model.BezierNode) {
            val c1 = relScreen(a.outX, a.outY); val c2 = relScreen(b.inX, b.inY); val e = relScreen(b.x, b.y)
            p.curveTo(c1.x, c1.y, c2.x, c2.y, e.x, e.y)
        }
        for (i in 1 until n.size) seg(n[i - 1], n[i])
        if (close && n.size >= 2) { seg(n.last(), n[0]); p.closePath() }
        return p
    }

    /** The Bézier paths: their outlines, their points (squares), and the handles of the path being edited. */
    private fun paintBezier(g: Graphics2D) {
        val mask = layer?.mask ?: return
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        mask.paths.forEachIndexed { pi, path ->
            val selected = pi == mask.selectedPath
            val shape = bezierScreenPath(path, path.closed)
            g.stroke = BasicStroke(3f)
            g.color = Color(0, 0, 0, 150)
            g.draw(shape)
            g.stroke = if (path.subtract) BasicStroke(1.5f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 10f, floatArrayOf(5f, 4f), 0f) else BasicStroke(1.5f)
            g.color = if (selected) Color(0xFF9A1F) else Color.WHITE
            g.draw(shape)
            // the handles of the path being edited
            if (selected) for (n in path.nodes) {
                if (n.isCorner) continue
                val a = relScreen(n.x, n.y)
                for ((hx, hy) in listOf(n.inX to n.inY, n.outX to n.outY)) {
                    val hp = relScreen(hx, hy)
                    g.stroke = BasicStroke(1f)
                    g.color = Color(255, 255, 255, 200)
                    g.draw(Line2D.Double(a, hp))
                    g.color = Color(0, 0, 0, 170)
                    g.fill(Ellipse2D.Double(hp.x - 4, hp.y - 4, 8.0, 8.0))
                    g.color = Color.WHITE
                    g.fill(Ellipse2D.Double(hp.x - 2.5, hp.y - 2.5, 5.0, 5.0))
                }
            }
            path.nodes.forEachIndexed { ni, n ->
                val a = relScreen(n.x, n.y)
                val s = if (selected && ni == mask.selectedNode) 5.0 else 4.0
                val r = java.awt.geom.Rectangle2D.Double(a.x - s, a.y - s, 2 * s, 2 * s)
                g.color = Color(0, 0, 0, 180)
                g.fill(java.awt.geom.Rectangle2D.Double(a.x - s - 1, a.y - s - 1, 2 * s + 2, 2 * s + 2))
                g.color = when {
                    selected && ni == mask.selectedNode -> Color(0xFF9A1F)
                    selected -> Color.WHITE
                    else -> Color(200, 200, 200)
                }
                g.fill(r)
                // the start of an open path: a ring, click it to close the path
                if (selected && ni == 0 && !path.closed && path.nodes.size >= 2) {
                    g.stroke = BasicStroke(1.5f)
                    g.color = Color(0xFF9A1F)
                    g.draw(Ellipse2D.Double(a.x - 9, a.y - 9, 18.0, 18.0))
                }
            }
        }
    }

    /** A Bézier mouse press: picks a handle or point, closes a path, or sets a new point. */
    private fun bezierPress(e: MouseEvent) {
        val mask = layer?.mask ?: return
        val paths = mask.paths.toMutableList()
        val rel = toRel(e.point)
        fun near(x: Double, y: Double) = relScreen(x, y).distance(e.point.x.toDouble(), e.point.y.toDouble()) <= 7
        // a handle of the path being edited
        paths.getOrNull(mask.selectedPath)?.nodes?.forEachIndexed { ni, n ->
            if (n.isCorner || !SwingUtilities.isLeftMouseButton(e)) return@forEachIndexed
            if (near(n.outX, n.outY)) { mask.selectedNode = ni; drag = BezierHandle(mask.selectedPath, ni, true, !e.isAltDown); return }
            if (near(n.inX, n.inY)) { mask.selectedNode = ni; drag = BezierHandle(mask.selectedPath, ni, false, !e.isAltDown); return }
        }
        // a point: delete (right), close the open path (its start), corner/smooth (Alt), or move it
        for (pi in paths.indices.reversed()) {
            val path = paths[pi]
            val ni = path.nodes.indexOfFirst { near(it.x, it.y) }
            if (ni < 0) continue
            when {
                SwingUtilities.isRightMouseButton(e) -> {
                    val nodes = path.nodes.toMutableList().apply { removeAt(ni) }
                    if (nodes.isEmpty()) { paths.removeAt(pi); mask.selectedPath = -1; mask.selectedNode = -1 }
                    else { paths[pi] = path.copy(nodes = nodes, closed = path.closed && nodes.size >= 3); mask.selectedPath = pi; mask.selectedNode = min(ni, nodes.size - 1) }
                }
                pi == mask.selectedPath && ni == 0 && !path.closed && path.nodes.size >= 2 && SwingUtilities.isLeftMouseButton(e) && !e.isAltDown -> {
                    paths[pi] = path.copy(closed = true)
                    mask.selectedNode = 0
                }
                e.isAltDown -> {
                    val n = path.nodes[ni]
                    val nodes = path.nodes.toMutableList()
                    nodes[ni] = if (!n.isCorner) com.spielgrund.glitchr.model.BezierNode(n.x, n.y) else {
                        // smooth: handles along the line from the previous point to the next
                        val prev = path.nodes[if (ni > 0) ni - 1 else path.nodes.size - 1]
                        val next = path.nodes[(ni + 1) % path.nodes.size]
                        val dx = (next.x - prev.x) / 4; val dy = (next.y - prev.y) / 4
                        com.spielgrund.glitchr.model.BezierNode(n.x, n.y, n.x - dx, n.y - dy, n.x + dx, n.y + dy)
                    }
                    paths[pi] = path.copy(nodes = nodes)
                    mask.selectedPath = pi; mask.selectedNode = ni
                }
                else -> {
                    mask.selectedPath = pi; mask.selectedNode = ni
                    drag = BezierMove(pi, ni, rel)
                }
            }
            mask.paths = paths
            refreshOverlay()
            onMaskEdited()
            return
        }
        if (!SwingUtilities.isLeftMouseButton(e)) return
        // empty space: a new point at the end of the open path being edited, or the first of a new path
        val node = com.spielgrund.glitchr.model.BezierNode(rel.x, rel.y)
        val current = paths.getOrNull(mask.selectedPath)
        if (current != null && !current.closed) {
            paths[mask.selectedPath] = current.copy(nodes = current.nodes + node)
        } else {
            paths.add(com.spielgrund.glitchr.model.BezierPath(listOf(node)))
            mask.selectedPath = paths.size - 1
        }
        mask.selectedNode = paths[mask.selectedPath].nodes.size - 1
        mask.paths = paths
        drag = BezierPull(mask.selectedPath, mask.selectedNode)
        refreshOverlay()
        onMaskEdited()
    }

    /** A Bézier drag: the point, handle or new handles follow the mouse. */
    private fun bezierDrag(d: Drag, e: MouseEvent) {
        val mask = layer?.mask ?: return
        val paths = mask.paths.toMutableList()
        val rel = toRel(e.point)
        fun change(pi: Int, ni: Int, f: (com.spielgrund.glitchr.model.BezierNode) -> com.spielgrund.glitchr.model.BezierNode) {
            val path = paths.getOrNull(pi) ?: return
            if (ni !in path.nodes.indices) return
            paths[pi] = path.copy(nodes = path.nodes.toMutableList().apply { this[ni] = f(this[ni]) })
        }
        when (d) {
            is BezierMove -> { change(d.path, d.node) { it.moved(rel.x - d.last.x, rel.y - d.last.y) }; d.last = rel }
            is BezierHandle -> change(d.path, d.node) { n ->
                val mx = 2 * n.x - rel.x; val my = 2 * n.y - rel.y
                if (d.out) n.copy(outX = rel.x, outY = rel.y, inX = if (d.mirror) mx else n.inX, inY = if (d.mirror) my else n.inY)
                else n.copy(inX = rel.x, inY = rel.y, outX = if (d.mirror) mx else n.outX, outY = if (d.mirror) my else n.outY)
            }
            is BezierPull -> change(d.path, d.node) { n -> n.copy(outX = rel.x, outY = rel.y, inX = 2 * n.x - rel.x, inY = 2 * n.y - rel.y) }
            else -> return
        }
        mask.paths = paths
        refreshOverlay()
        onMaskEdited()
    }

    /** Bézier keys: Enter closes the open path, Escape finishes it, Delete removes the selected point. */
    private fun bezierKey(code: Int): Boolean {
        val mask = layer?.mask ?: return false
        if (!editsMask || mask.mode != MaskMode.BEZIER) return false
        val paths = mask.paths.toMutableList()
        val path = paths.getOrNull(mask.selectedPath)
        when (code) {
            KeyEvent.VK_ENTER -> { if (path == null) return false; if (path.nodes.size >= 3) paths[mask.selectedPath] = path.copy(closed = true) else { mask.selectedPath = -1; mask.selectedNode = -1 } }
            KeyEvent.VK_ESCAPE -> { if (path == null) return false; mask.selectedPath = -1; mask.selectedNode = -1 }
            KeyEvent.VK_DELETE, KeyEvent.VK_BACK_SPACE -> {
                if (path == null || mask.selectedNode !in path.nodes.indices) return false
                val nodes = path.nodes.toMutableList().apply { removeAt(mask.selectedNode) }
                if (nodes.isEmpty()) { paths.removeAt(mask.selectedPath); mask.selectedPath = -1; mask.selectedNode = -1 }
                else { paths[mask.selectedPath] = path.copy(nodes = nodes, closed = path.closed && nodes.size >= 3); mask.selectedNode = min(mask.selectedNode, nodes.size - 1) }
            }
            else -> return false
        }
        mask.paths = paths
        refreshOverlay()
        onMaskEdited()
        repaint()
        return true
    }

    private fun paintGradientHandles(g: Graphics2D) {
        val mask = layer!!.mask
        val a = toScreen(mask.handleA)
        val b = toScreen(mask.handleB)
        fun outlined(shape: java.awt.Shape, fill: Color? = null) {
            fill?.let { g.color = it; g.fill(shape) }
            g.stroke = BasicStroke(3f)
            g.color = Color(0, 0, 0, 160)
            g.draw(shape)
            g.stroke = BasicStroke(1.5f)
            g.color = Color.WHITE
            g.draw(shape)
        }
        if (mask.mode == MaskMode.RADIAL) {
            val r = a.distance(b)
            outlined(Ellipse2D.Double(a.x - r, a.y - r, 2 * r, 2 * r))
        }
        outlined(Line2D.Double(a, b))
        val s = HANDLE.toDouble()
        outlined(Ellipse2D.Double(a.x - s, a.y - s, 2 * s, 2 * s), Color.WHITE)
        outlined(Ellipse2D.Double(b.x - s, b.y - s, 2 * s, 2 * s), Color.BLACK)
    }

    /** The drawn flow strokes as arrows, and the stroke being drawn. */
    /** The effect's handle: a ring where the point lies, joined to the canvas middle. */
    /** The layer's points: small rings, the selected one larger with a cross. */
    private fun paintPoints(g: Graphics2D, key: String) {
        val img = image ?: return
        val l = layer as? com.spielgrund.glitchr.model.ParamLayer ?: return
        val points = shownPoints(l, key)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        // posing: a thin line back to where each pin rests
        if (posing(l, key) != null) {
            val rest = com.spielgrund.glitchr.effects.PointList.parse(l.texts[key] ?: "")
            rest.forEachIndexed { i, r ->
                val p = points.getOrNull(i) ?: return@forEachIndexed
                val rx = originX() + r.x * img.width * zoom; val ry = originY() + r.y * img.height * zoom
                val px = originX() + p.x * img.width * zoom; val py = originY() + p.y * img.height * zoom
                for ((color, width) in listOf(Color(0, 0, 0, 120) to 2.5f, Color(255, 255, 255, 170) to 1f)) {
                    g.color = color
                    g.stroke = BasicStroke(width, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 10f, floatArrayOf(4f, 4f), 0f)
                    g.draw(java.awt.geom.Line2D.Double(rx, ry, px, py))
                    g.fill(Ellipse2D.Double(rx - 1.5, ry - 1.5, 3.0, 3.0))
                }
            }
        }
        points.forEachIndexed { i, p ->
            val sx = originX() + p.x * img.width * zoom
            val sy = originY() + p.y * img.height * zoom
            val selected = i == selectedPoint
            val r = if (selected) 9.0 else 5.0
            for ((color, width) in listOf(Color(0, 0, 0, 170) to 3.5f, (if (selected) Color(0xFF9A1F) else Color.WHITE) to 1.8f)) {
                g.color = color
                g.stroke = BasicStroke(width)
                g.draw(Ellipse2D.Double(sx - r, sy - r, 2 * r, 2 * r))
                if (selected) {
                    g.draw(java.awt.geom.Line2D.Double(sx - r - 5, sy, sx - r + 3, sy))
                    g.draw(java.awt.geom.Line2D.Double(sx + r - 3, sy, sx + r + 5, sy))
                    g.draw(java.awt.geom.Line2D.Double(sx, sy - r - 5, sx, sy - r + 3))
                    g.draw(java.awt.geom.Line2D.Double(sx, sy + r - 3, sx, sy + r + 5))
                }
            }
        }
    }

    private fun paintHandle(g: Graphics2D, h: com.spielgrund.glitchr.effects.CanvasHandle) {
        val img = image ?: return
        val l = layer as? com.spielgrund.glitchr.model.ParamLayer ?: return
        val cx = originX() + img.width / 2.0 * zoom
        val cy = originY() + img.height / 2.0 * zoom
        val px = cx + (l.values[h.xKey] ?: 0) / handleStep(l, h, h.xKey) * zoom
        val py = cy + (l.values[h.yKey] ?: 0) / handleStep(l, h, h.yKey) * zoom
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        for ((color, width) in listOf(Color(0, 0, 0, 160) to 3f, Color.WHITE to 1.5f)) {
            g.color = color
            g.stroke = BasicStroke(width)
            g.draw(java.awt.geom.Line2D.Double(cx, cy, px, py))
            g.draw(Ellipse2D.Double(px - HANDLE - 2, py - HANDLE - 2, 2.0 * (HANDLE + 2), 2.0 * (HANDLE + 2)))
            g.draw(Ellipse2D.Double(cx - 2.5, cy - 2.5, 5.0, 5.0))
        }
    }

    private fun paintFlow(g: Graphics2D, key: String) {
        val img = image ?: return
        val l = layer as? com.spielgrund.glitchr.model.ParamLayer ?: return
        val drawn = if (showFlow) FlowStrokes.parse(l.texts[key] ?: "") else emptyList()
        val strokes = drawn.map { stroke ->
            stroke.map { Point2D.Double(originX() + it.x * img.width * zoom, originY() + it.y * img.height * zoom) }
        }.toMutableList()
        (drag as? FlowDraw)?.let { d ->
            if (d.points.size >= 2) strokes.add(d.points.map { Point2D.Double(originX() + it.x * zoom, originY() + it.y * zoom) })
        }
        for (stroke in strokes) {
            val path = Path2D.Double()
            path.moveTo(stroke[0].x, stroke[0].y)
            for (p in stroke.drop(1)) path.lineTo(p.x, p.y)
            // arrow heads along the stroke and at its end
            var travelled = 0.0
            for (i in 1 until stroke.size) {
                travelled += stroke[i].distance(stroke[i - 1])
                if (travelled >= 70 || i == stroke.size - 1) {
                    travelled = 0.0
                    val a = stroke[i]
                    val b = stroke[i - 1]
                    val len = a.distance(b).coerceAtLeast(1e-6)
                    val ux = (a.x - b.x) / len
                    val uy = (a.y - b.y) / len
                    path.moveTo(a.x - ux * 9 - uy * 5, a.y - uy * 9 + ux * 5)
                    path.lineTo(a.x, a.y)
                    path.lineTo(a.x - ux * 9 + uy * 5, a.y - uy * 9 - ux * 5)
                }
            }
            g.stroke = BasicStroke(3.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.color = Color(0, 0, 0, 150)
            g.draw(path)
            g.stroke = BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.color = Color(0x7CE0FF)
            g.draw(path)
        }
        if (drag is FlowErase || (drag == null && eraseHeld)) mouse?.let { p ->
            val r = ERASE_RADIUS.toDouble()
            g.stroke = BasicStroke(1f)
            g.color = Color.WHITE
            g.draw(Ellipse2D.Double(p.x - r, p.y - r, 2 * r, 2 * r))
        }
        // the brush that pushes (Ctrl + left) or smooths (Ctrl + right) the arrows
        if (drag is FlowPush || drag is FlowSmooth || (drag == null && brushHeld)) mouse?.let { p ->
            val r = flowBrush.toDouble()
            g.stroke = BasicStroke(1.5f)
            g.color = Color(0, 0, 0, 150)
            g.draw(Ellipse2D.Double(p.x - r, p.y - r, 2 * r, 2 * r))
            g.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 3f), 0f)
            g.color = Color(0x7CE0FF)
            g.draw(Ellipse2D.Double(p.x - r, p.y - r, 2 * r, 2 * r))
        }
    }

    /** Whether Alt is held (erasing flow strokes). */
    private var eraseHeld = false

    /** Whether Ctrl is held (the brush that pushes and smooths flow strokes). */
    private var brushHeld = false

    /** Radius of that brush, in screen pixels; Alt + mouse wheel changes it. */
    private var flowBrush = 40

    /** Pushes (by [dx], [dy] canvas pixels, around [at]) or smooths the flow strokes under the brush. */
    private fun brushFlow(key: String, at: Point2D.Double, dx: Double, dy: Double, smooth: Boolean) {
        val img = image ?: return
        val l = layer as? com.spielgrund.glitchr.model.ParamLayer ?: return
        val strokes = FlowStrokes.parse(l.texts[key] ?: "")
        if (strokes.isEmpty()) return
        val r = flowBrush / zoom
        val changed = if (smooth) FlowStrokes.smooth(strokes, img.width, img.height, at.x, at.y, r, 0.5)
        else FlowStrokes.push(strokes, img.width, img.height, at.x, at.y, r, dx, dy, 6 / zoom)
        l.texts[key] = FlowStrokes.format(changed)
        onFlowEdited(false)
    }

    /** Removes the flow strokes passing within [ERASE_RADIUS] screen pixels of [p]. */
    private fun eraseFlow(p: Point, key: String) {
        val img = image ?: return
        val l = layer as? com.spielgrund.glitchr.model.ParamLayer ?: return
        val strokes = FlowStrokes.parse(l.texts[key] ?: "")
        val r = ERASE_RADIUS / zoom
        val i = toImage(p)
        val kept = strokes.filter { stroke ->
            stroke.zipWithNext().none { (a, b) ->
                Line2D.ptSegDist(a.x * img.width, a.y * img.height, b.x * img.width, b.y * img.height, i.x, i.y) <= r
            }
        }
        if (kept.size != strokes.size) {
            l.texts[key] = FlowStrokes.format(kept)
            onFlowEdited(false)
        }
    }

    /** Frame of the selected image layer (turned with it) with its four scale handles. */
    private fun paintLayerFrame(g: Graphics2D, layer: ImageLayer) {
        val corners = screenCorners(layer)
        val r = Path2D.Double().apply {
            moveTo(corners[0].x, corners[0].y)
            for (c in corners.drop(1)) lineTo(c.x, c.y)
            closePath()
        }
        g.stroke = BasicStroke(1f)
        g.color = Color(0, 0, 0, 160)
        g.draw(r)
        g.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(4f, 4f), 0f)
        g.color = Color(0x4DA3FF)
        g.draw(r)
        g.stroke = BasicStroke(1f)
        for (c in corners) {
            val box = Rectangle2D.Double(c.x - HANDLE, c.y - HANDLE, 2.0 * HANDLE, 2.0 * HANDLE)
            g.color = Color.WHITE
            g.fill(box)
            g.color = Color(0x4DA3FF)
            g.draw(box)
        }
    }

    /** The placed picture's corners on the canvas: top-left, top-right, bottom-right, bottom-left (before turning). */
    private fun canvasCorners(layer: ImageLayer): List<Point2D.Double> {
        val t = layer.toCanvas()
        val w = layer.image.width.toDouble()
        val h = layer.image.height.toDouble()
        return listOf(0.0 to 0.0, w to 0.0, w to h, 0.0 to h).map { (x, y) ->
            Point2D.Double().also { t.transform(Point2D.Double(x, y), it) }
        }
    }

    private fun screenCorners(layer: ImageLayer) =
        canvasCorners(layer).map { Point2D.Double(originX() + it.x * zoom, originY() + it.y * zoom) }

    /** Index of the scale handle under [p], or null. */
    private fun cornerAt(layer: ImageLayer, p: Point): Int? =
        screenCorners(layer).indexOfFirst { hypot(it.x - p.x, it.y - p.y) <= HANDLE + 4 }.takeIf { it >= 0 }

    /** Whether dragging moves/scales the selected image layer instead of editing its mask. */
    private fun transforms(e: java.awt.event.InputEvent): ImageLayer? {
        val l = layer as? ImageLayer ?: return null
        return l.takeIf { !editsMask || e.isControlDown }
    }

    /** Outline of the selection being drawn, in screen coordinates. */
    private fun selectionOutline(): Shape? {
        val shape = when (val d = drag) {
            is ShapeDrag -> d.shape()
            is LassoDrag -> d.path
            else -> return null
        }
        return AffineTransform(zoom, 0.0, 0.0, zoom, originX(), originY()).createTransformedShape(shape)
    }

    private fun paintSelectionOutline(g: Graphics2D, outline: Shape) {
        g.stroke = BasicStroke(1f)
        g.color = Color.BLACK
        g.draw(outline)
        g.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, floatArrayOf(5f, 5f), 0f)
        g.color = Color.WHITE
        g.draw(outline)
    }

    private fun paintBrushCursor(g: Graphics2D, p: Point) {
        val r = brush.size / 2.0 * zoom
        val inner = r * brush.hardness / 100.0
        g.stroke = BasicStroke(1f)
        for ((radius, color) in listOf(r to Color.WHITE, inner to Color(255, 255, 255, 110))) {
            if (radius < 1) continue
            val circle = Ellipse2D.Double(p.x - radius, p.y - radius, 2 * radius, 2 * radius)
            g.color = Color(0, 0, 0, 140)
            g.draw(Ellipse2D.Double(p.x - radius - 1, p.y - radius - 1, 2 * radius + 2, 2 * radius + 2))
            g.color = color
            g.draw(circle)
        }
    }

    // ---------------------------------------------------------------- coordinates

    private fun originX() = max(MARGIN.toDouble(), (width - (image?.width ?: 0) * zoom) / 2) + panX
    private fun originY() = max(MARGIN.toDouble(), (height - (image?.height ?: 0) * zoom) / 2) + panY

    /** How far the picture was moved freely with the middle mouse button or space, beyond scrolling (screen pixels). */
    private var panX = 0.0
    private var panY = 0.0

    /** Shows the whole picture, centred again. */
    fun fit() {
        panX = 0.0
        panY = 0.0
        setZoom(fitZoom())
    }

    private fun imageBounds(): Rectangle {
        val img = image ?: return Rectangle()
        return Rectangle(originX().toInt(), originY().toInt(), ceil(img.width * zoom).toInt(), ceil(img.height * zoom).toInt())
    }

    private fun toImage(p: Point) = Point2D.Double((p.x - originX()) / zoom, (p.y - originY()) / zoom)

    /** The canvas rectangle the active mask spans (the whole canvas for layers without picture). */
    private fun maskSpace(): MaskSpace = maskTarget()?.space ?: image!!.let { MaskSpace.canvas(it.width, it.height) }

    /** A gradient point (relative to the mask's rectangle, which may be turned) on screen. */
    private fun toScreen(r: RelPoint): Point2D.Double {
        val s = maskSpace()
        val c = s.toCanvas(r.x * s.width, r.y * s.height)
        return Point2D.Double(originX() + c.x * zoom, originY() + c.y * zoom)
    }

    private fun toRel(p: Point): RelPoint {
        val s = maskSpace()
        val i = toImage(p)
        val local = DoubleArray(2)
        s.toLocal(i.x, i.y, local)
        return RelPoint(local[0] / s.width, local[1] / s.height)
    }

    /** Canvas pixels → pixels of the painted mask (through the picture's turn). */
    private fun toMask(p: Point2D.Double, t: MaskTarget): Point2D.Double {
        val local = DoubleArray(2)
        t.space.toLocal(p.x, p.y, local)
        return Point2D.Double(local[0] * t.width / t.space.width, local[1] * t.height / t.space.height)
    }

    /** Painted-mask pixels → the canvas rectangle they cover (for redrawing the overlay). */
    private fun toCanvas(r: Rectangle, t: MaskTarget): Rectangle {
        val sx = t.space.width / t.width
        val sy = t.space.height / t.height
        val corners = listOf(r.x to r.y, r.x + r.width to r.y, r.x to r.y + r.height, r.x + r.width to r.y + r.height)
            .map { (x, y) -> t.space.toCanvas(x * sx, y * sy) }
        val x0 = floor(corners.minOf { it.x }).toInt()
        val y0 = floor(corners.minOf { it.y }).toInt()
        val x1 = ceil(corners.maxOf { it.x }).toInt()
        val y1 = ceil(corners.maxOf { it.y }).toInt()
        return Rectangle(x0 - 1, y0 - 1, x1 - x0 + 2, y1 - y0 + 2)
    }

    // ---------------------------------------------------------------- mouse

    private sealed interface Drag
    /** Panning: [last] is the previous mouse position on screen. */
    private class Pan(var last: Point) : Drag

    /** Changing the crop frame: [part] as in [cropPart] (0 = a new frame from [start]), from the frame [from]. */
    private class CropDrag(val part: Int, val start: Point2D.Double, val from: Rectangle2D.Double) : Drag
    private class Paint(var last: Point2D.Double, val erase: Boolean) : Drag
    private class MoveHandle(val first: Boolean) : Drag

    /** Rectangle or ellipse selection from [start] to [end] (image pixels). */
    private class ShapeDrag(val start: Point2D.Double, var end: Point2D.Double, val ellipse: Boolean, val subtract: Boolean) : Drag {
        fun shape(): Shape {
            val x = min(start.x, end.x)
            val y = min(start.y, end.y)
            val w = kotlin.math.abs(end.x - start.x)
            val h = kotlin.math.abs(end.y - start.y)
            return if (ellipse) Ellipse2D.Double(x, y, w, h) else Rectangle2D.Double(x, y, w, h)
        }
    }

    private class LassoDrag(val path: Path2D.Double, val subtract: Boolean) : Drag

    /** A flow stroke being drawn, in canvas pixels. */
    private class FlowDraw(val key: String, val points: MutableList<Point2D.Double>) : Drag
    private class FlowErase(val key: String) : Drag
    private class FlowPush(val key: String, var last: Point2D.Double) : Drag
    private class FlowSmooth(val key: String) : Drag

    private class MoveLayer(val layer: ImageLayer, val start: Point2D.Double, val x: Double, val y: Double) : Drag

    /** Moving the effect's handle from [start] (canvas pixels), where it stood at ([x], [y]). */
    /** Moving the point [index] of the layer's points [key]. */
    private class MovePoint(val key: String, val index: Int) : Drag
    /** Bézier: an anchor dragged (its handles along), a handle dragged ([mirror]: the other one opposite), or a new point's handles pulled out. */
    private class BezierMove(val path: Int, val node: Int, var last: RelPoint) : Drag
    private class BezierHandle(val path: Int, val node: Int, val out: Boolean, val mirror: Boolean) : Drag
    private class BezierPull(val path: Int, val node: Int) : Drag

    private class MoveHandlePoint(val handle: com.spielgrund.glitchr.effects.CanvasHandle, val start: Point2D.Double, val x: Int, val y: Int) : Drag

    /** Scaling at [corner] (see [canvasCorners]); the opposite corner [anchor] stays in place. */
    private class ScaleLayer(val layer: ImageLayer, val corner: Int, val anchor: Point2D.Double) : Drag

    /** Turning around the picture's middle ([cx], [cy]), from the mouse angle [startAngle] and the turn [startRotation]. */
    private class RotateLayer(
        val layer: ImageLayer, val cx: Double, val cy: Double, val startAngle: Double, val startRotation: Double,
    ) : Drag

    /** Merges a selection (in painted-mask pixels) into the active layer's painted mask. */
    /**
     * The magic wand at canvas point [p]: selects similar colors (taking them away with
     * [subtract]). Clicking the same color again widens the tolerance step by step, from the
     * mask as it was before the first click; a click on another color starts afresh.
     */
    private fun wand(p: Point2D.Double, subtract: Boolean) {
        val t = maskTarget() ?: return
        val pixels = t.image ?: return
        val mask = layer?.mask ?: return
        val m = toMask(p, t)
        val x = floor(m.x).toInt()
        val y = floor(m.y).toInt()
        if (x !in 0 until pixels.width || y !in 0 until pixels.height) return
        val color = pixels[x, y]
        mask.ensurePainted(t.width, t.height)
        val mode = if (subtract) 2 else 1
        val last = brush.lastSelection
        fun close(a: Int, b: Int) = listOf(16, 8, 0).all { kotlin.math.abs((a shr it and 0xFF) - (b shr it and 0xFF)) <= 6 }
        val op = if (last != null && last.wand && last.mask === mask && last.mode == mode && close(last.seedColor, color)) {
            last.tolerance = min(255, last.tolerance + 16)
            last
        } else {
            val contiguous = brush.contiguous
            val gradients = brush.gradients
            SelectionOp(mask, mask.painted?.copyOf(), t.width, t.height, mode, true, brush.tolerance, color) { tolerance ->
                val values = FloatArray(t.width * t.height)
                Selection.similarColor(pixels, x, y, tolerance, contiguous, 0, gradients)?.let { patch ->
                    val r = patch.rect
                    for (yy in 0 until r.height) for (xx in 0 until r.width) {
                        val tx = r.x + xx
                        val ty = r.y + yy
                        if (tx in 0 until t.width && ty in 0 until t.height) {
                            values[ty * t.width + tx] = (patch.data[yy * r.width + xx].toInt() and 0xFF) / 255f
                        }
                    }
                }
                values
            }.also {
                it.feather = (brush.feather * t.width / t.space.width).roundToInt()
                brush.lastSelection = it
            }
        }
        op.apply()
        refreshOverlay()
        onMaskEdited()
    }

    private fun applySelection(patch: MaskPatch?, subtract: Boolean) {
        val t = maskTarget() ?: return
        val mask = layer?.mask ?: return
        if (patch == null) return
        mask.ensurePainted(t.width, t.height)
        mask.applyPatch(patch, subtract)?.let { refreshOverlay(toCanvas(it, t)) }
        onMaskEdited()
    }

    /** A selection shape drawn in canvas pixels, rasterized into the painted mask. */
    private fun applyShape(shape: Shape, subtract: Boolean) {
        val t = maskTarget() ?: return
        val sx = t.width / t.space.width
        val toMask = AffineTransform().apply {
            scale(sx, t.height / t.space.height)
            concatenate(t.space.canvasToLocal())
        }
        val feather = (brush.feather * sx).roundToInt()
        applySelection(Selection.shape(toMask.createTransformedShape(shape), t.width, t.height, feather), subtract)
    }

    private fun updateCursor(p: Point?) {
        val mode = layer?.mask?.mode
        cursor = when {
            image == null -> Cursor.getDefaultCursor()
            spaceDown || drag is Pan -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
            cropRect != null -> when ((drag as? CropDrag)?.part ?: p?.let(::cropPart) ?: 0) {
                16 -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                1, 2 -> Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)
                4, 8 -> Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)
                5, 10 -> Cursor.getPredefinedCursor(Cursor.NW_RESIZE_CURSOR)
                6, 9 -> Cursor.getPredefinedCursor(Cursor.NE_RESIZE_CURSOR)
                else -> Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)
            }
            imageLayerCursor(p) != null -> imageLayerCursor(p)
            flowKey != null -> Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)
            activeHandle != null -> Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
            mode == MaskMode.BRUSH -> Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)
            mode == MaskMode.BEZIER -> Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)
            mode != null && mode.isGradient && p != null && handleAt(p) != null -> Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            mode != null && mode.isGradient -> Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)
            else -> Cursor.getDefaultCursor()
        }
        repaint()
    }

    /** Move or resize cursor when the selected image layer would be transformed (mask off). */
    private fun imageLayerCursor(p: Point?): Cursor? {
        val l = layer as? ImageLayer ?: return null
        if (editsMask && drag !is MoveLayer && drag !is ScaleLayer && drag !is RotateLayer) return null
        if (drag is RotateLayer) return Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        val corner = (drag as? ScaleLayer)?.corner ?: p?.let { cornerAt(l, it) }
        return Cursor.getPredefinedCursor(
            when (corner) {
                0 -> Cursor.NW_RESIZE_CURSOR
                1 -> Cursor.NE_RESIZE_CURSOR
                2 -> Cursor.SE_RESIZE_CURSOR
                3 -> Cursor.SW_RESIZE_CURSOR
                else -> Cursor.MOVE_CURSOR
            },
        )
    }

    /** true = handle A, false = handle B, null = none under [p]. */
    private fun handleAt(p: Point): Boolean? {
        val mask = layer?.mask ?: return null
        if (!mask.mode.isGradient || image == null) return null
        val b = toScreen(mask.handleB)
        if (hypot(b.x - p.x, b.y - p.y) <= HANDLE + 4) return false
        val a = toScreen(mask.handleA)
        if (hypot(a.x - p.x, a.y - p.y) <= HANDLE + 4) return true
        return null
    }

    /** Paints from [from] to [to] (canvas pixels); the brush size stays in canvas pixels however the mask is scaled. */
    private fun paintStroke(canvasFrom: Point2D.Double, canvasTo: Point2D.Double, erase: Boolean) {
        val t = maskTarget() ?: return
        val mask = layer?.mask ?: return
        mask.ensurePainted(t.width, t.height)
        val from = toMask(canvasFrom, t)
        val to = toMask(canvasTo, t)
        val radius = brush.size / 2.0 * t.width / t.space.width
        val spacing = max(1.0, radius * 0.2)
        val dist = from.distance(to)
        val steps = max(1, ceil(dist / spacing).toInt())
        var dirty: Rectangle? = null
        for (s in 1..steps) {
            val t = s.toDouble() / steps
            val x = from.x + (to.x - from.x) * t
            val y = from.y + (to.y - from.y) * t
            val r = mask.dab(x, y, radius, brush.hardness / 100f, brush.strength / 100f, erase) ?: continue
            dirty = dirty?.union(r) ?: r
        }
        dirty?.let { refreshOverlay(toCanvas(it, t)) }
        onMaskEdited()
    }

    private inner class Mouse : MouseAdapter() {
        override fun mousePressed(e: MouseEvent) {
            requestFocusInWindow()
            if (image == null) return
            val viewport = parent as? JViewport
            if (SwingUtilities.isMiddleMouseButton(e) || spaceDown) {
                drag = Pan(e.locationOnScreen)
                updateCursor(e.point)
                return
            }
            cropRect?.let { r ->
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val part = cropPart(e.point)
                if (e.clickCount == 2 && part == 16) {
                    onCropFinish(true)
                    return
                }
                drag = CropDrag(part, toImage(e.point), r.clone() as Rectangle2D.Double)
                return
            }
            transforms(e)?.let { l ->
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val corner = cornerAt(l, e.point)
                drag = when {
                    corner == null -> MoveLayer(l, toImage(e.point), l.x, l.y)
                    e.isShiftDown -> {
                        val b = l.bounds
                        val p = toImage(e.point)
                        RotateLayer(l, b.centerX, b.centerY, kotlin.math.atan2(p.y - b.centerY, p.x - b.centerX), l.rotation)
                    }
                    // the opposite corner stays where it is
                    else -> ScaleLayer(l, corner, canvasCorners(l)[(corner + 2) % 4])
                }
                return
            }
            // a point of the layer's list near the mouse: picked and dragged
            pointsKey(layer)?.let { key ->
                val l = layer as? com.spielgrund.glitchr.model.ParamLayer ?: return@let
                val img = image ?: return@let
                if (!SwingUtilities.isLeftMouseButton(e) || e.isAltDown) return@let
                val points = shownPoints(l, key)
                var nearest = -1
                var best = 12.0
                points.forEachIndexed { i, p ->
                    val d = Point2D.distance(originX() + p.x * img.width * zoom, originY() + p.y * img.height * zoom, e.x.toDouble(), e.y.toDouble())
                    if (d <= best) { best = d; nearest = i }
                }
                if (nearest >= 0) {
                    selectedPoint = nearest
                    // posing: its sliders come up in the settings
                    posing(l, key)?.pointChoiceKey?.let { choice ->
                        if (posing(l, key)?.offsetKeys(nearest) != null && l.values[choice] != nearest) { l.values[choice] = nearest; onHandleEdited(true) }
                    }
                    drag = MovePoint(key, nearest)
                    return
                }
            }
            activeHandle?.let { h ->
                val l = layer as? com.spielgrund.glitchr.model.ParamLayer ?: return
                if (SwingUtilities.isLeftMouseButton(e)) drag = MoveHandlePoint(h, toImage(e.point), l.values[h.xKey] ?: 0, l.values[h.yKey] ?: 0)
                return
            }
            flowKey?.let { key ->
                if (e.isControlDown) {
                    // Ctrl: the brush - left pushes the arrows along, right smooths them
                    val p = toImage(e.point)
                    if (SwingUtilities.isRightMouseButton(e)) {
                        drag = FlowSmooth(key)
                        brushFlow(key, p, 0.0, 0.0, true)
                    } else if (SwingUtilities.isLeftMouseButton(e)) drag = FlowPush(key, p)
                    repaint()
                } else if (SwingUtilities.isRightMouseButton(e) || e.isAltDown) {
                    drag = FlowErase(key)
                    eraseFlow(e.point, key)
                } else if (SwingUtilities.isLeftMouseButton(e)) {
                    drag = FlowDraw(key, mutableListOf(toImage(e.point)))
                }
                return
            }
            val mask = layer?.mask ?: return
            // any other edit of the mask ends the refinable selection
            if (!(mask.mode == MaskMode.BRUSH && brush.tool == MaskTool.WAND)) brush.lastSelection = null
            when {
                mask.mode == MaskMode.BRUSH -> {
                    val erase = SwingUtilities.isRightMouseButton(e) || e.isAltDown
                    val p = toImage(e.point)
                    when (brush.tool) {
                        MaskTool.BRUSH -> {
                            drag = Paint(p, erase)
                            paintStroke(p, p, erase)
                        }
                        MaskTool.RECT, MaskTool.ELLIPSE -> drag = ShapeDrag(p, p, brush.tool == MaskTool.ELLIPSE, erase)
                        MaskTool.LASSO -> drag = LassoDrag(Path2D.Double().apply { moveTo(p.x, p.y) }, erase)
                        MaskTool.WAND -> {
                            wand(p, erase)
                            return
                        }
                    }
                }
                mask.mode == MaskMode.BEZIER -> bezierPress(e)
                mask.mode.isGradient && SwingUtilities.isLeftMouseButton(e) -> {
                    val handle = handleAt(e.point)
                    if (handle == null) {
                        mask.handleA = toRel(e.point)
                        mask.handleB = toRel(e.point)
                    }
                    drag = MoveHandle(handle ?: false)
                }
            }
        }

        override fun mouseDragged(e: MouseEvent) {
            mouse = e.point
            when (val d = drag) {
                is Pan -> {
                    val now = e.locationOnScreen
                    var dx = now.x - d.last.x
                    var dy = now.y - d.last.y
                    d.last = now
                    // scroll as far as the window can; what is left moves the picture itself
                    (parent as? JViewport)?.let { viewport ->
                        val maxX = max(0, viewport.viewSize.width - viewport.extentSize.width)
                        val maxY = max(0, viewport.viewSize.height - viewport.extentSize.height)
                        val view = viewport.viewPosition
                        val x = (view.x - dx).coerceIn(0, maxX)
                        val y = (view.y - dy).coerceIn(0, maxY)
                        dx -= view.x - x
                        dy -= view.y - y
                        viewport.viewPosition = Point(x, y)
                    }
                    if (dx != 0 || dy != 0) {
                        panX += dx
                        panY += dy
                        repaint()
                    }
                }
                is CropDrag -> {
                    val img = image ?: return
                    val w = img.width.toDouble()
                    val h = img.height.toDouble()
                    val p = toImage(e.point).let { Point2D.Double(it.x.coerceIn(0.0, w), it.y.coerceIn(0.0, h)) }
                    val f = d.from
                    cropRect = when (d.part) {
                        // a new frame between where the drag began and the mouse
                        0 -> Rectangle2D.Double(min(d.start.x, p.x), min(d.start.y, p.y), kotlin.math.abs(p.x - d.start.x), kotlin.math.abs(p.y - d.start.y))
                        16 -> Rectangle2D.Double(
                            (f.x + p.x - d.start.x).coerceIn(0.0, w - f.width), (f.y + p.y - d.start.y).coerceIn(0.0, h - f.height), f.width, f.height,
                        )
                        else -> {
                            var x0 = f.x
                            var y0 = f.y
                            var x1 = f.x + f.width
                            var y1 = f.y + f.height
                            if (d.part and 1 != 0) x0 = p.x
                            if (d.part and 2 != 0) x1 = p.x
                            if (d.part and 4 != 0) y0 = p.y
                            if (d.part and 8 != 0) y1 = p.y
                            Rectangle2D.Double(min(x0, x1), min(y0, y1), kotlin.math.abs(x1 - x0), kotlin.math.abs(y1 - y0))
                        }
                    }
                    repaint()
                }
                is Paint -> {
                    val p = toImage(e.point)
                    paintStroke(d.last, p, d.erase)
                    d.last = p
                }
                is BezierMove, is BezierHandle, is BezierPull -> bezierDrag(d, e)
                is MoveHandle -> {
                    val mask = layer?.mask ?: return
                    if (d.first) mask.handleA = toRel(e.point) else mask.handleB = toRel(e.point)
                    refreshOverlay()
                    onMaskEdited()
                }
                is MoveLayer -> {
                    val p = toImage(e.point)
                    d.layer.x = d.x + p.x - d.start.x
                    d.layer.y = d.y + p.y - d.start.y
                    onTransformEdited(false)
                }
                is ScaleLayer -> {
                    val p = toImage(e.point)
                    val l = d.layer
                    // the mouse relative to the fixed corner, in the picture's own (unturned) directions
                    val a = Math.toRadians(l.rotation)
                    val ca = kotlin.math.cos(a)
                    val sa = kotlin.math.sin(a)
                    val dx = p.x - d.anchor.x
                    val dy = p.y - d.anchor.y
                    val u = dx * ca + dy * sa
                    val v = -dx * sa + dy * ca
                    val s = max(kotlin.math.abs(u) / l.image.width, kotlin.math.abs(v) / l.image.height).coerceAtLeast(0.01)
                    val w = l.image.width * s
                    val h = l.image.height * s
                    // corners: 0 top-left, 1 top-right, 2 bottom-right, 3 bottom-left; the dragged one lies this way from the anchor
                    val signX = if (d.corner == 1 || d.corner == 2) 1 else -1
                    val signY = if (d.corner == 2 || d.corner == 3) 1 else -1
                    val hx = signX * w / 2
                    val hy = signY * h / 2
                    val cx = d.anchor.x + hx * ca - hy * sa
                    val cy = d.anchor.y + hx * sa + hy * ca
                    l.scale = s
                    l.x = cx - w / 2
                    l.y = cy - h / 2
                    onTransformEdited(false)
                }
                is RotateLayer -> {
                    val p = toImage(e.point)
                    val angle = kotlin.math.atan2(p.y - d.cy, p.x - d.cx)
                    var r = d.startRotation + Math.toDegrees(angle - d.startAngle)
                    r = ((r + 180) % 360 + 360) % 360 - 180
                    // Ctrl snaps to 15° steps
                    if (e.isControlDown) r = kotlin.math.round(r / 15) * 15
                    d.layer.rotation = kotlin.math.round(r * 10) / 10
                    onTransformEdited(false)
                }
                is FlowDraw -> {
                    val p = toImage(e.point)
                    // a point every few screen pixels is enough
                    if (p.distance(d.points.last()) * zoom >= 4) d.points.add(p)
                }
                is FlowErase -> eraseFlow(e.point, d.key)
                is FlowPush -> {
                    val p = toImage(e.point)
                    brushFlow(d.key, d.last, p.x - d.last.x, p.y - d.last.y, false)
                    d.last = p
                }
                is FlowSmooth -> brushFlow(d.key, toImage(e.point), 0.0, 0.0, true)
                is MovePoint -> {
                    val l = layer as? com.spielgrund.glitchr.model.ParamLayer ?: return
                    val img = image ?: return
                    val p = toImage(e.point)
                    val points = com.spielgrund.glitchr.effects.PointList.parse(l.texts[d.key] ?: "").toMutableList()
                    // posing: the drag moves the pin's offset sliders, the resting place stays
                    val pose = posing(l, d.key)
                    val keys = pose?.offsetKeys(d.index)
                    if (pose != null) {
                        if (keys != null && d.index in points.indices) {
                            fun limit(key: String, value: Double): Int {
                                val s = l.params.firstOrNull { it.key == key } as? com.spielgrund.glitchr.effects.Param.Slider
                                return value.roundToInt().coerceIn(s?.min ?: Int.MIN_VALUE, s?.max ?: Int.MAX_VALUE)
                            }
                            l.values[keys.first] = limit(keys.first, (p.x / img.width - points[d.index].x) * 10000)
                            l.values[keys.second] = limit(keys.second, (p.y / img.height - points[d.index].y) * 10000)
                            onHandleEdited(false)
                        }
                    } else if (d.index in points.indices) {
                        points[d.index] = Point2D.Double((p.x / img.width).coerceIn(-0.5, 1.5), (p.y / img.height).coerceIn(-0.5, 1.5))
                        l.texts[d.key] = com.spielgrund.glitchr.effects.PointList.format(points)
                        onHandleEdited(false)
                    }
                }
                is MoveHandlePoint -> {
                    val l = layer as? com.spielgrund.glitchr.model.ParamLayer ?: return
                    val p = toImage(e.point)
                    // the drag moves the point, within its sliders' range
                    fun limit(key: String, value: Double): Int {
                        val s = l.params.firstOrNull { it.key == key } as? com.spielgrund.glitchr.effects.Param.Slider
                        val img = image
                        val hi = if (s != null && img != null) s.maxFor(img.width, img.height) else Int.MAX_VALUE
                        return value.roundToInt().coerceIn(s?.min ?: Int.MIN_VALUE, hi)
                    }
                    l.values[d.handle.xKey] = limit(d.handle.xKey, d.x + (p.x - d.start.x) * handleStep(l, d.handle, d.handle.xKey))
                    l.values[d.handle.yKey] = limit(d.handle.yKey, d.y + (p.y - d.start.y) * handleStep(l, d.handle, d.handle.yKey))
                    onHandleEdited(false)
                }
                is ShapeDrag -> d.end = toImage(e.point)
                is LassoDrag -> toImage(e.point).let { d.path.lineTo(it.x, it.y) }
                null -> {}
            }
            repaint()
        }

        override fun mouseReleased(e: MouseEvent) {
            val d = drag
            val wasHandle = d is MoveHandle || d is BezierMove || d is BezierHandle || d is BezierPull
            drag = null
            if (d is MoveLayer || d is ScaleLayer || d is RotateLayer) onTransformEdited(true)
            if (d is FlowDraw) {
                d.points.add(toImage(e.point))
                val img = image
                val l = layer as? com.spielgrund.glitchr.model.ParamLayer
                val stroke = d.points.filterIndexed { i, p -> i == 0 || p.distance(d.points[i - 1]) > 1e-6 }
                if (img != null && l != null && stroke.size >= 2) {
                    val added = stroke.map { Point2D.Double(it.x / img.width, it.y / img.height) }
                    l.texts[d.key] = FlowStrokes.format(FlowStrokes.parse(l.texts[d.key] ?: "") + listOf(added))
                }
                onFlowEdited(true)
            }
            if (d is FlowErase || d is FlowPush || d is FlowSmooth) onFlowEdited(true)
            if (d is MoveHandlePoint || d is MovePoint) onHandleEdited(true)
            when (d) {
                is ShapeDrag -> applyShape(d.shape(), d.subtract)
                is LassoDrag -> {
                    d.path.closePath()
                    applyShape(d.path, d.subtract)
                }
                else -> {}
            }
            updateCursor(e.point)
            if (wasHandle) {
                refreshOverlay()
                onMaskEdited()
            }
        }

        override fun mouseMoved(e: MouseEvent) {
            mouse = e.point
            eraseHeld = e.isAltDown
            brushHeld = e.isControlDown && flowKey != null
            updateCursor(e.point)
            if (flowKey != null) repaint()
        }

        override fun mouseExited(e: MouseEvent) {
            mouse = null
            repaint()
        }

        override fun mouseWheelMoved(e: MouseWheelEvent) {
            if (e.isAltDown && flowKey != null) {
                // Alt + wheel: the size of the arrow brush
                flowBrush = (flowBrush * if (e.preciseWheelRotation < 0) 1.15 else 1 / 1.15).roundToInt().coerceIn(5, 600)
                brushHeld = true
                repaint()
            } else if (e.isControlDown && image != null) {
                if (e.preciseWheelRotation < 0) zoomIn(e.point) else zoomOut(e.point)
            } else {
                // let the scroll pane scroll
                val scroll = parent?.parent ?: return
                scroll.dispatchEvent(SwingUtilities.convertMouseEvent(this@GlitchCanvas, e, scroll))
            }
        }
    }

    // ---------------------------------------------------------------- Scrollable

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int) = 24
    override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int) =
        if (orientation == SwingConstants.VERTICAL) visible.height - 24 else visible.width - 24

    // Stretch to the viewport when the image is smaller, so it can be centered.
    override fun getScrollableTracksViewportWidth() = (parent as? JViewport)?.let { it.width > preferredSize.width } ?: false
    override fun getScrollableTracksViewportHeight() = (parent as? JViewport)?.let { it.height > preferredSize.height } ?: false

    companion object {
        const val MIN_ZOOM = 0.02
        const val MAX_ZOOM = 32.0
        private const val MARGIN = 16
        private const val CHECKER = 8
        private const val HANDLE = 6
        private const val ERASE_RADIUS = 12
        private val zoomSteps = listOf(
            0.02, 0.03, 0.05, 0.0625, 0.08, 0.1, 0.125, 0.16, 0.2, 0.25, 0.33, 0.5, 0.67, 0.75,
            1.0, 1.5, 2.0, 3.0, 4.0, 6.0, 8.0, 12.0, 16.0, 24.0, 32.0,
        )

        fun nextZoom(current: Double, up: Boolean): Double =
            if (up) zoomSteps.firstOrNull { it > current * 1.001 } ?: MAX_ZOOM
            else zoomSteps.lastOrNull { it < current / 1.001 } ?: MIN_ZOOM
    }
}
