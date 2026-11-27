package com.spielgrund.glitchr.project

import com.google.gson.GsonBuilder
import com.spielgrund.glitchr.effects.Effects
import com.spielgrund.glitchr.effects.Generators
import com.spielgrund.glitchr.effects.Param
import com.spielgrund.glitchr.image.Pixels
import com.spielgrund.glitchr.model.BlendMode
import com.spielgrund.glitchr.model.DocState
import com.spielgrund.glitchr.model.Easing
import com.spielgrund.glitchr.model.Keyframe
import com.spielgrund.glitchr.model.Timeline
import com.spielgrund.glitchr.model.Track
import com.spielgrund.glitchr.model.EffectMemento
import com.spielgrund.glitchr.model.GeneratorMemento
import com.spielgrund.glitchr.model.ImageMemento
import com.spielgrund.glitchr.model.Layer
import com.spielgrund.glitchr.model.LayerMemento
import com.spielgrund.glitchr.model.MaskBreakup
import com.spielgrund.glitchr.model.MaskMemento
import com.spielgrund.glitchr.model.BezierNode
import com.spielgrund.glitchr.model.BezierPath
import com.spielgrund.glitchr.model.MaskMode
import com.spielgrund.glitchr.model.ScatterStyle
import com.spielgrund.glitchr.model.RelPoint
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.IdentityHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

/**
 * `.glitchr` files are ZIP archives: `project.json` with all layer settings, every picture
 * of an image layer as PNG under `images/` (stored once, even when several layers share
 * it) and every painted mask as a grayscale PNG under `masks/`, so a project stays
 * complete when the original pictures are moved or deleted. Generator layers only store
 * their settings; their picture is made anew when the project is opened.
 */
object ProjectFile {
    const val EXTENSION = "glitchr"
    private const val JSON_ENTRY = "project.json"
    private const val FORMAT_VERSION = 5
    private val gson = GsonBuilder().setPrettyPrinting().create()

    fun isProject(file: File) = file.extension.equals(EXTENSION, ignoreCase = true)

