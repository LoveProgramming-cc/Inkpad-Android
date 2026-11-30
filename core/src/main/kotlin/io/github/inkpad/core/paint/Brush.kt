package io.github.inkpad.core.paint

import io.github.inkpad.core.JsonOut
import io.github.inkpad.core.num
import io.github.inkpad.core.obj
import io.github.inkpad.core.tr

/**
 * A brush: how a stroke is laid down as a row of dabs.
 *
 * [kind] says what a dab does: "paint" lays colour, "erase" takes paint away, "smudge" drags the
 * paint under it along, "blur" softens it. Sizes are in canvas pixels; the rest run 0..1.
 */
data class Brush(
    val id: String,
    val name: String,
    val kind: String = "paint",
    val size: Double = 10.0,          // the diameter at full pressure
    val opacity: Double = 1.0,        // the most a stroke lays down (a stroke never darkens itself past it)
    val flow: Double = 1.0,           // how much each dab lays down toward that
    val hardness: Double = 1.0,       // 1: a crisp edge; 0: soft all the way from the middle
    val spacing: Double = 0.08,       // between dabs, as a part of the diameter
    val sizePressure: Double = 0.6,   // how much light pressure thins the stroke
    val opacityPressure: Double = 0.0,// how much light pressure fades it
    val minSize: Double = 0.05,       // the thinnest it gets, as a part of size
    val grain: Double = 0.0,          // paper grain showing through
    val grainScale: Double = 1.6,
    val mixing: Double = 0.0,         // picking up the colour under the brush (wet paint)
    val wetEdge: Double = 0.0,        // paint gathering at the rim of each dab (watercolour)
    val roundness: Double = 1.0,      // < 1: a flat brush
    val angle: Double = 0.0,          // its angle in degrees, when it does not follow the stroke
    val followAngle: Boolean = false, // a flat brush turned along the stroke
    val scatter: Double = 0.0,        // dabs thrown off the line, as a part of the diameter
    val buildup: Boolean = false,     // going over the same place within a stroke darkens it (airbrush)
    val tilt: Double = 0.0,           // how much a tilted pen widens the stroke (pencil shading)
    val stabilizer: Double = 0.0,     // smoothing of the hand's tremor
    val taper: Double = 0.0,          // a stroke starts and ends thinner over this many diameters
) {
    fun toJson(): Map<String, Any?> = linkedMapOf("id" to id, "name" to name, "kind" to kind, "size" to size, "opacity" to opacity,
        "flow" to flow, "hardness" to hardness, "spacing" to spacing, "size_pressure" to sizePressure, "opacity_pressure" to opacityPressure,
        "min_size" to minSize, "grain" to grain, "grain_scale" to grainScale, "mixing" to mixing, "wet_edge" to wetEdge,
        "roundness" to roundness, "angle" to angle, "follow_angle" to followAngle, "scatter" to scatter, "buildup" to buildup,
        "tilt" to tilt, "stabilizer" to stabilizer, "taper" to taper)

    /** The same brush with the settings a person changed ([d], as written by toJson). */
    fun withJson(d: Map<String, Any?>): Brush {
        fun n(k: String, v: Double) = (d[k] as? Number)?.toDouble() ?: v
        return copy(size = n("size", size), opacity = n("opacity", opacity), flow = n("flow", flow), hardness = n("hardness", hardness),
            spacing = n("spacing", spacing), sizePressure = n("size_pressure", sizePressure), opacityPressure = n("opacity_pressure", opacityPressure),
            minSize = n("min_size", minSize), grain = n("grain", grain), grainScale = n("grain_scale", grainScale), mixing = n("mixing", mixing),
            wetEdge = n("wet_edge", wetEdge), roundness = n("roundness", roundness), angle = n("angle", angle),
            followAngle = d["follow_angle"] as? Boolean ?: followAngle, scatter = n("scatter", scatter), buildup = d["buildup"] as? Boolean ?: buildup,
            tilt = n("tilt", tilt), stabilizer = n("stabilizer", stabilizer), taper = n("taper", taper))
    }

    val label get() = tr(name)

    companion object {
        /** The brushes there are, in the order they are offered. */
        val PRESETS: List<Brush> = listOf(
            Brush("pencil", "铅笔", size = 6.0, hardness = 0.85, spacing = 0.1, sizePressure = 0.35, opacityPressure = 0.85, grain = 0.65, grainScale = 1.4, tilt = 0.8, stabilizer = 0.1),
            Brush("gpen", "G 笔", size = 10.0, hardness = 1.0, spacing = 0.05, sizePressure = 1.0, minSize = 0.04, stabilizer = 0.35, taper = 0.0),
            Brush("liner", "勾线笔", size = 4.0, hardness = 1.0, spacing = 0.05, sizePressure = 0.25, minSize = 0.4, stabilizer = 0.45),
            Brush("pen", "圆头笔", size = 14.0, hardness = 0.95, spacing = 0.06, sizePressure = 0.5),
            Brush("marker", "马克笔", size = 36.0, opacity = 0.55, hardness = 0.75, spacing = 0.06, sizePressure = 0.15, minSize = 0.6),
            Brush("soft", "柔边圆刷", size = 60.0, opacity = 1.0, flow = 0.35, hardness = 0.0, spacing = 0.06, sizePressure = 0.3, opacityPressure = 0.7),
            Brush("airbrush", "喷枪", size = 140.0, flow = 0.06, hardness = 0.0, spacing = 0.05, sizePressure = 0.0, opacityPressure = 1.0, buildup = true),
            Brush("spray", "喷溅", size = 80.0, flow = 0.9, hardness = 0.8, spacing = 0.12, sizePressure = 0.4, minSize = 0.03, scatter = 1.4, grain = 0.2),
            Brush("watercolor", "水彩", size = 60.0, opacity = 0.6, flow = 0.22, hardness = 0.45, spacing = 0.08, sizePressure = 0.4, opacityPressure = 0.5,
                mixing = 0.35, wetEdge = 0.55, grain = 0.35, grainScale = 6.0),
            Brush("oil", "油画", size = 40.0, opacity = 1.0, flow = 0.9, hardness = 0.8, spacing = 0.06, sizePressure = 0.5, mixing = 0.6, grain = 0.25,
                grainScale = 2.5, roundness = 0.7, followAngle = true),
            Brush("flat", "平头笔", size = 30.0, hardness = 0.95, spacing = 0.04, sizePressure = 0.6, roundness = 0.22, angle = 45.0),
            Brush("crayon", "蜡笔", size = 18.0, hardness = 0.7, spacing = 0.1, sizePressure = 0.4, opacityPressure = 0.4, grain = 0.85, grainScale = 2.2),
            Brush("smudge", "涂抹", kind = "smudge", size = 40.0, opacity = 0.7, hardness = 0.3, spacing = 0.08, sizePressure = 0.3, opacityPressure = 0.8),
            Brush("softsmudge", "柔和涂抹", kind = "smudge", size = 80.0, opacity = 0.45, hardness = 0.0, spacing = 0.08, sizePressure = 0.2, opacityPressure = 0.8),
            Brush("strongsmudge", "强力涂抹", kind = "smudge", size = 30.0, opacity = 0.95, hardness = 0.7, spacing = 0.06, sizePressure = 0.4, opacityPressure = 0.3),
            Brush("grainsmudge", "颗粒涂抹", kind = "smudge", size = 50.0, opacity = 0.7, hardness = 0.5, spacing = 0.08, sizePressure = 0.3, opacityPressure = 0.6,
                grain = 0.6, grainScale = 2.2),
            Brush("blur", "模糊", kind = "blur", size = 50.0, opacity = 0.7, hardness = 0.2, spacing = 0.15, sizePressure = 0.2, opacityPressure = 0.6),
            Brush("softblur", "强模糊", kind = "blur", size = 100.0, opacity = 1.0, hardness = 0.0, spacing = 0.12, sizePressure = 0.1, opacityPressure = 0.3),
            Brush("fineblur", "细部模糊", kind = "blur", size = 20.0, opacity = 0.6, hardness = 0.5, spacing = 0.15, sizePressure = 0.4, opacityPressure = 0.6),
            Brush("eraser", "硬橡皮", kind = "erase", size = 30.0, hardness = 0.95, spacing = 0.06, sizePressure = 0.2),
            // Takes away whole strokes it touches instead of the pixels under it (the app does it: STROKE_ERASER).
            Brush("strokeeraser", "笔画橡皮", kind = "erase", size = 12.0, hardness = 1.0, spacing = 0.1, sizePressure = 0.0),
            Brush("softeraser", "软橡皮", kind = "erase", size = 80.0, flow = 0.4, hardness = 0.0, spacing = 0.06, sizePressure = 0.2, opacityPressure = 0.6),
            Brush("pencileraser", "铅笔橡皮", kind = "erase", size = 10.0, hardness = 0.85, spacing = 0.1, sizePressure = 0.35, opacityPressure = 0.7,
                grain = 0.6, grainScale = 1.4),
            Brush("airbrusheraser", "喷枪橡皮", kind = "erase", size = 120.0, flow = 0.06, hardness = 0.0, spacing = 0.05, sizePressure = 0.0,
                opacityPressure = 1.0, buildup = true),
            Brush("lineeraser", "勾线橡皮", kind = "erase", size = 6.0, hardness = 1.0, spacing = 0.05, sizePressure = 0.6, minSize = 0.3, stabilizer = 0.35),
        )

        /** The eraser that takes away whole strokes. */
        const val STROKE_ERASER = "strokeeraser"

        /** What a brush tool does to paint: the kind of the brushes it offers. */
        fun kindOf(tool: String) = when (tool) { "erase" -> "erase"; "smudge" -> "smudge"; "blur" -> "blur"; else -> "paint" }

        fun preset(id: String) = PRESETS.firstOrNull { it.id == id } ?: PRESETS[0]

        /** The presets with what was changed in them ([saved]: id → settings, as kept in the settings). */
        fun all(saved: Map<String, Any?>?): List<Brush> = PRESETS.map { b -> (saved?.get(b.id) as? Map<*, *>)?.let { b.withJson(it.obj()) } ?: b }

        fun write(brushes: List<Brush>): String = JsonOut.write(brushes.associate { it.id to it.toJson() })

        @Suppress("unused")
        private fun Any?.d(v: Double) = (this as? Number)?.num() ?: v
    }
}
