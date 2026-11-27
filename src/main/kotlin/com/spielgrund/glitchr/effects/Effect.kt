package com.spielgrund.glitchr.effects

import com.spielgrund.glitchr.image.Pixels

/** A setting of an effect. All values are stored as Int; the editor is built from these definitions. */
sealed class Param(val key: String, val label: String, val default: Int, val tip: String?) {
    /** Shown only while the choice [Pair.first] has one of the values [Pair.second] (see [shownWhen]); null: always. */
    var shownFor: Pair<String, Set<Int>>? = null
        private set

    /** This setting, shown in the editor only while the choice [key] has one of [values]. */
    fun shownWhen(key: String, vararg values: Int) = apply { shownFor = key to values.toSet() }

    /**
     * [max] is the upper end of the slider; with [canvasMax] the editor uses the larger
     * side of the canvas instead (for lengths that should be able to span the whole picture).
     * With [decimals], the stored whole number is shown with that many decimal places
     * (decimals = 1: 125 is 12.5). [transform] marks positions, shifts and scales; angles are the
     * sliders in degrees – both can be set to move in whole steps in animations (see [rotation]).
     */
    class Slider(
        key: String, label: String, val min: Int, val max: Int, default: Int,
        val unit: String = "", tip: String? = null, val canvasMax: Boolean = false, val decimals: Int = 0,
        val transform: Boolean = false,
    ) : Param(key, label, default, tip) {
        /** Upper end of the slider on a [width]×[height] canvas. */
        fun maxFor(width: Int, height: Int) =
            if (canvasMax) kotlin.math.max(min + 1, kotlin.math.max(width, height) * Math.pow(10.0, decimals.toDouble()).toInt()) else max

        /** An angle: in degrees. */
        val rotation get() = unit.trim() == "°"
    }

    /**
     * One of [options], stored as its index. With [order] the menu shows them in that order (indices
     * into [options]) – so options can be regrouped without changing what stored values mean.
     */
    class Choice(key: String, label: String, val options: List<String>, default: Int = 0, tip: String? = null, val order: List<Int>? = null) :
        Param(key, label, default, tip) {
        /** The option indices in menu order. */
        val shown get() = order ?: options.indices.toList()
    }

    class Toggle(key: String, label: String, default: Boolean, tip: String? = null) :
        Param(key, label, if (default) 1 else 0, tip)

    /** A line of text; stored separately from the numbers (see [Values.text]). */
    open class Text(key: String, label: String, val defaultText: String, tip: String? = null) : Param(key, label, 0, tip)

    /** A color ramp (see [ColorRamp]); stored as text, edited in a gradient editor. */
    class Ramp(key: String, label: String, defaultText: String, tip: String? = null) : Text(key, label, defaultText, tip)

    /** Tone curves (see [Curves]); stored as text, edited in a curve editor. */
    class Curve(key: String, label: String, tip: String? = null, defaultText: String = "", val single: Boolean = false) : Text(key, label, defaultText, tip)

    /** An own symbol pasted in (see [CustomIcon]): SVG or a black-and-white picture, stored as text. */
    class Icon(key: String, label: String, tip: String? = null) : Text(key, label, "", tip)

    /** A 3D model pasted in or opened (see [Mesh]): OBJ text. */
    class Model(key: String, label: String, tip: String? = null) : Text(key, label, "", tip)

    /** A reference picture pasted in or opened (see [PaletteTransfer]); stored as text. */
    class Picture(key: String, label: String, tip: String? = null) : Text(key, label, "", tip)

    /** Points on the canvas (see [PointList]): added and removed in a list, moved by dragging in the picture. */
    class Points(key: String, label: String, defaultText: String, tip: String? = null, val activeWhen: Pair<String, Int>? = null) : Text(key, label, defaultText, tip)

    /**
     * Strokes drawn on the canvas (see [FlowStrokes]); stored as text, edited by dragging in the picture.
     * With [activeWhen] (setting, value) only drawn while that setting has that value – like [Points].
     */
    class Flow(key: String, label: String, tip: String? = null, val activeWhen: Pair<String, Int>? = null) : Text(key, label, "", tip)

    /** A heading that starts a new group of settings in the editor; stores nothing meaningful. */
    class Heading(key: String, label: String) : Param(key, label, 0, null)

    /** An RGB color, stored as 0xRRGGBB. */
    class Color(key: String, label: String, default: Int, tip: String? = null) :
        Param(key, label, default and 0xFFFFFF, tip)
}

