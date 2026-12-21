package com.spielgrund.glitchr.ui

import java.awt.Dimension
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSeparator
import javax.swing.JSlider
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities

/** Whether an animatable setting has keyframes, and one at the current frame. */
enum class KeyState { NONE, ANIMATED, KEY }

/**
 * Animation of one setting in the editor: a diamond before its label shows [state]
 * (◆ keyframe here, ◇ animated, a faint ◇ not animated yet), clicking it calls [toggle],
 * right-clicking the row opens [menu].
 */
class AnimHook(val state: () -> KeyState, val toggle: () -> Unit, val menu: () -> javax.swing.JPopupMenu)

/**
 * The diamond before an animatable setting; [refresh] after the frame or the keyframes changed.
 * Not animated it is an empty grey outline, lit up under the mouse, so it shows where to click.
 */
class KeyMarker(private val hook: AnimHook) : JComponent() {
    private var state = KeyState.NONE
    private var hover = false

    init {
        preferredSize = Dimension(14, 14)
        minimumSize = preferredSize
        cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) hook.toggle()
            }
            override fun mouseEntered(e: MouseEvent) { hover = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hover = false; repaint() }
        })
        refresh()
    }

    fun refresh() {
        state = hook.state()
        toolTipText = when (state) {
            KeyState.NONE -> "Not animated – click: keyframe at this frame"
            KeyState.ANIMATED -> "Animated – click: keyframe at this frame"
            KeyState.KEY -> "Keyframe at this frame – click: remove it"
        }
        repaint()
    }

    override fun paintComponent(g: java.awt.Graphics) {
        val g2 = g.create() as java.awt.Graphics2D
        g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(java.awt.RenderingHints.KEY_STROKE_CONTROL, java.awt.RenderingHints.VALUE_STROKE_PURE)
        val accent = javax.swing.UIManager.getColor("Component.accentColor") ?: java.awt.Color(0x4C9AFF)
        val faint = javax.swing.UIManager.getColor("Label.disabledForeground") ?: java.awt.Color(0x808080)
        val cx = width / 2.0
        val cy = height / 2.0
        val r = 4.5
        val diamond = java.awt.geom.Path2D.Double().apply {
            moveTo(cx, cy - r); lineTo(cx + r, cy); lineTo(cx, cy + r); lineTo(cx - r, cy); closePath()
        }
        when (state) {
            KeyState.KEY -> { g2.color = accent; g2.fill(diamond); g2.draw(diamond) }
            KeyState.ANIMATED -> { g2.color = accent; g2.stroke = java.awt.BasicStroke(1.5f); g2.draw(diamond) }
            KeyState.NONE -> { g2.color = if (hover) accent else faint; g2.stroke = java.awt.BasicStroke(1f); g2.draw(diamond) }
        }
        g2.dispose()
    }
}

/** Two-column form (label | control) with section headings. */
class Form : JPanel(GridBagLayout()) {
    private var row = 0

    /** The diamonds of the animatable rows, to update them when the frame changes. */
    val markers = mutableListOf<KeyMarker>()

    fun section(title: String) {
        val label = JLabel(title).apply { font = font.deriveFont(Font.BOLD) }
        add(label, gbc(0, 2).apply { insets = Insets(if (row == 0) 4 else 14, 0, 2, 0) })
        add(JSeparator(), gbc(0, 2).apply { insets = Insets(0, 0, 4, 0) })
    }

    /** A plain line between groups of settings, without a title. */
    fun separator() = add(JSeparator(), gbc(0, 2).apply { insets = Insets(10, 0, 4, 0) })

    fun row(label: String, control: JComponent, tip: String? = null, anim: AnimHook? = null) {
        val l = JLabel(label)
        tip?.let { l.toolTipText = it; control.toolTipText = it }
        // labels without a diamond keep its place free, so all labels line up
        if (anim == null) l.border = javax.swing.BorderFactory.createEmptyBorder(0, 16, 0, 0)
        add(withMarker(l, anim, control), gbc(0, 1).apply { weightx = 0.0; insets = Insets(2, 0, 2, 8) })
        add(control, gbc(1, 1))
    }

    fun full(control: JComponent, anim: AnimHook? = null) = add(withMarker(control, anim, control), gbc(0, 2))

    /** [label] with the diamond before it; right-clicking the label or [control] opens the animation menu. */
    private fun withMarker(label: JComponent, anim: AnimHook?, control: JComponent): JComponent {
        if (anim == null) return label
        val marker = KeyMarker(anim).also(markers::add)
        val popup = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = show(e)
            override fun mouseReleased(e: MouseEvent) = show(e)
            private fun show(e: MouseEvent) {
                if (e.isPopupTrigger) anim.menu().show(e.component, e.x, e.y)
            }
        }
        fun install(c: java.awt.Component) {
            c.addMouseListener(popup)
            (c as? java.awt.Container)?.components?.forEach(::install)
        }
        install(label)
        if (control !== label) install(control)
        install(marker)
        return JPanel(java.awt.BorderLayout(2, 0)).apply {
            isOpaque = false
            add(marker, java.awt.BorderLayout.WEST)
            add(label, java.awt.BorderLayout.CENTER)
        }
    }

    /** Pushes the rows to the top. */
    fun end() = add(JPanel().apply { isOpaque = false }, gbc(0, 2).apply { weighty = 1.0; fill = GridBagConstraints.BOTH })

    private fun gbc(x: Int, span: Int) = GridBagConstraints().apply {
        gridx = x
        gridy = if (x + span >= 2) row++ else row
        gridwidth = span
        weightx = 1.0
        fill = GridBagConstraints.HORIZONTAL
        anchor = GridBagConstraints.WEST
        insets = Insets(2, 0, 2, 0)
    }
}

