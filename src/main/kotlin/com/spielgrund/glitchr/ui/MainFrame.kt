package com.spielgrund.glitchr.ui

import com.spielgrund.glitchr.effects.Effect
import com.spielgrund.glitchr.effects.Effects
import com.spielgrund.glitchr.effects.Generator
import com.spielgrund.glitchr.effects.Generators
import com.spielgrund.glitchr.image.Pixels
import com.spielgrund.glitchr.model.WholeSteps
import com.spielgrund.glitchr.model.Animator
import com.spielgrund.glitchr.model.DocState
import com.spielgrund.glitchr.model.EffectLayer
import com.spielgrund.glitchr.model.GeneratorLayer
import com.spielgrund.glitchr.model.History
import com.spielgrund.glitchr.model.ImageLayer
import com.spielgrund.glitchr.model.Layer
import com.spielgrund.glitchr.model.MaskSpace
import com.spielgrund.glitchr.model.groupRange
import com.spielgrund.glitchr.model.startsGroup
import com.spielgrund.glitchr.model.Renderer
import com.spielgrund.glitchr.model.SourceLayer
import com.spielgrund.glitchr.project.ProjectFile
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.prefs.Preferences
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBoxMenuItem
import javax.swing.JComponent
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JMenuBar
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.TransferHandler
import javax.swing.filechooser.FileNameExtensionFilter
import kotlin.system.exitProcess

private val prefs = Preferences.userNodeForPackage(MainFrame::class.java)
private const val PREF_WHOLE_ROTATIONS = "wholeRotations"
private const val PREF_WHOLE_TRANSFORMS = "wholeTransforms"
private const val PREF_DIR = "lastDir"
private const val PREF_NEW_WIDTH = "newWidth"
private const val PREF_NEW_HEIGHT = "newHeight"
private const val SHORTCUT = InputEvent.CTRL_DOWN_MASK

/** [name] shortened to at most [max] characters, keeping its start and end ("csm_leopard-mas…9b7762679"). */
internal fun shortName(name: String, max: Int = 32): String =
    if (name.length <= max) name else name.take(max - 10) + "…" + name.takeLast(9)

/** Scroll content that always takes the viewport's width, so nothing is cut off on the right. */
private class WidthTrackingPanel : JPanel(BorderLayout()), javax.swing.Scrollable {
    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(visible: java.awt.Rectangle, orientation: Int, direction: Int) = 16
    override fun getScrollableBlockIncrement(visible: java.awt.Rectangle, orientation: Int, direction: Int) = visible.height - 32
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}

/**
 * Rendered frames of the animation, so playback can run at full speed once a frame is done.
 * Holds as many frames as fit into [budget]; the least recently used go first. Any edit
 * clears it ([invalidate]); [version] tells renders that started before an edit apart.
 */
private class FrameCache {
    @Volatile var version = 0
        private set
    @Volatile var budget = 64
    private val frames = object : LinkedHashMap<Int, Pixels>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Pixels>) = size > budget
    }

    @Synchronized fun get(frame: Int): Pixels? = frames[frame]
    @Synchronized fun contains(frame: Int) = frames.containsKey(frame)
    @Synchronized fun put(frame: Int, pixels: Pixels, ofVersion: Int) {
        if (ofVersion == version) frames[frame] = pixels
    }

    @Synchronized fun invalidate() {
        version++
        frames.clear()
    }
}

class MainFrame : JFrame("GlitchR"), LayerEditorHost, TimelineHost {
    override val brush = Brush()
    private val canvas = GlitchCanvas(brush)
    private val layerList = LayerList(::select, ::toggleVisible) { renderer.generated(it.id) }
    private val editorBox = WidthTrackingPanel()
    private val status = JLabel(" ")
    private val originalButton = JToggleButton("Original")
    private val showMaskItem = JCheckBoxMenuItem("Show mask")
    private val showMaskButton = JToggleButton("Show mask")
    private val editorScroll = JScrollPane(editorBox)
    private val undoItem = item("Undo", KeyEvent.VK_Z) { undo() }
    private val redoItem = item("Redo", KeyEvent.VK_Y) { redo() }

    private val history = History()

    /** Edits become an undo step once nothing has changed for a moment, so a slider drag is one step. */
    private val commitTimer = javax.swing.Timer(500) { commitHistory() }.apply { isRepeats = false }

    /** Bottom layer first. */
    private val layers = mutableListOf<Layer>()
    private var selected: Layer? = null

    /** Canvas size; 0 while no document is open. */
    private var docWidth = 0
    private var docHeight = 0
    private var docName = "image"
    private val hasDocument get() = docWidth > 0

    private var result: Pixels? = null
    private var resultImage: BufferedImage? = null
    /** Unsaved changes to the project; shown as ● in the title. */
    private var dirty = false
        set(value) {
            field = value
            updateTitle()
        }

    /** The open `.glitchr` file; null = not saved yet. */
    private var projectFile: File? = null

    private val renderer = Renderer()
    private val renderExecutor = Executors.newSingleThreadExecutor(com.spielgrund.glitchr.image.Workload.threads("glitch-render"))
    private val generation = AtomicInteger()

    // ---- animation
    /** The animation's length and frame rate; null: no animation. */
    override var timeline: com.spielgrund.glitchr.model.Timeline? = null
        private set
    @Volatile override var currentFrame = 0
        private set
    @Volatile override var isPlaying = false
        private set
    override var loopPlayback = true
    private val timelinePanel = TimelinePanel(this)
    private val frameCache = FrameCache()

    /**
     * Playback renders ahead on several threads, each with its own renderer (a renderer keeps
     * a cache and renders one frame at a time), so the interactive one keeps its cache too.
     */
    private val animRenderers = mutableListOf<Renderer>()
    private val animExecutor = Executors.newCachedThreadPool(com.spielgrund.glitchr.image.Workload.threads("glitch-animation"))

    /** Frames a playback thread is rendering right now, so the others take different ones. */
    private val claimedFrames = HashSet<Int>()

    /** Counts playbacks: threads of an earlier one stop instead of working alongside the new ones. */
    @Volatile private var playRun = 0
    private var playTimer: javax.swing.Timer? = null

    /** The editor follows the playhead with a short delay, so scrubbing stays smooth. */
    private val editorFollowTimer = javax.swing.Timer(120) { rebuildEditor() }.apply { isRepeats = false }

    override var showMask: Boolean
        get() = canvas.showMask
        set(value) {
            canvas.showMask = value
            showMaskItem.isSelected = value
            showMaskButton.isSelected = value
        }

    override var showFlow: Boolean
        get() = canvas.showFlow
        set(value) {
            canvas.showFlow = value
        }

    override var selectedPoint: Int
        get() = canvas.selectedPoint
        set(value) {
            canvas.selectedPoint = value
        }

    override val imageSize get() = if (hasDocument) docWidth to docHeight else null

    /**
     * The selected layer's mask belongs to the picture of its group: it spans the placed
     * picture and has the picture's resolution. Generated pictures and layers without
     * picture use the canvas.
     */
    override val maskTarget: MaskTarget?
        get() {
            if (!hasDocument) return null
            val index = layers.indexOf(selected ?: return null)
            if (index < 0) return null
            return when (val source = layers[groupRange(layers, index).first]) {
                is ImageLayer -> MaskTarget(Renderer.spaceOf(source.state()), source.image.width, source.image.height, source.image)
                // the mask moves, scales and turns with the generator's position; its resolution stays the canvas'
                is GeneratorLayer -> MaskTarget(Renderer.spaceOf(source.state(), docWidth, docHeight), docWidth, docHeight, renderer.generated(source.id))
                else -> MaskTarget(MaskSpace.canvas(docWidth, docHeight), docWidth, docHeight, null)
            }
        }