    fun save(state: DocState, file: File) {
        val images = IdentityHashMap<Pixels, String>()
        val masks = mutableMapOf<String, MaskMemento>()
        val dto = ProjectDto(
            version = FORMAT_VERSION,
            sourceName = state.name,
            width = state.width,
            height = state.height,
            selected = state.layers.indexOfFirst { it.id == state.selectedId }.takeIf { it >= 0 },
            animation = state.timeline?.let { AnimationDto(it.fps, it.frames, it.bpm, it.beatsPerBar, it.beats) },
            layers = state.layers.mapIndexed { i, layer ->
                val maskPath = layer.mask.painted?.let { "masks/$i.png".also { path -> masks[path] = layer.mask } }
                val imagePath = (layer as? ImageMemento)?.let { images.getOrPut(it.image) { "images/${images.size}.png" } }
                layer.toDto(maskPath, imagePath)
            },
        )
        // Write to a temporary file first so a failed save never destroys the previous version.
        val temp = File(file.absoluteFile.parentFile, file.name + ".tmp")
        try {
            ZipOutputStream(temp.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry(JSON_ENTRY))
                zip.write(gson.toJson(dto).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                for ((image, path) in images) {
                    zip.putNextEntry(ZipEntry(path))
                    ImageIO.write(image.toImage(), "png", zip)
                    zip.closeEntry()
                }
                for ((path, mask) in masks) {
                    zip.putNextEntry(ZipEntry(path))
                    ImageIO.write(maskImage(mask), "png", zip)
                    zip.closeEntry()
                }
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    fun load(file: File): DocState {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(file.inputStream().buffered()).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes() }
        }
        val json = entries[JSON_ENTRY] ?: error("Not a GlitchR project file")
        val dto = gson.fromJson(json.toString(Charsets.UTF_8), ProjectDto::class.java)
        if (dto.format != "glitchr") error("Not a GlitchR project file")
        if (dto.version > FORMAT_VERSION) error("The file comes from a newer GlitchR version")

        val images = mutableMapOf<String, Pixels>()
        fun image(path: String): Pixels = images.getOrPut(path) {
            val bytes = entries[path] ?: error("Image $path is missing from the file")
            Pixels.of(ImageIO.read(bytes.inputStream()) ?: error("Image $path is damaged"))
        }

        val width = dto.width
        val height = dto.height
        if (width <= 0 || height <= 0) error("The canvas size is missing from the file")

        val layers = mutableListOf<LayerMemento>()
        for (layerDto in dto.layers) {
            val painted = layerDto.mask.painted?.let { path ->
                readMask(entries[path] ?: error("Mask $path is missing from the file"))
            }
            layers += layerDto.toMemento(painted, ::image)
        }
        val timeline = dto.animation?.let {
            Timeline(it.fps.coerceIn(1, 240), it.frames.coerceIn(1, 100_000), it.bpm.coerceIn(1.0, 999.0), it.beatsPerBar.coerceIn(1, 32), it.beats)
        }
        return DocState(width, height, dto.sourceName, layers, timeline).apply {
            selectedId = dto.selected?.let { layers.getOrNull(it)?.id } ?: layers.lastOrNull()?.id
        }
    }

    private fun maskImage(mask: MaskMemento): BufferedImage {
        val img = BufferedImage(mask.paintedWidth, mask.paintedHeight, BufferedImage.TYPE_BYTE_GRAY)
        val data = (img.raster.dataBuffer as DataBufferByte).data
        mask.painted!!.copyInto(data)
        return img
    }

    /** A painted mask in its own resolution (the picture's, or the canvas' for older files); null if unreadable. */
    private fun readMask(bytes: ByteArray): PaintedMask? {
        val img = ImageIO.read(bytes.inputStream()) ?: return null
        val gray = if (img.type == BufferedImage.TYPE_BYTE_GRAY) img
        else BufferedImage(img.width, img.height, BufferedImage.TYPE_BYTE_GRAY).also {
            it.createGraphics().apply { drawImage(img, 0, 0, null); dispose() }
        }
        return PaintedMask((gray.raster.dataBuffer as DataBufferByte).data.copyOf(), img.width, img.height)
    }
}

private class PaintedMask(val data: ByteArray, val width: Int, val height: Int)

// Plain data mirrors of the model. All fields have defaults, so Gson can create them and
// files written by older versions (with fewer fields) still load. Enums are stored by name.

private data class ProjectDto(
    val format: String = "glitchr",
    val version: Int = 1,
    val sourceName: String = "image",
    val width: Int = 0,
    val height: Int = 0,
    val selected: Int? = null,
    val layers: List<LayerDto> = emptyList(),
    val animation: AnimationDto? = null,
)

private data class LayerDto(
    /** "effect", "image" or "generator". */
    val type: String = "effect",
    val effect: String = "",
    val generator: String = "",
    val name: String? = null,
    val visible: Boolean = true,
    val opacity: Int = 100,
    val blend: String = BlendMode.NORMAL.name,
    val values: Map<String, Int> = emptyMap(),
    val texts: Map<String, String> = emptyMap(),
    val seed: Long = 0,
    val image: String? = null,
    val x: Double = 0.0,
    val y: Double = 0.0,
    val scale: Double = 1.0,
    val rotation: Double = 0.0,
    val smooth: Boolean = true,
    val mask: MaskDto = MaskDto(),
    /** Keyframes of the animated settings, by setting key. */
    val tracks: Map<String, List<KeyDto>> = emptyMap(),
    val seedPerFrame: Boolean = false,
    /** Effect layers: works on everything below (adjustment layer). */
    val adjustment: Boolean = false,
)

private data class AnimationDto(
    val fps: Int = 25,
    val frames: Int = 125,
    val bpm: Double = 120.0,
    val beatsPerBar: Int = 4,
    /** Times in bars and beats instead of seconds; older projects have none. */
    val beats: Boolean = false,
)

private data class KeyDto(val frame: Int = 0, val value: Double = 0.0, val easing: String = Easing.LINEAR.name)

private data class MaskDto(
    val mode: String = MaskMode.OFF.name,
    val invert: Boolean = false,
    val linearStart: List<Double> = listOf(0.5, 0.0),
    val linearEnd: List<Double> = listOf(0.5, 1.0),
    val radialCenter: List<Double> = listOf(0.5, 0.5),
    val radialEdge: List<Double> = listOf(0.5, 0.05),
    val painted: String? = null,
    val hardEdge: Boolean = false,
    val threshold: Int = 50,
    val noise: Int = 0,
    val grain: Int = 1,
    val scatter: Int = 0,
    val scatterStyle: String = ScatterStyle.PIXELS.name,
    val runLength: Int = 40,
    val noiseMoving: Boolean = false,
    val noiseSeed: Long = 1L,
    val paths: List<BezierPathDto> = emptyList(),
    val feather: Int = 0,
    val expand: Int = 0,
)

/** A Bézier path: every node as [x, y, inX, inY, outX, outY], relative to the mask's rectangle. */
private data class BezierPathDto(val nodes: List<List<Double>> = emptyList(), val closed: Boolean = false, val subtract: Boolean = false)

private fun LayerMemento.toDto(maskPath: String?, imagePath: String?): LayerDto {
    val maskDto = MaskDto(
        mode = mask.mode.name,
        invert = mask.invert,
        linearStart = mask.linearStart.toList(),
        linearEnd = mask.linearEnd.toList(),
        radialCenter = mask.radialCenter.toList(),
        radialEdge = mask.radialEdge.toList(),
        painted = maskPath,
        hardEdge = mask.hardEdge,
        threshold = mask.threshold,
        noise = mask.breakup.noise,
        grain = mask.breakup.grain,
        scatter = mask.breakup.scatter,
        scatterStyle = mask.breakup.style.name,
        runLength = mask.breakup.runLength,
        noiseMoving = mask.breakup.moving,
        noiseSeed = mask.breakup.seed,
        paths = mask.paths.map { path -> BezierPathDto(path.nodes.map { listOf(it.x, it.y, it.inX, it.inY, it.outX, it.outY) }, path.closed, path.subtract) },
        feather = mask.feather,
        expand = mask.expand,
    )
    return when (this) {
        is EffectMemento -> LayerDto(
            type = "effect", effect = effect.id, name = name, visible = visible, opacity = opacity,
            blend = blend.name, values = values, texts = texts, seed = seed, mask = maskDto, tracks = tracksDto(), seedPerFrame = seedPerFrame,
            adjustment = adjustment,
        )
        is GeneratorMemento -> LayerDto(
            type = "generator", generator = generator.id, name = name, visible = visible, opacity = opacity,
            blend = blend.name, values = values, texts = texts, seed = seed, mask = maskDto, tracks = tracksDto(), seedPerFrame = seedPerFrame,
        )
        is ImageMemento -> LayerDto(
            type = "image", name = name, visible = visible, opacity = opacity, blend = blend.name,
            image = imagePath, x = x, y = y, scale = scale, rotation = rotation, smooth = smooth, mask = maskDto, tracks = tracksDto(),
        )
    }
}

private fun LayerDto.toMemento(painted: PaintedMask?, image: (String) -> Pixels): LayerMemento {
    val plain = plainMemento(painted, image)
    if (tracks.isEmpty() && !seedPerFrame) return plain
    // the layer knows which of its settings can be animated and how they blend
    val layer = plain.toLayer()
    val loaded = tracks.filterKeys { it in layer.animatableKeys() }.mapNotNull { (key, keys) ->
        val frames = keys.map { Keyframe(it.frame.coerceAtLeast(0), it.value, enumOr(it.easing, Easing.LINEAR)) }
            .groupBy { it.frame }.map { it.value.last() }.sortedBy { it.frame }
        if (frames.isEmpty()) null else key to Track(layer.kindOf(key), frames)
    }.toMap()
    return when (plain) {
        is EffectMemento -> plain.copy(tracks = loaded, seedPerFrame = seedPerFrame)
        is GeneratorMemento -> plain.copy(tracks = loaded, seedPerFrame = seedPerFrame)
        is ImageMemento -> plain.copy(tracks = loaded)
    }
}

private fun LayerDto.plainMemento(painted: PaintedMask?, image: (String) -> Pixels): LayerMemento {
    val maskMemento = MaskMemento(
        mode = enumOr(mask.mode, MaskMode.OFF),
        invert = mask.invert,
        linearStart = mask.linearStart.toRel(0.5, 0.0),
        linearEnd = mask.linearEnd.toRel(0.5, 1.0),
        radialCenter = mask.radialCenter.toRel(0.5, 0.5),
        radialEdge = mask.radialEdge.toRel(0.5, 0.05),
        painted = painted?.data,
        paintedWidth = painted?.width ?: 0,
        paintedHeight = painted?.height ?: 0,
        hardEdge = mask.hardEdge,
        threshold = mask.threshold.coerceIn(0, 100),
        breakup = MaskBreakup(
            noise = mask.noise.coerceIn(0, 100),
            grain = mask.grain.coerceIn(1, 256),
            scatter = mask.scatter.coerceAtLeast(0),
            style = enumOr(mask.scatterStyle, ScatterStyle.PIXELS),
            runLength = mask.runLength.coerceAtLeast(1),
            moving = mask.noiseMoving,
            seed = mask.noiseSeed,
        ),
        paths = mask.paths.map { path ->
            BezierPath(path.nodes.filter { it.size >= 2 }.map { n ->
                fun at(i: Int, fallback: Double) = n.getOrNull(i) ?: fallback
                BezierNode(n[0], n[1], at(2, n[0]), at(3, n[1]), at(4, n[0]), at(5, n[1]))
            }, path.closed, path.subtract)
        }.filter { it.nodes.isNotEmpty() },
        feather = mask.feather.coerceAtLeast(0),
        expand = mask.expand,
    )
    if (type == "image") {
        return ImageMemento(
            id = Layer.newId(),
            name = name ?: "Picture",
            visible = visible,
            opacity = opacity.coerceIn(0, 100),
            blend = enumOr(blend, BlendMode.NORMAL),
            mask = maskMemento,
            image = image(this.image ?: error("Image layer without an image in the file")),
            x = x,
            y = y,
            scale = scale.takeIf { it > 0 } ?: 1.0,
            smooth = smooth,
            rotation = rotation,
        )
    }
    if (type == "generator") {
        val generator = Generators.byId(generator)
            ?: error("Unknown generator “$generator” – does the file come from a newer GlitchR version?")
        return GeneratorMemento(
            id = Layer.newId(),
            name = name ?: generator.name,
            visible = visible,
            opacity = opacity.coerceIn(0, 100),
            blend = enumOr(blend, BlendMode.NORMAL),
            mask = maskMemento,
            generator = generator,
            values = checkedValues(generator.params, generator.defaults(), values),
            seed = seed,
            texts = generator.textDefaults().apply { putAll(texts.filterKeys { it in keys }) },
        )
    }
    val effect = Effects.all.firstOrNull { it.id == effect }
        ?: error("Unknown effect “$effect” – does the file come from a newer GlitchR version?")
    return EffectMemento(
        id = Layer.newId(),
        name = name ?: effect.name,
        visible = visible,
        opacity = opacity.coerceIn(0, 100),
        blend = enumOr(blend, BlendMode.NORMAL),
        mask = maskMemento,
        effect = effect,
        values = checkedValues(effect.params, effect.defaults(), values),
        seed = seed,
        texts = effect.textDefaults().apply { putAll(texts.filterKeys { it in keys }) },
        adjustment = adjustment,
    )
}

/** The [defaults], overridden by the stored values of [params] that still exist and are in range. */
private fun checkedValues(params: List<Param>, defaults: MutableMap<String, Int>, stored: Map<String, Int>): Map<String, Int> {
    val values = defaults
    for (p in params) {
        val v = stored[p.key] ?: continue
        values[p.key] = when (p) {
            // canvas-sized lengths may exceed the default range on big canvases
            is Param.Slider -> if (p.canvasMax) v.coerceAtLeast(p.min) else v.coerceIn(p.min, p.max)
            is Param.Choice -> v.coerceIn(0, p.options.size - 1)
            is Param.Toggle -> if (v != 0) 1 else 0
            is Param.Heading -> 0
            is Param.Color -> v and 0xFFFFFF
            is Param.Text -> 0
        }
    }
    return values
}

private fun RelPoint.toList() = listOf(x, y)

private fun List<Double>.toRel(defaultX: Double, defaultY: Double) =
    RelPoint(getOrNull(0) ?: defaultX, getOrNull(1) ?: defaultY)

private inline fun <reified T : Enum<T>> enumOr(name: String, default: T): T =
    enumValues<T>().firstOrNull { it.name == name } ?: default

private fun LayerMemento.tracksDto() = tracks.mapValues { (_, track) -> track.keys.map { KeyDto(it.frame, it.value, it.easing.name) } }