/** Read access to the settings of one layer: numbers, and texts for [Param.Text]. */
class Values(private val map: Map<String, Int>, private val texts: Map<String, String> = emptyMap()) {
    operator fun get(key: String): Int = map[key] ?: error("Unknown parameter $key")
    fun bool(key: String) = get(key) != 0
    fun text(key: String): String = texts[key] ?: ""
}

/**
 * A destructive image effect. [apply] never modifies its input and returns new pixels
 * of the same size. The same input, values and seed always give the same result.
 */
abstract class Effect(val id: String, val name: String, val description: String) {
    abstract val params: List<Param>

    /** Whether [apply] uses the seed, i.e. whether "Reroll" makes sense. */
    open val random = true

    /**
     * A point on the canvas that dragging moves, stored in two slider settings as pixels
     * from the canvas middle (see [CanvasHandle]); null if the effect has none.
     */
    open val canvasHandle: CanvasHandle? = null

    abstract fun apply(src: Pixels, v: Values, seed: Long): Pixels

    fun defaults(): MutableMap<String, Int> = params.associateTo(LinkedHashMap()) { it.key to it.default }

    fun textDefaults(): MutableMap<String, String> =
        params.filterIsInstance<Param.Text>().associateTo(LinkedHashMap()) { it.key to it.defaultText }

    /** Default settings as [Values], e.g. for tests. */
    fun defaultValues(changes: Map<String, Int> = emptyMap(), texts: Map<String, String> = emptyMap()) =
        Values(defaults().apply { putAll(changes) }, textDefaults().apply { putAll(texts) })

    override fun toString() = name
}

/**
 * Two slider settings ([xKey], [yKey]) that a handle on the canvas moves: in pixels from the canvas middle,
 * or with [percent] in percent of half the canvas width and height, so ±100 % is its edge.
 */
data class CanvasHandle(val xKey: String, val yKey: String, val percent: Boolean = false)

/**
 * How a name sorts in the menus: alphabetical, letters without their accents (Moiré as Moire),
 * a space before letters (“Color fill” before “Colorbands”).
 */
internal fun menuOrder(name: String) =
    java.text.Normalizer.normalize(name.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}"), "")

/** A group of effects in the menu. */
class EffectCategory(val name: String, val effects: List<Effect>)

/** All available effects, grouped and in menu order: the groups and the effects in them alphabetical. */
object Effects {
    val categories: List<EffectCategory> = listOf(
        EffectCategory("Glitch", listOf(PixelSort, PixelBleed, PixelStretch, DepthSort, Codec, Datamosh, BlockGlitch, Bitcrush, RgbDistort, SliceShift, SlitScan, Scanner)),
        EffectCategory("Distort & Repeat", listOf(Offset, Transform, Grid, Tiling, BreakOpen, Shatter, Displace, Flow, FlowSmooth, Turbulence, Twist, Polar, Tunnel, TunnelTransform, Sphere, Kaleidoscope, WaterReflection, Feedback, BlobEcho, Surf, Uzumaki, Morph, RisingPixels, PixelRain, SphereTransform, Flag, MonsterWave, FlatSphere, Puppet)),
        EffectCategory("Color & Sharpness", listOf(ColorCorrect, CurvesEffect, ColorCompressor, SoftLightStack, Ramp, LabColor, PaletteTransfer, ReduceColors, Dither, Filler, Blur, Sharpen, MinMax, Grain, Glow, LightStreaks, LightRays, LightLeaks, DropShadow, H264Prep, Mp4Preview)),
        EffectCategory("Keying", listOf(LumaKey, ColorKey, FindKey)),
        EffectCategory("Growth & Simulation", listOf(Grow, Horns, Bubbles, DiffGrowth, Erosion, ErosionFast, ErosionFlow, InkFill, Bleed)),
        EffectCategory("Patterns & Generative", listOf(NoiseField, ColorPattern, Geometric, MoireFilter, Generative, GridModules, Characters, CarsonType, Ridgelines, Particles, UvTexture, FeverDream, StickerFace)),
        EffectCategory("Material & Optics", listOf(Glass, Metal, Hologram, Lens, BlackHole, Television, Fire, Fireflies, FreezeOver, Luminescence, GalaxySkin, Liquid, Slime, ThinFilm)),
        EffectCategory("Depth (2.5D)", listOf(ZMap, Fog, Wiggle, Dolly, DepthBlur)),
        EffectCategory("Time", listOf(TimeFeedback, TimeBlend, TimeDifference, TimeDisplace, RgbTimeSplit, BlockTimeGlitch, Stutter, TimeGrid, Persistence, OnionSkin, Flicker, Beat, MotionDatamosh, MotionBlur)),
    ).map { c -> EffectCategory(c.name, c.effects.sortedBy { menuOrder(it.name) }) }.sortedBy { menuOrder(it.name) }