    init {
        // whole steps in animations, as last set
        WholeSteps.rotations = prefs.getBoolean(PREF_WHOLE_ROTATIONS, false)
        WholeSteps.transforms = prefs.getBoolean(PREF_WHOLE_TRANSFORMS, false)
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) {
                if (confirmDiscard()) exitProcess(0)
            }
        })
        jMenuBar = menus()

        // the editor shows the gradient points as numbers: follow drags on the canvas
        canvas.onMaskEdited = { changed(); editorFollowTimer.restart() }
        canvas.onCropFinish = { apply -> finishCrop(apply) }
        // Ctrl+0 (fit) and Ctrl+1 (100 %) wherever the focus is, also on the number pad:
        // the menu shortcuts alone don't reach the menu when the focused field takes the key
        java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher { e ->
            if (e.id != KeyEvent.KEY_PRESSED || !isFocused || e.modifiersEx and (SHORTCUT or InputEvent.SHIFT_DOWN_MASK or InputEvent.ALT_DOWN_MASK) != SHORTCUT) {
                return@addKeyEventDispatcher false
            }
            when (e.keyCode) {
                KeyEvent.VK_0, KeyEvent.VK_NUMPAD0 -> { canvas.fit(); true }
                KeyEvent.VK_1, KeyEvent.VK_NUMPAD1 -> { canvas.setZoom(1.0); true }
                else -> false
            }
        }
        canvas.onFlowEdited = { finished ->
            changed()
            // the editor shows the number of strokes
            if (finished) rebuildEditor()
        }
        canvas.onHandleEdited = { finished ->
            changed()
            // the sliders show the new place
            if (finished) rebuildEditor()
        }
        canvas.onZoom = ::updateStatus
        canvas.maskTarget = { maskTarget }
        canvas.onTransformEdited = { finished ->
            changed()
            canvas.refreshOverlay()
            if (finished) rebuildEditor()
        }
        val scroll = JScrollPane(canvas).apply {
            border = BorderFactory.createEmptyBorder()
            viewport.background = canvas.background
        }

        val sidebar = JPanel(BorderLayout()).apply {
            add(layerPanel(), BorderLayout.NORTH)
            add(editorScroll.apply {
                border = BorderFactory.createMatteBorder(1, 0, 0, 0, javax.swing.UIManager.getColor("Component.borderColor"))
                verticalScrollBar.unitIncrement = 16
                horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
            }, BorderLayout.CENTER)
            minimumSize = Dimension(300, 0)
            preferredSize = Dimension(360, 0)
        }

        // the timeline lies below the canvas
        val left = JSplitPane(JSplitPane.VERTICAL_SPLIT, scroll, timelinePanel).apply {
            resizeWeight = 1.0
            border = BorderFactory.createEmptyBorder()
            isContinuousLayout = true
        }
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, sidebar).apply {
            resizeWeight = 1.0
            border = BorderFactory.createEmptyBorder()
        }

        contentPane.add(toolbar(), BorderLayout.NORTH)
        contentPane.add(split, BorderLayout.CENTER)
        contentPane.add(status.apply { border = BorderFactory.createEmptyBorder(3, 8, 3, 8) }, BorderLayout.SOUTH)

        val drop = FileDropHandler()
        canvas.transferHandler = drop
        (contentPane as JComponent).transferHandler = drop

        rootPane.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_Z, SHORTCUT or InputEvent.SHIFT_DOWN_MASK), "redo")
        rootPane.actionMap.put("redo", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) = redo()
        })
        updateUndoItems()

        refreshLayers()
        size = Dimension(1400, 900)
        setLocationRelativeTo(null)
    }

    // ---------------------------------------------------------------- UI construction

    // Toolbar and layer buttons don't take the focus, so Space (pan) and Enter can't trigger them.
    private fun toolbar() = JPanel(BorderLayout()).apply {
        add(toolbarLeft(), BorderLayout.CENTER)
        // copying sits apart on the far right
        add(JPanel(FlowLayout(FlowLayout.RIGHT, 6, 4)).apply {
            add(small("Copy", "Copy the current picture with transparency to the clipboard (Ctrl+Shift+C)") { copy() })
        }, BorderLayout.EAST)
    }

    private fun toolbarLeft() = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
        add(small("New…", "Empty canvas of any size, without an image (Ctrl+N)") { newDialog() })
        add(small("Open…", "Open an image or project (Ctrl+O)") { openDialog() })
        add(small("Close", "Close the picture and start empty – then paste or drop an image (Ctrl+W)") { closeDocument() })
        add(small("+ Image…", "Insert an image as a new layer (Ctrl+I) – or just drag it into the window") { insertImageDialog() })
        add(small("Save", "Save the project with all layers and masks (Ctrl+S)") { save() })
        add(small("Export…", "Save the result as an image (Ctrl+E)") { exportDialog() })
        add(small("×2", "Double the resolution: canvas and everything on it, sizes in the effects too") { scaleBy(2.0) })
        add(small("½", "Halve the resolution: canvas and everything on it, sizes in the effects too") { scaleBy(0.5) })
        add(small("Fit", "Show the whole picture (Ctrl+0)") { canvas.fit() })
        add(originalButton.apply {
            isFocusable = false
            toolTipText = "Shows the image layers without effects (Ctrl+B)"
            addActionListener { requestRender() }
        })
        add(showMaskButton.apply {
            isFocusable = false
            toolTipText = "Show/hide the mask's red overlay; the mask works either way (Ctrl+M)"
            addActionListener { showMask = isSelected; rebuildEditor() }
        })
    }

    private fun layerPanel(): JPanel {
        val addButton = JButton("+ Effect ▾").apply { isFocusable = false }
        val popup = JPopupMenu().apply {
            for (menu in effectMenus { addLayer(it) }) add(menu)
        }
        addButton.addActionListener { popup.show(addButton, 0, addButton.height) }
        typeToSearch(popup, QuickKind.EFFECT)
        val adjustmentButton = JButton("+ Adjustment ▾").apply {
            isFocusable = false
            toolTipText = "An effect that works on all layers below it, like an adjustment layer in Photoshop"
        }
        val adjustmentPopup = JPopupMenu().apply {
            for (menu in effectMenus { addLayer(it, adjustment = true) }) add(menu)
        }
        adjustmentButton.addActionListener { adjustmentPopup.show(adjustmentButton, 0, adjustmentButton.height) }
        typeToSearch(adjustmentPopup, QuickKind.ADJUSTMENT)
        val generatorButton = JButton("+ Generator ▾").apply {
            isFocusable = false
            toolTipText = "New layer that creates a pattern or noise without an image – effects above work on it"
        }
        val generatorPopup = JPopupMenu().apply {
            for (generator in Generators.all) add(JMenuItem(generator.name).apply {
                toolTipText = generator.description
                addActionListener { addGenerator(generator) }
            })
        }
        generatorButton.addActionListener { generatorPopup.show(generatorButton, 0, generatorButton.height) }
        typeToSearch(generatorPopup, QuickKind.GENERATOR)

        // wraps onto a second row when the sidebar is too narrow for all buttons
        val buttons = JPanel(WrapLayout(FlowLayout.LEFT, 4, 4)).apply {
            add(generatorButton)
            add(addButton)
            add(adjustmentButton)
            // the four layer buttons stay together when the row wraps
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                isOpaque = false
                border = BorderFactory.createEmptyBorder(0, -4, 0, -4)
                add(small("▲", "Layer up (Ctrl+PgUp)") { moveSelected(1) })
                add(small("▼", "Layer down (Ctrl+PgDn)") { moveSelected(-1) })
                add(small("⧉", "Duplicate layer (Ctrl+J)") { duplicateSelected() })
                add(small("✕", "Delete layer (Del)") { deleteSelected() })
            })
        }
        return JPanel(BorderLayout()).apply {
            add(JLabel("Layers").apply {
                font = font.deriveFont(java.awt.Font.BOLD)
                border = BorderFactory.createEmptyBorder(8, 10, 4, 10)
            }, BorderLayout.NORTH)
            add(JScrollPane(layerList).apply {
                preferredSize = Dimension(0, 220)
                verticalScrollBar.unitIncrement = 16
            }, BorderLayout.CENTER)
            add(buttons, BorderLayout.SOUTH)
        }
    }

    private fun small(text: String, tip: String, action: () -> Unit) = JButton(text).apply {
        isFocusable = false
        toolTipText = tip
        addActionListener { action() }
    }

    private fun menus() = JMenuBar().apply {
        add(JMenu("File").apply {
            add(item("New…", KeyEvent.VK_N) { newDialog() })
            add(item("Open…", KeyEvent.VK_O) { openDialog() })
            add(item("Insert image as layer…", KeyEvent.VK_I) { insertImageDialog() })
            add(item("Paste from clipboard", KeyEvent.VK_V) { paste() })
            addSeparator()
            add(item("Save project", KeyEvent.VK_S) { save() })
            add(item("Save project as…", KeyEvent.VK_S, InputEvent.SHIFT_DOWN_MASK) { saveAs() })
            addSeparator()
            add(item("Export image…", KeyEvent.VK_E) { exportDialog() })
            add(item("Copy result", KeyEvent.VK_C, InputEvent.SHIFT_DOWN_MASK) { copy() })
            addSeparator()
            add(item("Close", KeyEvent.VK_W) { closeDocument() })
            add(JMenuItem("Quit").apply { addActionListener { if (confirmDiscard()) exitProcess(0) } })
        })
        add(JMenu("Edit").apply {
            add(undoItem)
            add(redoItem)
        })
        add(JMenu("Image").apply {
            add(JMenuItem("Canvas size…").apply {
                toolTipText = "Makes the canvas larger or smaller without scaling the content"
                addActionListener { canvasSizeDialog() }
            })
            add(JMenuItem("Scale image…").apply {
                toolTipText = "Scales the canvas together with everything on it"
                addActionListener { scaleDialog() }
            })
            add(JMenuItem("Double resolution").apply { addActionListener { scaleBy(2.0) } })
            add(JMenuItem("Halve resolution").apply { addActionListener { scaleBy(0.5) } })
            add(item("Crop", KeyEvent.VK_K) { startCrop() })
        })
        add(JMenu("Layer").apply {
            add(JMenuItem("Insert image as layer…").apply { addActionListener { insertImageDialog() } })
            add(JMenu("Add generator").apply {
                for (generator in Generators.all) add(JMenuItem(generator.name).apply {
                    toolTipText = generator.description
                    addActionListener { addGenerator(generator) }
                })
            })
            add(JMenu("Add effect").apply {
                for (menu in effectMenus { addLayer(it) }) add(menu)
            })
            add(adjustmentMenu())
            addSeparator()
            add(quickItem("Quick add generator…", KeyEvent.VK_F1) { quickSearch(QuickKind.GENERATOR) })
            add(quickItem("Quick add effect…", KeyEvent.VK_F2) { quickSearch(QuickKind.EFFECT) })
            add(quickItem("Quick add adjustment layer…", KeyEvent.VK_F3) { quickSearch(QuickKind.ADJUSTMENT) })
            addSeparator()
            add(item("Duplicate", KeyEvent.VK_J) { duplicateSelected() })
            add(JMenuItem("Delete").apply {
                accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0)
                addActionListener { deleteSelected() }
            })
            addSeparator()
            add(item("Up", KeyEvent.VK_PAGE_UP) { moveSelected(1) })
            add(item("Down", KeyEvent.VK_PAGE_DOWN) { moveSelected(-1) })
            addSeparator()
            add(JMenuItem("Apply all layers to the image").apply {
                toolTipText = "The result becomes a single image layer, all layers are replaced"
                addActionListener { flatten() }
            })
        })
        add(JMenu("Animation").apply {
            add(JMenuItem("Create animation…").apply { addActionListener { createAnimation() } })
            add(JMenuItem("Animation settings…").apply { addActionListener { animationSettings() } })
            addSeparator()
            add(item("Play / pause", KeyEvent.VK_P) { togglePlay() })
            add(item("Previous frame", KeyEvent.VK_LEFT) { seek(currentFrame - 1) })
            add(item("Next frame", KeyEvent.VK_RIGHT) { seek(currentFrame + 1) })
            addSeparator()
            add(item("Export animation…", KeyEvent.VK_E, InputEvent.SHIFT_DOWN_MASK) { exportAnimation() })
            addSeparator()
            add(JMenuItem("Remove animation").apply {
                toolTipText = "Deletes the timeline and all keyframes; every setting keeps its value at the current frame"
                addActionListener { removeAnimation() }
            })
        })
        add(JMenu("Settings").apply {
            fun whole(text: String, tip: String, pref: String, set: (Boolean) -> Unit) = javax.swing.JCheckBoxMenuItem(text, prefs.getBoolean(pref, false)).apply {
                toolTipText = tip
                addActionListener {
                    prefs.putBoolean(pref, isSelected)
                    set(isSelected)
                    wholeStepsChanged()
                }
            }
            add(whole(
                "Whole-number rotations in animations",
                "Animated angles move in whole degrees; keyframes keep their fractions",
                PREF_WHOLE_ROTATIONS,
            ) { WholeSteps.rotations = it })
            add(JMenuItem("Performance…").apply {
                toolTipText = "How many processor cores and how much memory GlitchR may use, and whether it renders at low priority"
                addActionListener { Performance.showDialog(this@MainFrame) }
            })
            add(JMenuItem("Edit quick search keywords…").apply {
                toolTipText = "Opens the list of keywords the quick search (F1, F2, F3) finds the filters by – a text file you can edit"
                addActionListener { editQuickKeywords() }
            })
            addSeparator()
            add(whole(
                "Whole-number transformations in animations",
                "Animated positions, shifts and scales move in whole pixels and percent; keyframes keep their fractions",
                PREF_WHOLE_TRANSFORMS,
            ) { WholeSteps.transforms = it })
        })
        add(JMenu("View").apply {
            add(item("Fit", KeyEvent.VK_0) { canvas.fit() })
            add(item("100 %", KeyEvent.VK_1) { canvas.setZoom(1.0) })
            add(item("Zoom in", KeyEvent.VK_PLUS) { canvas.zoomIn() })
            add(item("Zoom out", KeyEvent.VK_MINUS) { canvas.zoomOut() })
            addSeparator()
            add(showMaskItem.apply {
                accelerator = KeyStroke.getKeyStroke(KeyEvent.VK_M, SHORTCUT)
                addActionListener { showMask = isSelected; rebuildEditor() }
            })
            add(item("Show original", KeyEvent.VK_B) {
                originalButton.isSelected = !originalButton.isSelected
                requestRender()
            })
        })
    }

    /** The whole-step settings changed: every animated setting shows its value anew, and frames are rendered again. */
    private fun wholeStepsChanged() {
        Animator.syncToFrame(layers, currentFrame)
        frameCache.invalidate()
        rebuildEditor()
        requestRender()
    }

    private fun item(text: String, key: Int, extraMask: Int = 0, action: () -> Unit) = JMenuItem(text).apply {
        accelerator = KeyStroke.getKeyStroke(key, SHORTCUT or extraMask)
        addActionListener { action() }
    }

    // ---------------------------------------------------------------- layers

    /** The effects by category as submenus; [pick] gets the chosen effect. */
    private fun effectMenus(pick: (Effect) -> Unit) = Effects.categories.map { category ->
        JMenu(category.name).apply {
            for (effect in category.effects) add(JMenuItem(effect.name).apply {
                toolTipText = effect.description
                addActionListener { pick(effect) }
            })
        }
    }

    private enum class QuickKind(val title: String) {
        GENERATOR("Add generator"), EFFECT("Add effect"), ADJUSTMENT("Add adjustment layer")
    }

    private fun quickItem(text: String, key: Int, action: () -> Unit) = JMenuItem(text).apply {
        accelerator = KeyStroke.getKeyStroke(key, 0)
        addActionListener { action() }
    }

    /** Everything the quick search can add, with its keywords (read anew each time, so edits to the list count right away). */
    private fun quickEntries(generators: Boolean): List<SearchEntry<Any>> {
        val filters = Generators.all.map { "generator ${it.id}" to it.name } + Effects.all.map { "effect ${it.id}" to it.name }
        val keywords = QuickSearchKeywords.load(filters)
        return if (generators) Generators.all.map { SearchEntry(it, "generator", it.id, it.name, "Generator", keywords["generator ${it.id}"] ?: emptyList()) }
        else Effects.categories.flatMap { c -> c.effects.map { SearchEntry(it, "effect", it.id, it.name, c.name, keywords["effect ${it.id}"] ?: emptyList()) } }
    }

    /**
     * Typing while [popup] (or one of its submenus) is open closes it and goes on in the quick
     * search of [kind], with the letter typed already in it.
     */
    private fun typeToSearch(popup: JPopupMenu, kind: QuickKind) {
        val listener = object : javax.swing.event.MenuKeyListener {
            override fun menuKeyTyped(e: javax.swing.event.MenuKeyEvent) {
                val c = e.keyChar
                if (e.isConsumed || !c.isLetterOrDigit() || e.isControlDown || e.isAltDown || e.isMetaDown) return
                e.consume()
                javax.swing.MenuSelectionManager.defaultManager().clearSelectedPath()
                popup.isVisible = false
                // right away, not later: the keys typed meanwhile wait in the queue and then go to the search
                quickSearch(kind, c.toString())
            }
            override fun menuKeyPressed(e: javax.swing.event.MenuKeyEvent) {}
            override fun menuKeyReleased(e: javax.swing.event.MenuKeyEvent) {}
        }
        popup.addMenuKeyListener(listener)
        for (c in popup.components) if (c is JMenu) c.popupMenu.addMenuKeyListener(listener)
    }

    /** The quick search window (F1 generators, F2 effects, F3 adjustment layers): type, pick, and the layer is added. */
    private fun quickSearch(kind: QuickKind, typed: String = "") {
        QuickSearchDialog(this, kind.title, quickEntries(kind == QuickKind.GENERATOR)) { item ->
            when (kind) {
                QuickKind.GENERATOR -> addGenerator(item as Generator)
                QuickKind.EFFECT -> addLayer(item as Effect)
                QuickKind.ADJUSTMENT -> addLayer(item as Effect, adjustment = true)
            }
        }.open(typed)
    }

    /** Opens the quick search's keyword list in the system's text editor (writing it first if needed). */
    private fun editQuickKeywords() {
        QuickSearchKeywords.load(Generators.all.map { "generator ${it.id}" to it.name } + Effects.all.map { "effect ${it.id}" to it.name })
        val file = QuickSearchKeywords.file
        try {
            val desktop = java.awt.Desktop.getDesktop()
            if (desktop.isSupported(java.awt.Desktop.Action.EDIT)) desktop.edit(file) else desktop.open(file)
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(this, "The keyword list is here:\n${file.absolutePath}", "Quick search keywords", JOptionPane.INFORMATION_MESSAGE)
        }
    }

    private fun adjustmentMenu() = JMenu("Add adjustment layer").apply {
        toolTipText = "An effect that works on all layers below it, like an adjustment layer in Photoshop"
        for (menu in effectMenus { addLayer(it, adjustment = true) }) add(menu)
    }

    /**
     * Adds an effect layer above the selected layer. An [adjustment] layer works on
     * everything below it, so it goes above the selected layer's whole group.
     */
    private fun addLayer(effect: Effect, adjustment: Boolean = false) {
        val layer = EffectLayer(effect).also { it.adjustment = adjustment }
        val index = selected?.let { if (adjustment) groupRange(layers, layers.indexOf(it)).last + 1 else layers.indexOf(it) + 1 } ?: layers.size
        layers.add(index, layer)
        select(layer)
        changed()
        if (adjustment) status.text = "Adjustment layer “${effect.name}” inserted – it works on all layers below"
    }

    /** Adds a picture as a new image layer above the selected layer's group, shrunk to fit and centered. */
    private fun addImageLayer(img: BufferedImage, name: String) {
        val layer = ImageLayer(Pixels.of(img)).apply {
            this.name = shortName(name)
            fitInto(docWidth, docHeight, onlyShrink = true)
        }
        val index = selected?.let { groupRange(layers, layers.indexOf(it)).last + 1 } ?: layers.size
        layers.add(index, layer)
        select(layer)
        changed()
        status.text = "Image layer “${shortName(name)}” inserted"
    }

    /**
     * Adds a generator layer above the selected layer's group. Without a document, a new
     * empty canvas is asked for first.
     */
    private fun addGenerator(generator: Generator) {
        if (!hasDocument) {
            newDialog(generator)
            return
        }
        val layer = GeneratorLayer(generator)
        val index = selected?.let { groupRange(layers, layers.indexOf(it)).last + 1 } ?: layers.size
        layers.add(index, layer)
        select(layer)
        changed()
        status.text = "Generator “${generator.name}” inserted"
    }

    /** The selected layer's index range: for a source or adjustment layer its whole group (with its effects). */
    private fun selectedRange(): IntRange? {
        val layer = selected ?: return null
        val index = layers.indexOf(layer)
        return if (layer.startsGroup) groupRange(layers, index) else index..index
    }

    private fun duplicateSelected() {
        val range = selectedRange() ?: return
        val copies = range.map { layers[it].duplicate() }
        layers.addAll(range.last + 1, copies)
        select(copies.first())
        changed()
    }

    private fun deleteSelected() {
        val range = selectedRange() ?: return
        repeat(range.count()) { layers.removeAt(range.first) }
        select(layers.getOrNull(range.first) ?: layers.getOrNull(range.first - 1))
        changed()
    }

    /**
     * +1 = up (towards the top of the stack). Effect layers move one step; image and
     * adjustment layers move together with their effects past the neighbouring group.
     */
    private fun moveSelected(delta: Int) {
        val layer = selected ?: return
        val range = selectedRange() ?: return
        if (!layer.startsGroup) {
            val to = range.first + delta
            if (to !in layers.indices) return
            layers.removeAt(range.first)
            layers.add(to, layer)
        } else {
            val block = layers.subList(range.first, range.last + 1).toList()
            val insertAt = if (delta > 0) {
                if (range.last + 1 >= layers.size) return
                groupRange(layers, range.last + 1).last + 1 - block.size
            } else {
                if (range.first == 0) return
                groupRange(layers, range.first - 1).first
            }
            repeat(block.size) { layers.removeAt(range.first) }
            layers.addAll(insertAt, block)
        }
        refreshLayers()
        canvas.refreshOverlay()
        changed()
    }

    private fun toggleVisible(layer: Layer) {
        layer.visible = !layer.visible
        refreshLayers()
        changed()
    }

    private fun select(layer: Layer?) {
        // another layer: its own points, none selected yet
        if (layer !== selected) canvas.selectedPoint = -1
        selected = layer
        canvas.layer = layer
        refreshLayers()
        rebuildEditor()
    }

    private fun refreshLayers() {
        layerList.update(layers, selected)
        timelinePanel.refresh()
    }

    /** Replaces all layers by one image layer holding the current result. */
    private fun flatten() {
        val r = result ?: return
        if (layers.size <= 1 || originalButton.isSelected) return
        layers.clear()
        val merged = ImageLayer(r).apply { name = "Merged" }
        layers.add(merged)
        select(merged)
        changed()
    }

    // ---------------------------------------------------------------- LayerEditorHost

    override fun layerChanged() {
        refreshLayers()
        // position or size of a picture moves the masks of its group
        canvas.refreshOverlay()
        changed()
    }

    override fun maskChanged() {
        canvas.refreshOverlay()
        changed()
    }

    override fun layerListChanged() = refreshLayers()

    /** Layer the editor was last built for, to keep the scroll position when it's rebuilt. */
    private var editorLayer: Layer? = null

    override fun rebuildEditor(focusMaskMode: Boolean) {
        if (editorLayer === selected) {
            val scroll = editorScroll.viewport.viewPosition
            SwingUtilities.invokeLater { editorScroll.viewport.viewPosition = scroll }
        }
        editorLayer = selected
        editorBox.removeAll()
        val editor = selected?.let { LayerEditor(it, this) }
        editor?.let { editorBox.add(it, BorderLayout.NORTH) }
        editorBox.revalidate()
        editorBox.repaint()
        if (focusMaskMode) SwingUtilities.invokeLater { editor?.focusMaskMode() }
    }

    /**
     * Something in the document changed. With [captureKeys], edits of animated settings
     * become keyframes at the current frame (not when the timeline itself moved keyframes).
     */
    private fun changed(captureKeys: Boolean = true) {
        // playback stops, but the editor isn't rebuilt: the edit may be a slider drag in progress
        if (isPlaying) stopPlayback(rebuildEditor = false)
        if (captureKeys && timeline != null && Animator.captureEdits(layers, currentFrame)) editor()?.refreshMarkers()
        frameCache.invalidate()
        timelinePanel.refresh()
        dirty = true
        requestRender()
        commitTimer.restart()
    }

    private fun editor() = editorBox.components.firstOrNull() as? LayerEditor

    // ---------------------------------------------------------------- undo

    private fun capture() =
        DocState(docWidth, docHeight, docName, layers.map { it.memento() }, timeline).apply { selectedId = selected?.id }

    private fun commitHistory() {
        // a brush stroke or handle drag becomes one step when the mouse is released
        if (canvas.isEditing) {
            commitTimer.restart()
            return
        }
        commitTimer.stop()
        if (hasDocument) history.commit(capture())
        updateUndoItems()
    }

    private fun undo() {
        if (canvas.isEditing) return
        commitHistory()
        history.undo()?.let(::restore)
    }

    private fun redo() {
        if (canvas.isEditing) return
        commitHistory()
        history.redo()?.let(::restore)
    }

    private fun restore(state: DocState) {
        val resized = state.width != docWidth || state.height != docHeight
        docWidth = state.width
        docHeight = state.height
        docName = state.name
        stopPlayback(rebuildEditor = false)
        layers.clear()
        layers.addAll(state.layers.map { it.toLayer() })
        timeline = state.timeline
        currentFrame = currentFrame.coerceIn(0, (timeline?.frames ?: 1) - 1)
        Animator.syncToFrame(layers, currentFrame)
        frameCache.invalidate()
        if (resized) {
            result = null
            resultImage = null
            showCurrentImage()
            SwingUtilities.invokeLater { canvas.fit() }
        }
        select(layers.firstOrNull { it.id == state.selectedId } ?: layers.lastOrNull())
        dirty = true
        requestRender()
        updateUndoItems()
    }

    private fun updateUndoItems() {
        undoItem.isEnabled = history.canUndo
        redoItem.isEnabled = history.canRedo
    }

    // ---------------------------------------------------------------- rendering

    /**
     * Renders on a background thread. Requests that pile up while a render runs are
     * collapsed: only the newest one is rendered next.
     */
    /** The newest render request whose picture is on screen; older results that arrive late are not shown. */
    private var shownGeneration = 0

    private fun requestRender() {
        if (!hasDocument) return
        val width = docWidth
        val height = docHeight
        val gen = generation.incrementAndGet()
        val frame = currentFrame
        val original = originalButton.isSelected
        val snapshots = (if (original) layers.filterIsInstance<SourceLayer>() else layers).map { it.animated() }
        val states = snapshots.map { it.at(frame) }
        val cacheVersion = frameCache.version
        val animated = timeline != null && !original
        // time effects see the other frames of the animation
        val session = timeline?.takeIf { !original }?.let { com.spielgrund.glitchr.model.TimeSession(snapshots, it.frames, width, height, it.fps.toDouble(), it.bpm) }
        status.text = "Rendering…"
        renderExecutor.execute {
            if (generation.get() != gen) return@execute
            val start = System.nanoTime()
            try {
                val out = renderer.render(width, height, states, session, frame)
                if (animated) frameCache.put(frame, out, cacheVersion)
                val image = out.toImage()
                val ms = (System.nanoTime() - start) / 1_000_000
                SwingUtilities.invokeLater {
                    if (gen < shownGeneration) return@invokeLater
                    shownGeneration = gen
                    result = out
                    resultImage = image
                    showCurrentImage()
                    refreshGeneratorThumbnails()
                    if (animated) timelinePanel.refreshPlayhead()
                    updateStatus(if (generation.get() == gen) "$ms ms" else "Rendering…")
                }
            } catch (e: OutOfMemoryError) {
                SwingUtilities.invokeLater { status.text = "Out of memory – allow GlitchR more memory in Settings › Performance" }
            } catch (e: Exception) {
                e.printStackTrace()
                SwingUtilities.invokeLater { status.text = "Error while rendering: ${e.message}" }
            }
        }
    }

    /** Pictures of the generator layers the layer list last showed, to redraw it only when one changed. */
    private var shownGenerated = emptyList<Pixels?>()

    private fun refreshGeneratorThumbnails() {
        val generated = layers.filterIsInstance<GeneratorLayer>().map { renderer.generated(it.id) }
        if (generated.size == shownGenerated.size && generated.indices.all { generated[it] === shownGenerated[it] }) return
        shownGenerated = generated
        refreshLayers()
    }

    private fun showCurrentImage() {
        canvas.image = resultImage
    }

    private fun updateStatus(extra: String? = null) {
        status.text = if (!hasDocument) " " else buildString {
            append("${shortName(docName, 48)}  ·  $docWidth × $docHeight px  ·  ${(canvas.zoom * 100).toInt()} %")
            append("  ·  ${layers.size} layer${if (layers.size == 1) "" else "s"}")
            if (extra != null) append("  ·  $extra")
        }
    }

    // ---------------------------------------------------------------- animation

    override val timelineLayers: List<Layer> get() = layers
    override val selectedLayer get() = selected
    override fun selectLayer(layer: Layer) = select(layer)
    override fun isCached(frame: Int) = frameCache.contains(frame)

    /** Moves the playhead; the layers show their settings at that frame. */
    override fun seek(frame: Int) {
        val t = timeline ?: return
        if (isPlaying) stopPlayback()
        val f = frame.coerceIn(0, t.frames - 1)
        if (f == currentFrame) return
        showFrame(f)
        editorFollowTimer.restart()
    }

    private fun showFrame(frame: Int) {
        currentFrame = frame
        Animator.syncToFrame(layers, frame)
        canvas.refreshOverlay()
        val cached = if (originalButton.isSelected) null else frameCache.get(frame)
        if (cached != null) display(cached) else requestRender()
        timelinePanel.refreshPlayhead()
    }

    /** Shows an already rendered frame; renders still running for older requests won't replace it. */
    private fun display(frame: Pixels) {
        shownGeneration = generation.incrementAndGet()
        result = frame
        resultImage = frame.toImage()
        showCurrentImage()
    }

    override fun animHook(layer: Layer, key: String) = AnimHook(
        state = {
            val track = layer.tracks[key]
            when {
                track == null -> KeyState.NONE
                track.keyAt(currentFrame) != null -> KeyState.KEY
                else -> KeyState.ANIMATED
            }
        },
        toggle = {
            if (layer.tracks[key]?.keyAt(currentFrame) != null) Animator.removeKey(layer, key, currentFrame) else addKeyframe(layer, key)
            keysEdited()
        },
        menu = { keyMenu(layer, key) },
    )

    /** Adds a keyframe with the setting's current value; without an animation, a default one is created first. */
    private fun addKeyframe(layer: Layer, key: String) {
        if (!hasDocument) return
        if (timeline == null) {
            timeline = com.spielgrund.glitchr.model.Timeline.DEFAULT
            currentFrame = 0
            status.text = "Animation created: ${timeline!!.length()} at ${timeline!!.fps} fps – change it under Settings… in the timeline"
        }
        Animator.addKey(layer, key, currentFrame)
    }

    private fun keyMenu(layer: Layer, key: String) = JPopupMenu().apply {
        val track = layer.tracks[key]
        val here = track?.keyAt(currentFrame)
        val label = layer.propertyLabel(key)
        if (here == null) {
            add(JMenuItem("Add keyframe").apply {
                toolTipText = if (timeline == null) "Creates an animation (5 s, 25 fps) and animates “$label”" else "“$label” at frame ${currentFrame + 1}"
                addActionListener { addKeyframe(layer, key); keysEdited() }
            })
        } else {
            add(JMenuItem("Remove keyframe").apply {
                addActionListener { Animator.removeKey(layer, key, currentFrame); keysEdited() }
            })
        }
        if (track != null) {
            add(JMenuItem("Remove animation").apply {
                toolTipText = "Deletes all keyframes of “$label”; it keeps its current value"
                addActionListener { layer.tracks.remove(key); keysEdited() }
            })
            addSeparator()
            val previous = track.keys.lastOrNull { it.frame < currentFrame }
            val next = track.keys.firstOrNull { it.frame > currentFrame }
            add(JMenuItem("Previous keyframe").apply {
                isEnabled = previous != null
                addActionListener { previous?.let { seek(it.frame) } }
            })
            add(JMenuItem("Next keyframe").apply {
                isEnabled = next != null
                addActionListener { next?.let { seek(it.frame) } }
            })
        }
    }

    override fun keysEdited() {
        Animator.syncToFrame(layers, currentFrame)
        canvas.refreshOverlay()
        rebuildEditor()
        changed(captureKeys = false)
    }

    override fun togglePlay() = if (isPlaying) stopPlayback() else startPlayback()

    /** How many full-size frames the cache may hold: about a third of the memory Java may use. */
    private fun cacheBudget(): Int {
        val bytes = docWidth.toLong() * docHeight * 4
        return (Runtime.getRuntime().maxMemory() * 0.35 / bytes).toInt().coerceIn(4, 5000)
    }

    /**
     * Plays the animation. Frames are rendered ahead on their own thread; playback waits for a
     * frame that isn't ready yet, so the first run is as fast as the effects allow and every
     * further loop plays at the full frame rate.
     */
    private fun startPlayback() {
        val t = timeline ?: return
        if (!hasDocument || isPlaying) return
        if (originalButton.isSelected) {
            originalButton.isSelected = false
            requestRender()
        }
        commitHistory()
        if (!loopPlayback && currentFrame >= t.frames - 1) showFrame(0)
        isPlaying = true
        frameCache.budget = cacheBudget()
        val snapshots = layers.map { it.animated() }
        val version = frameCache.version
        val width = docWidth
        val height = docHeight
        val run = ++playRun
        synchronized(claimedFrames) { claimedFrames.clear() }
        val workers = renderThreads(snapshots.size)
        while (animRenderers.size < workers) animRenderers += Renderer()
        // one time session for all threads, so the frames time effects look at are rendered only once
        val session = com.spielgrund.glitchr.model.TimeSession(snapshots, t.frames, width, height, t.fps.toDouble(), t.bpm)
        for (k in 0 until workers) animExecutor.execute { prerender(animRenderers[k], snapshots, session, width, height, t, version, run) }
        playTimer = javax.swing.Timer(maxOf(1, 1000 / t.fps)) { tick() }.apply {
            initialDelay = 0
            start()
        }
        timelinePanel.refreshPlayhead()
    }

    /**
     * How many frames are rendered at the same time: half the processor cores (the effects
     * themselves also work on several cores), at most as many as the memory allows – every
     * renderer keeps the in-between pictures of all [layerCount] layers.
     */
    private fun renderThreads(layerCount: Int): Int {
        // within the cores rendering may use (see the performance settings)
        val cores = com.spielgrund.glitchr.image.Workload.cores
        val perRenderer = docWidth.toLong() * docHeight * 4 * (3L * layerCount + 4)
        val byMemory = (Runtime.getRuntime().maxMemory() * 0.25 / perRenderer).toInt()
        return minOf(maxOf(1, cores / 2), byMemory, 8).coerceAtLeast(1)
    }

    /** One of the playback threads: renders the next frames from the playhead on that aren't rendered or taken yet. */
    private fun prerender(
        renderer: Renderer, snapshots: List<com.spielgrund.glitchr.model.AnimatedLayer>, session: com.spielgrund.glitchr.model.TimeSession,
        width: Int, height: Int,
        t: com.spielgrund.glitchr.model.Timeline, version: Int, run: Int,
    ) {
        try {
            while (isPlaying && frameCache.version == version && playRun == run) {
                val from = currentFrame
                val next = synchronized(claimedFrames) {
                    (0 until t.frames).map { (from + it) % t.frames }
                        .firstOrNull { !frameCache.contains(it) && it !in claimedFrames }
                        ?.also { claimedFrames += it }
                } ?: break
                // never further ahead than the cache holds, or it would push out the frames about to be played
                if ((next - from + t.frames) % t.frames >= frameCache.budget - 1) {
                    synchronized(claimedFrames) { claimedFrames -= next }
                    Thread.sleep(15)
                    continue
                }
                try {
                    val out = renderer.render(width, height, snapshots.map { it.at(next) }, session, next)
                    frameCache.put(next, out, version)
                } finally {
                    synchronized(claimedFrames) { claimedFrames -= next }
                }
                SwingUtilities.invokeLater { timelinePanel.refreshPlayhead() }
            }
        } catch (e: OutOfMemoryError) {
            SwingUtilities.invokeLater {
                stopPlayback()
                status.text = "Out of memory – allow GlitchR more memory in Settings › Performance"
            }
        } catch (e: Exception) {
            e.printStackTrace()
            SwingUtilities.invokeLater {
                stopPlayback()
                status.text = "Error while rendering: ${e.message}"
            }
        }
    }

    private fun tick() {
        val t = timeline ?: return stopPlayback()
        val next = when {
            currentFrame + 1 < t.frames -> currentFrame + 1
            loopPlayback -> 0
            else -> return stopPlayback()
        }
        val frame = frameCache.get(next)
        if (frame == null) {
            status.text = "Rendering frame ${next + 1} of ${t.frames}…"
            return
        }
        currentFrame = next
        // the fields follow, so an edit during playback is compared with the right frame
        Animator.syncToFrame(layers, next)
        display(frame)
        timelinePanel.refreshPlayhead()
        updateStatus("▶ ${t.fps} fps")
    }

    private fun stopPlayback(rebuildEditor: Boolean = true) {
        if (!isPlaying) return
        isPlaying = false
        playTimer?.stop()
        playTimer = null
        Animator.syncToFrame(layers, currentFrame)
        canvas.refreshOverlay()
        if (rebuildEditor) rebuildEditor()
        timelinePanel.refreshPlayhead()
        updateStatus()
    }

    override fun createAnimation() {
        if (!hasDocument) {
            status.text = "Open an image or create a canvas first"
            return
        }
        if (timeline != null) return animationSettings()
        val t = timelineDialog("Create animation", com.spielgrund.glitchr.model.Timeline.DEFAULT) ?: return
        timeline = t
        currentFrame = 0
        Animator.syncToFrame(layers, 0)
        rebuildEditor()
        changed(captureKeys = false)
        status.text = "Animation created – right-click any setting → Add keyframe"
    }

    override fun animationSettings() {
        val old = timeline ?: return createAnimation()
        val t = timelineDialog("Animation settings", old) ?: return
        stopPlayback()
        Animator.rescale(layers, old.fps, t.fps)
        timeline = t
        currentFrame = (currentFrame.toLong() * t.fps / old.fps).toInt().coerceIn(0, t.frames - 1)
        keysEdited()
    }

    private fun removeAnimation() {
        if (timeline == null) return
        val answer = JOptionPane.showConfirmDialog(
            this, "Remove the timeline and all keyframes? Every setting keeps its value at the current frame.",
            "Remove animation", JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
        )
        if (answer != JOptionPane.OK_OPTION) return
        stopPlayback()
        for (layer in layers) layer.tracks.clear()
        timeline = null
        currentFrame = 0
        rebuildEditor()
        changed(captureKeys = false)
    }

    override fun setBeats(beats: Boolean) {
        val t = timeline ?: return
        if (t.beats == beats) return
        // only the display changes: the frames and everything rendered stay valid
        timeline = t.copy(beats = beats)
        timelinePanel.refresh()
        dirty = true
        commitTimer.restart()
    }

    /**
     * Asks for length, frame rate and time base; null if cancelled. In seconds the length
     * is given in seconds, in beats in bars at the tempo (BPM) and time signature.
     */
    private fun timelineDialog(title: String, current: com.spielgrund.glitchr.model.Timeline): com.spielgrund.glitchr.model.Timeline? {
        val timeBase = javax.swing.JComboBox(arrayOf("Seconds (fps)", "Bars & beats (BPM)")).apply {
            selectedIndex = if (current.beats) 1 else 0
        }
        val length = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(if (current.beats) current.bars else current.seconds, 0.01, 10_000.0, 0.5)).apply {
            editor = javax.swing.JSpinner.NumberEditor(this, "0.00")
        }
        val bpm = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(current.bpm, 1.0, 999.0, 1.0)).apply {
            editor = javax.swing.JSpinner.NumberEditor(this, "0.##")
        }
        val beatsPerBar = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(current.beatsPerBar, 1, 32, 1))
        val fpsBox = javax.swing.JComboBox(arrayOf(8, 10, 12, 15, 20, 24, 25, 30, 50, 60)).apply {
            isEditable = true
            selectedItem = current.fps
        }
        val lengthLabel = JLabel()
        val framesLabel = JLabel()
        fun beats() = timeBase.selectedIndex == 1
        fun fps() = (fpsBox.editor.item?.toString() ?: fpsBox.selectedItem?.toString())?.trim()?.toIntOrNull()?.coerceIn(1, 240) ?: current.fps
        fun result() = com.spielgrund.glitchr.model.Timeline(fps(), 1, bpm.value as Double, beatsPerBar.value as Int, beats()).let { t ->
            val l = length.value as Double
            t.copy(frames = if (t.beats) t.framesForBars(l) else Math.round(l * t.fps).toInt().coerceAtLeast(1))
        }
        fun update() {
            val t = result()
            lengthLabel.text = if (beats()) "Length (bars)" else "Length (seconds)"
            bpm.isEnabled = beats()
            beatsPerBar.isEnabled = beats()
            framesLabel.text = if (beats()) "= ${t.frames} frames · ${timecode(t.frames, t.fps)}" else "= ${t.frames} frames"
        }
        // switching the time base keeps the length and converts the number
        var wasBeats = beats()
        timeBase.addActionListener {
            if (beats() != wasBeats) {
                val l = length.value as Double
                val t = result().let { it.copy(frames = if (wasBeats) it.framesForBars(l) else Math.round(l * it.fps).toInt().coerceAtLeast(1)) }
                wasBeats = beats()
                length.value = (if (wasBeats) t.bars else t.seconds).coerceAtLeast(0.01)
            }
            update()
        }
        length.addChangeListener { update() }
        bpm.addChangeListener { update() }
        beatsPerBar.addChangeListener { update() }
        fpsBox.addActionListener { update() }
        update()
        val form = JPanel(java.awt.GridBagLayout())
        val c = java.awt.GridBagConstraints().apply {
            insets = java.awt.Insets(3, 3, 3, 3)
            anchor = java.awt.GridBagConstraints.WEST
            fill = java.awt.GridBagConstraints.HORIZONTAL
        }
        val rows = listOf(
            JLabel("Time in") to timeBase, lengthLabel to length, JLabel("Tempo (BPM)") to bpm,
            JLabel("Beats per bar") to beatsPerBar, JLabel("Frames per second") to fpsBox, JLabel() to framesLabel,
        )
        for ((row, pair) in rows.withIndex()) {
            c.gridy = row
            c.gridx = 0
            form.add(pair.first, c)
            c.gridx = 1
            form.add(pair.second, c)
        }
        val answer = JOptionPane.showConfirmDialog(this, form, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
        if (answer != JOptionPane.OK_OPTION) return null
        return result()
    }

    override fun exportAnimation() {
        val t = timeline
        if (t == null || !hasDocument) {
            status.text = "No animation yet – create one in the timeline first"
            return
        }
        stopPlayback()
        commitHistory()
        val settings = exportDialog(t) ?: return
        val ext = settings.format.extension
        val chooser = JFileChooser(prefs.get(PREF_DIR, null)).apply {
            dialogTitle = "Export animation as ${settings.format.label}"
            fileFilter = FileNameExtensionFilter(settings.format.label, ext)
            selectedFile = File(currentDirectory, "${docName}_glitch.$ext")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        var file = chooser.selectedFile
        if (!file.extension.equals(ext, ignoreCase = true)) file = File(file.parentFile, "${file.name}.$ext")
        val check = if (settings.format == com.spielgrund.glitchr.export.AnimFormat.PNG)
            File(file.parentFile, "${file.nameWithoutExtension}_${"1".padStart(maxOf(4, t.frames.toString().length), '0')}.png") else file
        if (check.exists() && JOptionPane.showConfirmDialog(this, "Overwrite \"${check.name}\"?", "Export", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        prefs.put(PREF_DIR, file.parent ?: "")

        val monitor = javax.swing.ProgressMonitor(this, "Exporting animation…", "", 0, t.frames).apply {
            millisToDecideToPopup = 0
            millisToPopup = 0
        }
        val snapshots = layers.map { it.animated() }
        val version = frameCache.version
        val width = docWidth
        val height = docHeight
        val target = file
        val workers = renderThreads(snapshots.size)
        Thread({
            // several frames are rendered at once, each thread with its own renderer; the writer
            // takes them in order and the threads stay a few frames ahead of it
            val pool = Executors.newFixedThreadPool(workers, com.spielgrund.glitchr.image.Workload.threads("glitch-export-render"))
            val renderers = ThreadLocal.withInitial { Renderer() }
            val session = com.spielgrund.glitchr.model.TimeSession(snapshots, t.frames, width, height, t.fps.toDouble(), t.bpm)
            val pending = HashMap<Int, java.util.concurrent.Future<Pixels>>()
            var last = -1
            fun request(f: Int) = pending.getOrPut(f) {
                pool.submit(java.util.concurrent.Callable {
                    // frames played before are reused, as long as nothing changed since
                    frameCache.get(f)?.takeIf { frameCache.version == version } ?: renderers.get().render(width, height, snapshots.map { it.at(f) }, session, f)
                })
            }
            var cancelled = false
            try {
                val written = com.spielgrund.glitchr.export.AnimationExport.export(
                    t.frames, t.fps, settings, target,
                    render = { f ->
                        // read ahead only while the frames are asked for in order (the GIF palette samples a few first)
                        if (f == last + 1) for (g in f + 1..minOf(t.frames - 1, f + workers)) request(g)
                        last = f
                        try {
                            request(f).get()
                        } catch (e: java.util.concurrent.ExecutionException) {
                            throw e.cause ?: e
                        } finally {
                            pending.remove(f)
                        }
                    },
                    progress = { n ->
                        SwingUtilities.invokeLater {
                            monitor.setProgress(n)
                            monitor.note = "Frame $n of ${t.frames}"
                        }
                        cancelled = monitor.isCanceled
                        !cancelled
                    },
                )
                SwingUtilities.invokeLater {
                    monitor.close()
                    if (cancelled) {
                        // a half-written GIF or MP4 is of no use
                        if (settings.format != com.spielgrund.glitchr.export.AnimFormat.PNG) written.forEach { it.delete() }
                        status.text = "Export cancelled"
                    } else {
                        status.text = "Exported: ${written.first().absolutePath}" + if (written.size > 1) " … (${written.size} files)" else ""
                    }
                }
            } catch (e: Throwable) {
                e.printStackTrace()
                SwingUtilities.invokeLater {
                    monitor.close()
                    JOptionPane.showMessageDialog(this, "Export failed:\n${e.message ?: e.javaClass.simpleName}", "Export", JOptionPane.ERROR_MESSAGE)
                }
            } finally {
                pool.shutdownNow()
            }
        }, "glitch-export").apply { isDaemon = true }.start()
    }

    /** Asks for format, size and the format's options; null if cancelled. */
    private fun exportDialog(t: com.spielgrund.glitchr.model.Timeline): com.spielgrund.glitchr.export.ExportSettings? {
        val formats = com.spielgrund.glitchr.export.AnimFormat.entries.toTypedArray()
        val formatBox = javax.swing.JComboBox(formats).apply {
            selectedItem = formats.firstOrNull { it.name == prefs.get("animFormat", "") } ?: formats[0]
        }
        val scales = listOf(100, 75, 50, 33, 25)
        val sizeBox = javax.swing.JComboBox(scales.map { s ->
            "$s %  (${Math.round(docWidth * s / 100.0)} × ${Math.round(docHeight * s / 100.0)} px)"
        }.toTypedArray()).apply { selectedIndex = scales.indexOf(prefs.getInt("animScale", 100)).coerceAtLeast(0) }
        val backgroundBox = javax.swing.JComboBox(arrayOf("Black", "White")).apply { selectedIndex = prefs.getInt("animBackground", 0) }
        val ditherModes = com.spielgrund.glitchr.export.Dither.entries.toTypedArray()
        val dither = javax.swing.JComboBox(ditherModes).apply {
            selectedItem = ditherModes.firstOrNull { it.name == prefs.get("animDitherMode", "") } ?: com.spielgrund.glitchr.export.Dither.ORDERED
            toolTipText = "Mixes the few colors into finer gradients. Ordered stays steady from frame to frame and keeps " +
                "animated GIFs much smaller; Floyd–Steinberg is finer but changes everywhere in every frame"
        }
        val colors = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(prefs.getInt("animColors", 256).coerceIn(2, 256), 2, 256, 1)).apply {
            toolTipText = "Fewer colors make much smaller files (e.g. 64, 32 or 16)"
        }
        val onlyChanges = javax.swing.JCheckBox("Store only changes", prefs.getBoolean("animOnlyChanges", true)).apply {
            toolTipText = "Every frame keeps only the part that changed; unchanged frames are merged. Same look, smaller file"
        }
        val tolerance = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(prefs.getInt("animTolerance", 0).coerceIn(0, 64), 0, 64, 1)).apply {
            toolTipText = "Pixels that changed only this little keep their old color – smaller files for noisy animations; 0 = exact"
        }
        val loop = javax.swing.JCheckBox("Loop forever", prefs.getBoolean("animLoop", true))
        val levels = javax.swing.JComboBox(arrayOf("TV range 16–235 (standard)", "Full range 0–255 (for VLC)")).apply {
            selectedIndex = if (prefs.getBoolean("animFullRange", false)) 1 else 0
            toolTipText = "TV range: what YouTube, browsers, Premiere and Resolve expect. Full range: for players that show " +
                "TV-range videos flat because they ignore the range tag (VLC with hardware decoding) – elsewhere it may look a little harsher"
        }
        val ffmpegPath = com.spielgrund.glitchr.export.Ffmpeg.path
        val encoderBox = javax.swing.JComboBox(arrayOf(
            if (ffmpegPath != null) "FFmpeg x264 (exact colors)" else "FFmpeg x264 – not installed",
            "JCodec (built in)",
        )).apply {
            selectedIndex = if (ffmpegPath == null || !prefs.getBoolean("animFfmpeg", true)) 1 else 0
            toolTipText = "FFmpeg (found on the PATH or in C:\\ffmpeg\\bin) makes the colors exactly and much smaller files. " +
                "JCodec needs nothing installed, but its compression drifts the colors towards red and magenta" +
                (ffmpegPath?.let { " · $it" } ?: "")
        }
        val webmPath = com.spielgrund.glitchr.export.Ffmpeg.webmPath
        val webmAlpha = javax.swing.JCheckBox("Keep transparency", prefs.getBoolean("animWebmAlpha", true)).apply {
            toolTipText = "VP9 with an alpha channel: browsers, Premiere, Resolve, After Effects and OBS show the transparent parts as transparent. " +
                "Off: transparent parts on the background color"
        }
        val webmQualities = listOf("Best (CRF 15)" to 15, "High (CRF 24)" to 24, "Balanced (CRF 32)" to 32, "Small (CRF 40)" to 40)
        val webmQuality = javax.swing.JComboBox(webmQualities.map { it.first }.toTypedArray()).apply {
            selectedIndex = webmQualities.indexOfFirst { it.second == prefs.getInt("animWebmCrf", 24) }.coerceAtLeast(0)
            toolTipText = "VP9's constant quality: lower numbers look closer to the picture, higher ones make smaller files" +
                (webmPath?.let { " · FFmpeg: $it" } ?: " · needs FFmpeg with VP9 (libvpx) on the PATH or in C:\\ffmpeg\\bin – not found")
        }
        fun update() {
            val f = formatBox.selectedItem
            val webm = f == com.spielgrund.glitchr.export.AnimFormat.WEBM
            backgroundBox.isEnabled = f != com.spielgrund.glitchr.export.AnimFormat.PNG && !(webm && webmAlpha.isSelected)
            webmAlpha.isEnabled = webm
            webmQuality.isEnabled = webm
            val gif = f == com.spielgrund.glitchr.export.AnimFormat.GIF
            dither.isEnabled = gif
            loop.isEnabled = gif
            colors.isEnabled = gif
            onlyChanges.isEnabled = gif
            tolerance.isEnabled = gif && onlyChanges.isSelected
            levels.isEnabled = f == com.spielgrund.glitchr.export.AnimFormat.MP4 || webm
            encoderBox.isEnabled = f == com.spielgrund.glitchr.export.AnimFormat.MP4 && ffmpegPath != null
        }
        formatBox.addActionListener { update() }
        onlyChanges.addActionListener { update() }
        webmAlpha.addActionListener { update() }
        update()
        val form = JPanel(java.awt.GridBagLayout())
        val c = java.awt.GridBagConstraints().apply {
            insets = java.awt.Insets(3, 3, 3, 3)
            anchor = java.awt.GridBagConstraints.WEST
            fill = java.awt.GridBagConstraints.HORIZONTAL
        }
        val rows = listOf(
            "Format" to formatBox, "Size" to sizeBox, "Background" to backgroundBox, "MP4 encoder" to encoderBox, "Levels" to levels, "WebM quality" to webmQuality, "" to webmAlpha, "GIF colors" to colors, "Dithering" to dither,
            "" to onlyChanges, "Change tolerance" to tolerance, "" to loop,
            "" to JLabel("<html><span style='color:gray'>${t.frames} frames · ${t.fps} fps · ${timecode(t.frames, t.fps)}${if (t.beats) " · " + t.length() + " at " + bpmText(t.bpm) + " BPM" else ""}<br>" +
                "Background: under transparent parts (GIF and MP4 have none; PNG and WebM keep it)</span></html>"),
        )
        for ((row, pair) in rows.withIndex()) {
            c.gridy = row
            c.gridx = 0
            form.add(JLabel(pair.first), c)
            c.gridx = 1
            form.add(pair.second, c)
        }
        val answer = JOptionPane.showConfirmDialog(this, form, "Export animation", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
        if (answer != JOptionPane.OK_OPTION) return null
        val format = formatBox.selectedItem as com.spielgrund.glitchr.export.AnimFormat
        if (format == com.spielgrund.glitchr.export.AnimFormat.WEBM && webmPath == null) {
            JOptionPane.showMessageDialog(
                this, "WebM needs FFmpeg with VP9 (libvpx).\nInstall FFmpeg on the PATH or into C:\\ffmpeg\\bin and start GlitchR again.",
                "Export animation", JOptionPane.WARNING_MESSAGE,
            )
            return null
        }
        prefs.put("animFormat", format.name)
        prefs.putInt("animScale", scales[sizeBox.selectedIndex])
        prefs.putInt("animBackground", backgroundBox.selectedIndex)
        prefs.put("animDitherMode", (dither.selectedItem as com.spielgrund.glitchr.export.Dither).name)
        prefs.putInt("animColors", colors.value as Int)
        prefs.putBoolean("animOnlyChanges", onlyChanges.isSelected)
        prefs.putInt("animTolerance", tolerance.value as Int)
        prefs.putBoolean("animLoop", loop.isSelected)
        prefs.putBoolean("animFullRange", levels.selectedIndex == 1)
        if (ffmpegPath != null) prefs.putBoolean("animFfmpeg", encoderBox.selectedIndex == 0)
        prefs.putBoolean("animWebmAlpha", webmAlpha.isSelected)
        prefs.putInt("animWebmCrf", webmQualities[webmQuality.selectedIndex].second)
        return com.spielgrund.glitchr.export.ExportSettings(
            format = format,
            scale = scales[sizeBox.selectedIndex] / 100.0,
            background = if (backgroundBox.selectedIndex == 1) 0xFFFFFF else 0x000000,
            dither = dither.selectedItem as com.spielgrund.glitchr.export.Dither,
            loop = loop.isSelected,
            colors = colors.value as Int,
            onlyChanges = onlyChanges.isSelected,
            tolerance = tolerance.value as Int,
            fullRange = levels.selectedIndex == 1,
            ffmpeg = encoderBox.selectedIndex == 0,
            webmAlpha = webmAlpha.isSelected,
            webmCrf = webmQualities[webmQuality.selectedIndex].second,
        )
    }

    // ---------------------------------------------------------------- canvas size

    /**
     * Gives the document a new canvas of [width] × [height], where every old canvas point p
     * lies at p · [factor] + ([dx], [dy]); all layers, masks and keyframes go along (see [Resize]).
     */
    private fun resizeDocument(width: Int, height: Int, factor: Double, dx: Double, dy: Double, scaleSizes: Boolean = true) {
        if (!hasDocument || width < 1 || height < 1) return
        stopPlayback(rebuildEditor = false)
        commitHistory()
        // the fields hold the current frame's values: settle them on frame 0's, like saving does
        Animator.syncToFrame(layers, 0)
        com.spielgrund.glitchr.model.Resize(docWidth, docHeight, width, height, factor, dx, dy, scaleSizes).apply(layers)
        Animator.syncToFrame(layers, currentFrame)
        docWidth = width
        docHeight = height
        frameCache.invalidate()
        result = null
        resultImage = null
        showCurrentImage()
        SwingUtilities.invokeLater {
            canvas.fit()
            canvas.refreshOverlay()
        }
        rebuildEditor()
        refreshLayers()
        dirty = true
        requestRender()
        commitHistory()
        updateStatus()
    }

    /** Asks for a new canvas size and where the content stays (anchor); the content keeps its size. */
    private fun canvasSizeDialog() {
        if (!hasDocument) return
        val width = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(docWidth, 1, 30000, 1))
        val height = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(docHeight, 1, 30000, 1))
        // 3 × 3 anchor: where the old canvas sits in the new one
        var anchor = 4
        val group = javax.swing.ButtonGroup()
        val anchors = JPanel(java.awt.GridLayout(3, 3, 2, 2))
        val arrows = listOf("↖", "↑", "↗", "←", "•", "→", "↙", "↓", "↘")
        for (k in 0 until 9) anchors.add(JToggleButton(arrows[k], k == 4).apply {
            isFocusable = false
            margin = java.awt.Insets(2, 6, 2, 6)
            group.add(this)
            addActionListener { anchor = k }
        })
        val form = JPanel(java.awt.GridBagLayout())
        val c = java.awt.GridBagConstraints().apply {
            insets = java.awt.Insets(3, 3, 3, 3)
            anchor = java.awt.GridBagConstraints.WEST
        }
        listOf("Width" to width, "Height" to height, "Anchor" to anchors).forEachIndexed { row, (label, field) ->
            c.gridy = row
            c.gridx = 0
            form.add(JLabel(label), c)
            c.gridx = 1
            form.add(field, c)
        }
        c.gridy = 3
        c.gridx = 0
        c.gridwidth = 2
        form.add(JLabel("<html><span style='color:gray'>Now $docWidth × $docHeight px. Larger: empty (transparent) space around;<br>smaller: cut off at the sides away from the anchor.</span></html>"), c)
        if (JOptionPane.showConfirmDialog(this, form, "Canvas size", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return
        val w = width.value as Int
        val h = height.value as Int
        if (w == docWidth && h == docHeight) return
        val dx = (w - docWidth) * (anchor % 3) / 2.0
        val dy = (h - docHeight) * (anchor / 3) / 2.0
        resizeDocument(w, h, 1.0, kotlin.math.round(dx), kotlin.math.round(dy))
        status.text = "Canvas: $w × $h px"
    }

    /** Asks for a new size of canvas and content together, in pixels or percent, keeping the proportions. */
    private fun scaleDialog() {
        if (!hasDocument) return
        val percent = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(100.0, 1.0, 2000.0, 1.0))
        val width = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(docWidth, 1, 30000, 1))
        val height = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(docHeight, 1, 30000, 1))
        val sizes = javax.swing.JCheckBox("Scale sizes in the effects too", true).apply {
            toolTipText = "Radii, widths and distances in pixels grow and shrink with the picture, so the effects look the same"
        }
        // the three fields follow each other; the guard stops them from bouncing
        var updating = false
        fun from(f: Double) {
            if (updating) return
            updating = true
            percent.value = f * 100
            width.value = kotlin.math.max(1, kotlin.math.round(docWidth * f).toInt())
            height.value = kotlin.math.max(1, kotlin.math.round(docHeight * f).toInt())
            updating = false
        }
        percent.addChangeListener { from((percent.value as Double) / 100) }
        width.addChangeListener { if (!updating) from((width.value as Int).toDouble() / docWidth) }
        height.addChangeListener { if (!updating) from((height.value as Int).toDouble() / docHeight) }
        val form = JPanel(java.awt.GridBagLayout())
        val c = java.awt.GridBagConstraints().apply {
            insets = java.awt.Insets(3, 3, 3, 3)
            anchor = java.awt.GridBagConstraints.WEST
        }
        listOf("Size in %" to percent, "Width" to width, "Height" to height, "" to sizes).forEachIndexed { row, (label, field) ->
            c.gridy = row
            c.gridx = 0
            form.add(JLabel(label), c)
            c.gridx = 1
            form.add(field, c)
        }
        if (JOptionPane.showConfirmDialog(this, form, "Scale image", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return
        val f = (percent.value as Double) / 100
        val w = width.value as Int
        val h = height.value as Int
        if (w == docWidth && h == docHeight) return
        resizeDocument(w, h, f, 0.0, 0.0, sizes.isSelected)
        status.text = "Scaled to $w × $h px"
    }

    /** Scales canvas and content by [f] at once, sizes in the effects too, within the canvas limits (1 … 30000 px). */
    private fun scaleBy(f: Double) {
        if (!hasDocument) return
        val w = kotlin.math.round(docWidth * f).toInt()
        val h = kotlin.math.round(docHeight * f).toInt()
        if (w < 1 || h < 1 || w > 30000 || h > 30000) {
            status.text = "Can't scale to $w × $h px – the canvas must stay between 1 and 30000 px"
            return
        }
        resizeDocument(w, h, f, 0.0, 0.0)
        status.text = "Scaled to $w × $h px"
    }

    /** Shows the crop frame on the canvas, at first around the whole picture. */
    private fun startCrop() {
        if (!hasDocument) return
        stopPlayback()
        canvas.cropRect = java.awt.geom.Rectangle2D.Double(0.0, 0.0, docWidth.toDouble(), docHeight.toDouble())
        canvas.requestFocusInWindow()
        status.text = "Crop: drag the frame or its edges, or draw a new one · Enter or double-click: crop · Esc: cancel"
    }

    private fun finishCrop(apply: Boolean) {
        val r = canvas.cropRect ?: return
        canvas.cropRect = null
        val x = kotlin.math.round(r.x).toInt()
        val y = kotlin.math.round(r.y).toInt()
        val w = kotlin.math.round(r.x + r.width).toInt() - x
        val h = kotlin.math.round(r.y + r.height).toInt() - y
        if (!apply || w < 1 || h < 1 || (w == docWidth && h == docHeight)) {
            canvas.repaint()
            updateStatus()
            return
        }
        resizeDocument(w, h, 1.0, -x.toDouble(), -y.toDouble())
        status.text = "Cropped to $w × $h px"
    }

    // ---------------------------------------------------------------- files

    /**
     * Opens a `.glitchr` project; an image becomes a new document when none is open,
     * otherwise a new image layer (drag & drop, command line).
     */
    fun open(file: File) {
        if (ProjectFile.isProject(file)) {
            openProject(file)
            return
        }
        val img = readImage(file) ?: return
        if (hasDocument) addImageLayer(img, file.nameWithoutExtension) else newDocument(img, file.nameWithoutExtension)
    }

    private fun readImage(file: File): BufferedImage? = try {
        (ImageIO.read(file) ?: throw IllegalArgumentException("Unknown image format")).also {
            prefs.put(PREF_DIR, file.parent ?: "")
        }
    } catch (e: Exception) {
        JOptionPane.showMessageDialog(this, "“${file.name}” could not be opened:\n${e.message}", "Open", JOptionPane.ERROR_MESSAGE)
        null
    }

    /** Starts a new document with [img] as its only layer; the canvas gets the picture's size. */
    private fun newDocument(img: BufferedImage, name: String) =
        newDocument(img.width, img.height, name, ImageLayer(Pixels.of(img)).apply { this.name = shortName(name) })

    /** Starts a new document of the given canvas size with [first] as its only layer, or none. */
    private fun newDocument(width: Int, height: Int, name: String, first: Layer?) {
        commitTimer.stop()
        history.clear()
        stopPlayback(rebuildEditor = false)
        layers.clear()
        timeline = null
        currentFrame = 0
        frameCache.invalidate()
        docWidth = width
        docHeight = height
        docName = name
        projectFile = null
        result = null
        resultImage = null
        originalButton.isSelected = false
        first?.let(layers::add)
        select(first)
        showCurrentImage()
        SwingUtilities.invokeLater {
            canvas.fit()
            canvas.refreshOverlay()
        }
        requestRender()
        history.commit(capture())
        updateUndoItems()
        dirty = false
        updateStatus()
    }

    /**
     * Closes the document and returns to the empty start: the next image opened, dropped
     * or pasted starts a new document of its own size.
     */
    private fun closeDocument() {
        if (!hasDocument || !confirmDiscard()) return
        commitTimer.stop()
        generation.incrementAndGet() // renders still running won't show up anymore
        history.clear()
        stopPlayback(rebuildEditor = false)
        layers.clear()
        timeline = null
        currentFrame = 0
        frameCache.invalidate()
        docWidth = 0
        docHeight = 0
        docName = "image"
        projectFile = null
        result = null
        resultImage = null
        originalButton.isSelected = false
        select(null)
        showCurrentImage()
        canvas.refreshOverlay()
        updateUndoItems()
        dirty = false
        updateStatus()
        status.text = "Closed – paste (Ctrl+V), open or drop an image to start"
    }

    /**
     * Asks for the size of a new, empty canvas and what to start it with (nothing or a
     * generator; [preset] preselects one). The size is remembered for next time.
     */
    private fun newDialog(preset: Generator? = null) {
        val limit = 30_000
        fun spinner(value: Int) = javax.swing.JSpinner(javax.swing.SpinnerNumberModel(value.coerceIn(1, limit), 1, limit, 1))
        val width = spinner(prefs.getInt(PREF_NEW_WIDTH, 1920))
        val height = spinner(prefs.getInt(PREF_NEW_HEIGHT, 1080))
        val sizes = listOf(
            "Custom size" to null, "HD 1920 × 1080" to (1920 to 1080), "4K 3840 × 2160" to (3840 to 2160),
            "Square 1080 × 1080" to (1080 to 1080), "Square 2048 × 2048" to (2048 to 2048),
            "Portrait 1080 × 1920" to (1080 to 1920), "A4 300 dpi 2480 × 3508" to (2480 to 3508),
        )
        val sizeBox = javax.swing.JComboBox(sizes.map { it.first }.toTypedArray()).apply {
            addActionListener {
                sizes[selectedIndex].second?.let { (w, h) -> width.value = w; height.value = h }
            }
        }
        val contents = listOf("Empty (transparent)") + Generators.all.map { it.name }
        val contentBox = javax.swing.JComboBox(contents.toTypedArray()).apply {
            selectedIndex = preset?.let { Generators.all.indexOf(it) + 1 } ?: 0
        }
        val form = JPanel(java.awt.GridBagLayout())
        val c = java.awt.GridBagConstraints().apply {
            insets = java.awt.Insets(3, 3, 3, 3)
            anchor = java.awt.GridBagConstraints.WEST
            fill = java.awt.GridBagConstraints.HORIZONTAL
        }
        val rows = listOf("Preset" to sizeBox, "Width (px)" to width, "Height (px)" to height, "Content" to contentBox)
        for ((row, pair) in rows.withIndex()) {
            c.gridy = row
            c.gridx = 0
            c.weightx = 0.0
            form.add(JLabel(pair.first), c)
            c.gridx = 1
            c.weightx = 1.0
            form.add(pair.second, c)
        }
        val answer = JOptionPane.showConfirmDialog(this, form, "New canvas", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE)
        if (answer != JOptionPane.OK_OPTION || !confirmDiscard()) return
        val w = width.value as Int
        val h = height.value as Int
        prefs.putInt(PREF_NEW_WIDTH, w)
        prefs.putInt(PREF_NEW_HEIGHT, h)
        val generator = Generators.all.getOrNull(contentBox.selectedIndex - 1)
        newDocument(w, h, generator?.name?.lowercase() ?: "new", generator?.let(::GeneratorLayer))
    }

    private fun imageChooser(title: String, withProjects: Boolean) = JFileChooser(prefs.get(PREF_DIR, null)).apply {
        dialogTitle = title
        val suffixes = ImageIO.getReaderFileSuffixes()
        if (withProjects) {
            addChoosableFileFilter(FileNameExtensionFilter("Images and GlitchR projects", ProjectFile.EXTENSION, *suffixes))
            addChoosableFileFilter(FileNameExtensionFilter("GlitchR project (.${ProjectFile.EXTENSION})", ProjectFile.EXTENSION))
        }
        addChoosableFileFilter(FileNameExtensionFilter("Images", *suffixes))
        fileFilter = choosableFileFilters[1]
        isMultiSelectionEnabled = !withProjects
    }

    /** Opens a project, or an image as a new document. */
    private fun openDialog() {
        val chooser = imageChooser("Open", withProjects = true)
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        val file = chooser.selectedFile
        if (ProjectFile.isProject(file)) {
            openProject(file)
            return
        }
        if (!confirmDiscard()) return
        readImage(file)?.let { newDocument(it, file.nameWithoutExtension) }
    }

    /** Adds one or more pictures as image layers (or starts a document with the first). */
    private fun insertImageDialog() {
        val chooser = imageChooser("Insert image as layer", withProjects = false)
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        chooser.selectedFiles.ifEmpty { arrayOf(chooser.selectedFile) }.forEach(::open)
    }

    private fun exportDialog() {
        val out = result ?: return
        val png = FileNameExtensionFilter("PNG", "png")
        val jpg = FileNameExtensionFilter("JPEG (95 %)", "jpg", "jpeg")
        val chooser = JFileChooser(prefs.get(PREF_DIR, null)).apply {
            addChoosableFileFilter(png)
            addChoosableFileFilter(jpg)
            fileFilter = png
            selectedFile = File(currentDirectory, "${docName}_glitch.png")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return
        var file = chooser.selectedFile
        val ext = file.extension.lowercase()
        if (ext !in setOf("png", "jpg", "jpeg")) {
            file = File(file.path + if (chooser.fileFilter == jpg) ".jpg" else ".png")
        }
        if (file.exists() && JOptionPane.showConfirmDialog(this, "Overwrite \"${file.name}\"?", "Export", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        try {
            if (file.extension.lowercase() == "png") ImageIO.write(out.toImage(), "png", file)
            else writeJpeg(onWhite(out), file)
            prefs.put(PREF_DIR, file.parent ?: "")
            status.text = "Exported: ${file.absolutePath}"
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(this, "Saving failed:\n${e.message}", "Export", JOptionPane.ERROR_MESSAGE)
        }
    }

    private fun onWhite(p: Pixels) = ImageClipboard.onWhite(p)

    private fun writeJpeg(img: BufferedImage, file: File) {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        ImageIO.createImageOutputStream(file).use { stream ->
            writer.output = stream
            val param = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = 0.95f
            }
            writer.write(null, IIOImage(img, null, null), param)
        }
        writer.dispose()
    }

    private fun paste() {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        try {
            when {
                clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor) ->
                    (clipboard.getData(DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>().forEach(::open)
                else -> {
                    // PNG first, so transparency from other programs survives
                    val img = ImageClipboard.read(clipboard)
                    if (img == null) status.text = "No image on the clipboard"
                    else if (hasDocument) addImageLayer(img, "Pasted") else newDocument(img, "pasted")
                }
            }
        } catch (e: Exception) {
            status.text = "Paste failed: ${e.message}"
        }
    }

    /** The result to the clipboard: as PNG with transparency, and on white for programs without PNG. */
    private fun copy() {
        val out = result ?: return
        ImageClipboard.copy(out, Toolkit.getDefaultToolkit().systemClipboard)
        status.text = "Result copied to the clipboard (with transparency)"
    }

    /** Asks to save unsaved changes; false means the user cancelled. */
    private fun confirmDiscard(): Boolean {
        if (!dirty || !hasDocument) return true
        val answer = JOptionPane.showConfirmDialog(
            this, "Save changes to “${projectName()}”?", "GlitchR",
            JOptionPane.YES_NO_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE,
        )
        return when (answer) {
            JOptionPane.YES_OPTION -> save()
            JOptionPane.NO_OPTION -> true
            else -> false
        }
    }

    // ---------------------------------------------------------------- projects

    private fun projectName() = projectFile?.name ?: "Untitled"

    private fun updateTitle() {
        title = "${if (dirty) "● " else ""}${projectName()} – ${shortName(docName, 48)} – GlitchR"
    }

    private fun openProject(file: File) {
        if (!confirmDiscard()) return
        val state = try {
            ProjectFile.load(file)
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(this, "“${file.name}” could not be opened:\n${e.message}", "Open", JOptionPane.ERROR_MESSAGE)
            return
        }
        prefs.put(PREF_DIR, file.parent ?: "")
        commitTimer.stop()
        history.clear()
        originalButton.isSelected = false
        restore(state)
        history.commit(capture())
        updateUndoItems()
        projectFile = file
        dirty = false
        SwingUtilities.invokeLater {
            canvas.fit()
            canvas.refreshOverlay()
        }
        status.text = "Opened: ${file.absolutePath}"
    }

    private fun save(): Boolean = projectFile?.let(::writeProject) ?: saveAs()

    private fun saveAs(): Boolean {
        if (!hasDocument) return false
        val chooser = JFileChooser(projectFile?.parentFile ?: prefs.get(PREF_DIR, null)?.let(::File)).apply {
            dialogTitle = "Save project as"
            fileFilter = FileNameExtensionFilter("GlitchR project (.${ProjectFile.EXTENSION})", ProjectFile.EXTENSION)
            selectedFile = projectFile ?: File(currentDirectory, "$docName.${ProjectFile.EXTENSION}")
        }
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return false
        val chosen = chooser.selectedFile
        val file = if (ProjectFile.isProject(chosen)) chosen else File(chosen.parentFile, "${chosen.name}.${ProjectFile.EXTENSION}")
        if (file.exists() && file != projectFile) {
            val answer = JOptionPane.showConfirmDialog(this, "“${file.name}” already exists. Replace it?", "GlitchR", JOptionPane.YES_NO_OPTION)
            if (answer != JOptionPane.YES_OPTION) return false
        }
        return writeProject(file)
    }

    private fun writeProject(file: File): Boolean {
        if (!hasDocument) return false
        commitHistory()
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.WAIT_CURSOR)
        return try {
            ProjectFile.save(capture(), file)
            projectFile = file
            dirty = false
            prefs.put(PREF_DIR, file.parent ?: "")
            status.text = "Saved: ${file.absolutePath}"
            true
        } catch (e: Exception) {
            JOptionPane.showMessageDialog(this, "Saving failed:\n${e.message}", "GlitchR", JOptionPane.ERROR_MESSAGE)
            false
        } finally {
            cursor = java.awt.Cursor.getDefaultCursor()
        }
    }

    private inner class FileDropHandler : TransferHandler() {
        override fun canImport(support: TransferSupport) = support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)

        override fun importData(support: TransferSupport): Boolean {
            if (!canImport(support)) return false
            val files = (support.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*>).filterIsInstance<File>()
            if (files.isEmpty()) return false
            // a project replaces everything; pictures are all added as layers
            SwingUtilities.invokeLater { files.forEach(::open) }
            return true
        }
    }
}