/** A color swatch with its hex value; clicking it opens a color chooser. [onChange] gets 0xRRGGBB. */
class ColorField(rgb: Int, private val title: String, private val onChange: (Int) -> Unit) : javax.swing.JButton() {
    private var rgb = rgb and 0xFFFFFF

    init {
        horizontalAlignment = LEFT
        toolTipText = "Click to choose the color"
        update()
        addActionListener {
            val chosen = javax.swing.JColorChooser.showDialog(this, title, java.awt.Color(this.rgb)) ?: return@addActionListener
            this.rgb = chosen.rgb and 0xFFFFFF
            update()
            onChange(this.rgb)
        }
    }

    private fun update() {
        text = "#%06X".format(rgb)
        icon = object : javax.swing.Icon {
            override fun getIconWidth() = 28
            override fun getIconHeight() = 14
            override fun paintIcon(c: java.awt.Component?, g: java.awt.Graphics, x: Int, y: Int) {
                g.color = java.awt.Color(rgb)
                g.fillRect(x, y, iconWidth, iconHeight)
                g.color = java.awt.Color.GRAY
                g.drawRect(x, y, iconWidth - 1, iconHeight - 1)
            }
        }
    }
}

/** The modifier keys held during the latest key or mouse event anywhere in the program – the spinner arrows repeat from a timer, which carries none. */
private object HeldKeys {
    @Volatile
    var modifiers = 0
        private set

    init {
        java.awt.Toolkit.getDefaultToolkit().addAWTEventListener(
            { e -> if (e is java.awt.event.InputEvent) modifiers = e.modifiersEx },
            java.awt.AWTEvent.KEY_EVENT_MASK or java.awt.AWTEvent.MOUSE_EVENT_MASK,
        )
    }

    val shift get() = modifiers and java.awt.event.InputEvent.SHIFT_DOWN_MASK != 0
    val alt get() = modifiers and java.awt.event.InputEvent.ALT_DOWN_MASK != 0
}

/**
 * A spinner model that steps in whole numbers (shown value), in tens with Shift held and – for
 * values with decimals – in tenths with Alt held; it lands on the step's grid (12.37 goes up to 13).
 */
private class StepModel(value: Number, minimum: Number, maximum: Number, private val factor: Double) :
    SpinnerNumberModel(value, minimum as Comparable<*>, maximum as Comparable<*>, if (factor == 1.0) 1 else 1 / factor) {
    // (the bounds stay of the value's own type, whole numbers or not, so the model can compare them)
    private val min = minimum.toDouble()
    private val max = maximum.toDouble()

    override fun getNextValue(): Any? = stepped(1)

    override fun getPreviousValue(): Any? = stepped(-1)

    private fun stepped(direction: Int): Any? {
        val v = (number as Number).toDouble()
        val step = when {
            HeldKeys.shift -> 10.0
            HeldKeys.alt && factor >= 10 -> 0.1
            else -> 1.0
        }
        // the next point of the step's grid in that direction (a little slack against rounding)
        val n = v / step
        val next = (if (direction > 0) kotlin.math.floor(n + 1e-6) + 1 else kotlin.math.ceil(n - 1e-6) - 1) * step
        var result = Math.round(next * factor) / factor
        if (direction > 0 && v >= max || direction < 0 && v <= min) return null
        result = result.coerceIn(min, max)
        return if (factor == 1.0) result.toInt() else result
    }
}

/**
 * Slider with a number field for a whole-number value; double-clicking the slider resets it to
 * [default], [onChange] is called with every new value. With [decimals], the field shows the
 * value divided by 10^decimals. The field's arrows (and the arrow keys) step by 1 of the shown
 * value, by 10 with Shift and by 0.1 with Alt (see [StepModel]).
 */
class SliderField(
    min: Int, max: Int, value: Int, private val default: Int, unit: String = "", decimals: Int = 0, onChange: (Int) -> Unit,
) : JPanel(GridBagLayout()) {
    private val factor = Math.pow(10.0, decimals.toDouble())
    private val slider = JSlider(min, max, value.coerceIn(min, max))
    private val spinner = if (decimals == 0) JSpinner(StepModel(value.coerceIn(min, max), min, max, 1.0))
    else JSpinner(StepModel(value.coerceIn(min, max) / factor, min / factor, max / factor, factor)).apply {
        editor = JSpinner.NumberEditor(this, "0." + "0".repeat(decimals))
    }

    /** The spinner's value as stored whole number. */
    private val spinnerValue get() = ((spinner.value as Number).toDouble() * factor).let { Math.round(it).toInt() }

    init {
        isOpaque = false
        slider.preferredSize = Dimension(80, slider.preferredSize.height)
        (spinner.editor as JSpinner.DefaultEditor).textField.columns = 4 + decimals
        slider.addChangeListener {
            if (spinnerValue != slider.value) spinner.value = if (decimals == 0) slider.value else slider.value / factor
        }
        spinner.addChangeListener {
            val v = spinnerValue
            if (slider.value != v) slider.value = v
            onChange(v)
        }
        slider.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && SwingUtilities.isLeftMouseButton(e)) slider.value = default
            }
        })
        slider.toolTipText = "Double-click: default value"
        add(slider, GridBagConstraints().apply { weightx = 1.0; fill = GridBagConstraints.HORIZONTAL })
        add(spinner, GridBagConstraints().apply { insets = Insets(0, 4, 0, 0) })
        if (unit.isNotBlank()) add(JLabel(unit.trim()), GridBagConstraints().apply { insets = Insets(0, 3, 0, 0) })
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        slider.isEnabled = enabled
        spinner.isEnabled = enabled
    }

    override fun setToolTipText(text: String?) {
        super.setToolTipText(text)
        spinner.toolTipText = text
    }
}