    val all: List<Effect> = categories.flatMap { it.effects }

    fun byId(id: String) = all.first { it.id == id }
}

/** Channel choice shared by several effects. */
internal val channelOptions = listOf("All channels", "Red", "Green", "Blue", "Random channel")

/**
 * Writes the [bits] (see [channelBits]) of [moved] into [target]. All channels copy the
 * whole pixel including transparency; single channels make the pixel at least as opaque
 * as the moved one, so shifted channels also show outside the picture.
 */
internal fun mergeChannels(target: Int, moved: Int, bits: Int): Int {
    if (bits == 0x00FFFFFF) return moved
    val alpha = kotlin.math.max(target ushr 24, moved ushr 24)
    return (alpha shl 24) or (((target and bits.inv()) or (moved and bits)) and 0x00FFFFFF)
}

/** Bit mask of the RGB bits to write for a channel choice (see [channelOptions]). */
internal fun channelBits(choice: Int, random: kotlin.random.Random): Int = when (if (choice == 4) 1 + random.nextInt(3) else choice) {
    1 -> 0x00FF0000
    2 -> 0x0000FF00
    3 -> 0x000000FF
    else -> 0x00FFFFFF
}

/** What a [TimeEffect] can see of the animation: its own input at other frames. */
interface FrameInput {
    /** The frame being rendered. */
    val frame: Int
    val frameCount: Int

    /** The picture this effect receives at frame [f] (0 until [frameCount]). */
    fun at(f: Int): Pixels

    /** Frames per second of the animation. */
    val fps: Double get() = 25.0

    /** The animation's tempo in beats per minute. */
    val bpm: Double get() = 120.0
}

/**
 * An effect whose canvas points (see [Param.Points]) can be posed: while [posing], the canvas shows and
 * drags every point at its posed place – its resting place plus an offset kept in two sliders (in
 * hundredths of a percent of the canvas width and height), so the pose can be animated with keyframes.
 */
interface PosablePoints {
    /** The key of the points that are posed. */
    val pointsKey: String

    /** Whether dragging poses the points (instead of placing them). */
    fun posing(values: Map<String, Int>): Boolean

    /** The sliders holding point [index]'s offset across and down, or null for points without them. */
    fun offsetKeys(index: Int): Pair<String, String>?

    /** A choice that shows the sliders of one point: set to the point being dragged; null if there is none. */
    val pointChoiceKey: String? get() = null
}

/**
 * An effect that also sees the picture below its layer – the canvas its group is laid over –
 * e.g. to blend or morph between the two. Null where there is none (an adjustment layer: its
 * picture already is everything below).
 */
interface UsesBelow {
    fun apply(src: Pixels, below: Pixels?, v: Values, seed: Long, frames: FrameInput?): Pixels
}

/**
 * An effect that works with the frames before or after the current one: it gets its own
 * input at other frames through [FrameInput]. Without an animation [frames] is null and
 * every other frame is the current picture.
 */
abstract class TimeEffect(id: String, name: String, description: String) : Effect(id, name, description) {
    abstract fun apply(src: Pixels, v: Values, seed: Long, frames: FrameInput?): Pixels

    override fun apply(src: Pixels, v: Values, seed: Long) = apply(src, v, seed, null)
}

/** "At the ends" of the time effects: what lies before the first and after the last frame. */
internal fun endsParam() = Param.Choice(
    "ends", "At the ends", listOf("Hold first/last frame", "Loop"), 1,
    "Before the first and after the last frame: the first or last one again, or the other end of the animation (for loops)",
)

/** The input [offset] frames away from the current one; [src] itself without an animation. */
internal fun FrameInput?.offset(src: Pixels, offset: Int, loop: Boolean): Pixels {
    if (this == null || offset == 0 || frameCount <= 1) return src
    val f = if (loop) Math.floorMod(frame + offset, frameCount) else (frame + offset).coerceIn(0, frameCount - 1)
    return if (f == frame) src else at(f)
}
