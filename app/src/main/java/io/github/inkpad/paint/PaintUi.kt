package io.github.inkpad.paint

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.inkpad.AppModel
import io.github.inkpad.core.paint.Brush
import io.github.inkpad.core.paint.Layer
import io.github.inkpad.core.paint.PaintDocument
import io.github.inkpad.core.paint.Ruler
import io.github.inkpad.core.paint.Selection
import io.github.inkpad.core.paint.Symmetry
import io.github.inkpad.core.point

/** The tools of the painting screen, in the order the bar shows them. */
val PAINT_TOOLS = listOf(
    "paint" to "画笔", "smudge" to "涂抹", "blur" to "模糊", "erase" to "橡皮",
    "fill" to "油漆桶", "lassofill" to "套索填充", "select" to "选区", "transform" to "变换",
    "liquify" to "液化",
)

/**
 * What the painting screen is set to: the tool, its brush and colour, the layer painted on, the
 * symmetry, the ruler and the selection. What should outlast the painting (brushes changed,
 * colours kept, how fingers work) is kept in a settings file of its own (PaintSettings).
 */
class PaintUi(val app: AppModel, val session: PaintSession) {
    val doc: PaintDocument get() = session.doc
    private val s = PaintSettings.of(app)

    var tool by mutableStateOf("paint")
    val brushes = mutableStateListOf<Brush>().apply { addAll(Brush.all(s["paint_brushes"] as? Map<String, Any?>)) }
    /** The brush each brush tool uses, by id. */
    private val brushFor = HashMap<String, String>().apply {
        val saved = s["paint_brush_for"] as? Map<*, *>
        put("paint", saved?.get("paint") as? String ?: "gpen")
        put("smudge", saved?.get("smudge") as? String ?: "smudge")
        put("blur", saved?.get("blur") as? String ?: "blur")
        put("erase", saved?.get("erase") as? String ?: "eraser")
    }
    var brushTick by mutableIntStateOf(0)
        private set

    var color by mutableStateOf((s["paint_color"] as? List<*>)?.let { it.point() } ?: doubleArrayOf(0.1, 0.1, 0.12))
        private set
    val recent = mutableStateListOf<DoubleArray>().apply {
        (s["paint_recent"] as? List<*>)?.forEach { add(it.point()) }
    }
    val swatches = mutableStateListOf<DoubleArray>().apply {
        val saved = s["paint_swatches"] as? List<*>
        if (saved != null) saved.forEach { add(it.point()) } else DEFAULT_SWATCHES.forEach { add(it) }
    }

    /** The layer painted on, by its lasting id. */
    var layerLid by mutableStateOf(doc.layers.last().lid)

    private var symmetryState by mutableStateOf(false)
    /** Symmetry turned off also stops moving its axis: nothing of it is left on the canvas. */
    var symmetryOn: Boolean
        get() = symmetryState
        set(v) { symmetryState = v; if (!v && editingGuide == "symmetry") editingGuide = null; view?.invalidate() }
    var symmetry by mutableStateOf(Symmetry("vertical", doc.w / 2.0, doc.h / 2.0))
    private var rulerState by mutableStateOf(false)
    var rulerOn: Boolean
        get() = rulerState
        set(v) { rulerState = v; if (!v && editingGuide == "ruler") editingGuide = null; view?.invalidate() }
    var ruler by mutableStateOf<Ruler?>(null)
    /** Moving the handles of the symmetry or the ruler, instead of painting. */
    var editingGuide by mutableStateOf<String?>(null)

    var selection by mutableStateOf<Selection?>(null)
    /** Where the selection is on the screen (view pixels), for its bar. */
    var selectionBox by mutableStateOf<android.graphics.RectF?>(null)
    var selectMode by mutableStateOf("lasso")        // lasso, rect, ellipse, wand
    var selectCombine by mutableStateOf("replace")   // replace, add, subtract
    var wandTolerance by mutableDoubleStateOf(0.15)

    var fillTolerance by mutableDoubleStateOf((s["paint_fill_tol"] as? Number)?.toDouble() ?: 0.12)
    var fillGap by mutableIntStateOf((s["paint_fill_gap"] as? Number)?.toInt() ?: 3)
    var fillExpand by mutableIntStateOf((s["paint_fill_expand"] as? Number)?.toInt() ?: 2)
    var fillAll by mutableStateOf(s["paint_fill_all"] as? Boolean ?: true)      // the bucket looks at the whole picture, not only the layer
    var fillContiguous by mutableStateOf(s["paint_fill_contiguous"] as? Boolean ?: true)

    var liquifyMode by mutableStateOf("push")
    var liquifySize by mutableDoubleStateOf(120.0)
    var liquifyStrength by mutableDoubleStateOf(0.5)

    var transformMode by mutableStateOf("free")       // free, distort
    var transformActive by mutableStateOf(false)

    private var panelState by mutableStateOf<String?>(null)
    /** The open panel. Closing the symmetry's or the ruler's (however it is closed) ends moving their handles. */
    var panel: String?
        get() = panelState
        set(v) {
            panelState = v
            if (v != "symmetry" && editingGuide == "symmetry") editingGuide = null
            if (v != "ruler" && editingGuide == "ruler") editingGuide = null
            view?.invalidate()
        }
    var fullscreen by mutableStateOf(false)
    var busyText by mutableStateOf<String?>(null)
    /** A dialog over the painting: "canvas", "rename", "timelapse"... */
    var dialog by mutableStateOf<String?>(null)

    var fingerPaint by mutableStateOf(s["paint_finger"] == true)
        private set
    var record by mutableStateOf(s["paint_record"] != false)
        private set
    var quickShape by mutableStateOf(s["paint_quickshape"] != false)
        private set
    var rotateView by mutableStateOf(s["paint_rotate"] != false)
        private set
    var pressureCurve by mutableDoubleStateOf((s["paint_pressure"] as? Number)?.toDouble() ?: 1.0)
        private set

    var showRef by mutableStateOf(false)
    var refIndex by mutableIntStateOf(0)

    var view: PaintView? = null
    /** The app's theme, for the view behind the canvas. */
    var dark = false

    // Passed between a background job and what it finishes on the main thread.
    var lastLive = -1
    var lastLiveAt = 0L
    var mergeResult: Map<Long, io.github.inkpad.core.paint.Tile>? = null
    var pendingRef: ByteArray? = null

    // -- brushes -------------------------------------------------------------------------------

    val isBrushTool get() = tool == "paint" || tool == "smudge" || tool == "blur" || tool == "erase"

    /** The tool's brush: one of the brushes of its kind (a choice from before they were apart falls back). */
    fun brushId(t: String = tool): String {
        val kind = Brush.kindOf(t)
        val id = brushFor[t]
        if (id != null && brushes.any { it.id == id && it.kind == kind }) return id
        return when (kind) { "erase" -> "eraser"; "smudge" -> "smudge"; "blur" -> "blur"; else -> "gpen" }
    }

    /** The brush the tool paints with: the chosen one, doing what the tool does. */
    fun brush(t: String = tool): Brush {
        val b = brushes.firstOrNull { it.id == brushId(t) } ?: brushes[0]
        return when (t) {
            "smudge" -> b.copy(kind = "smudge")
            "blur" -> b.copy(kind = "blur")
            "erase" -> b.copy(kind = "erase")
            else -> if (b.kind == "paint") b else b.copy(kind = "paint")
        }
    }

    fun chooseBrush(id: String, t: String = if (isBrushTool) tool else "paint") {
        brushFor[t] = id
        s["paint_brush_for"] = LinkedHashMap(brushFor)
        PaintSettings.saveSoon()
        brushTick++
    }

    /** Change the chosen brush of the tool (its size, opacity...), kept in the settings. */
    fun changeBrush(fn: (Brush) -> Brush) {
        val id = brushId(if (isBrushTool) tool else "paint")
        val i = brushes.indexOfFirst { it.id == id }
        if (i < 0) return
        brushes[i] = fn(brushes[i])
        saveBrushes()
    }

    fun resetBrush() {
        val id = brushId(if (isBrushTool) tool else "paint")
        val i = brushes.indexOfFirst { it.id == id }
        if (i < 0) return
        brushes[i] = Brush.preset(id)
        sizeSlots.remove(id); sizeSlotOf.remove(id)
        s["paint_size_slots"] = sizeSlots.mapValues { it.value.toList() }
        s["paint_size_slot"] = HashMap(sizeSlotOf)
        saveBrushes()
    }

    private fun saveBrushes() {
        // Only what differs from the presets is kept.
        val changed = LinkedHashMap<String, Any?>()
        for (b in brushes) if (b != Brush.preset(b.id)) changed[b.id] = b.toJson()
        s["paint_brushes"] = changed
        PaintSettings.saveSoon()
        brushTick++
    }

    // -- colour --------------------------------------------------------------------------------

    /** The colours in the bar, as the notebook's pen keeps them: one is in hand, tapped again to change it. */
    val colorSlots = mutableStateListOf<DoubleArray>().apply {
        val saved = s["paint_color_slots"] as? List<*>
        if (saved != null && saved.isNotEmpty()) saved.forEach { add(it.point()) }
        else listOf(color, doubleArrayOf(0.85, 0.2, 0.2), doubleArrayOf(0.15, 0.4, 0.85), doubleArrayOf(0.98, 0.98, 0.98)).forEach { add(it.copyOf()) }
    }
    var colorSlot by mutableIntStateOf(((s["paint_color_slot"] as? Number)?.toInt() ?: 0))
        private set

    fun chooseSlot(i: Int) {
        if (i !in colorSlots.indices) return
        colorSlot = i
        s["paint_color_slot"] = i
        setColor(colorSlots[i])
    }

    fun addSlot(c: DoubleArray) {
        colorSlots.add(c.copyOf())
        chooseSlot(colorSlots.size - 1)
    }

    fun removeSlot() {
        if (colorSlots.size <= 1) return
        colorSlots.removeAt(colorSlot.coerceIn(0, colorSlots.size - 1))
        chooseSlot(colorSlot.coerceAtMost(colorSlots.size - 1))
    }

    /** Waiting for a tap on the canvas to take its colour (the eyedropper of the colour panel). */
    var picking by mutableStateOf<((DoubleArray) -> Unit)?>(null)

    // -- sizes: three per brush, as the notebook's pen has three widths ------------------------

    private val sizeSlots = HashMap<String, MutableList<Double>>().apply {
        (s["paint_size_slots"] as? Map<*, *>)?.forEach { (k, v) -> (v as? List<*>)?.mapNotNull { (it as? Number)?.toDouble() }?.takeIf { it.size == 3 }?.let { put(k as String, it.toMutableList()) } }
    }
    private val sizeSlotOf = HashMap<String, Int>().apply {
        (s["paint_size_slot"] as? Map<*, *>)?.forEach { (k, v) -> (v as? Number)?.let { put(k as String, it.toInt()) } }
    }

    fun sizes(t: String = tool): List<Double> {
        val id = brushId(t)
        return sizeSlots.getOrPut(id) {
            val m = Brush.preset(id).size
            mutableListOf(maxOf(1.0, Math.round(m * 0.4).toDouble()), m, Math.round(m * 2.5).toDouble().coerceAtMost(1000.0))
        }
    }

    fun sizeSlot(t: String = tool): Int = sizeSlotOf[brushId(t)] ?: 1

    fun chooseSize(i: Int) {
        val id = brushId()
        sizeSlotOf[id] = i
        s["paint_size_slot"] = HashMap(sizeSlotOf)
        val v = sizes()[i]
        changeBrush { it.copy(size = v) }
    }

    /** The size in the chosen slot changed (its panel's slider). */
    fun setSize(v: Double) {
        val id = brushId()
        val list = sizes().toMutableList()
        list[sizeSlot()] = v
        sizeSlots[id] = list
        s["paint_size_slots"] = sizeSlots.mapValues { it.value.toList() }
        changeBrush { it.copy(size = v) }
    }

    fun setColor(c: DoubleArray, remember: Boolean = false) {
        color = c.copyOf()
        if (colorSlot in colorSlots.indices && !close(colorSlots[colorSlot], c)) {
            colorSlots[colorSlot] = c.copyOf()
        }
        s["paint_color_slots"] = colorSlots.map { it.toList() }
        s["paint_color"] = c.toList()
        if (remember) rememberColor(c)
        PaintSettings.saveSoon()
    }

    /** Put a colour first among the recent ones (when a stroke is painted with it). */
    fun rememberColor(c: DoubleArray) {
        val same = recent.indexOfFirst { close(it, c) }
        if (same == 0) return
        if (same > 0) recent.removeAt(same)
        recent.add(0, c.copyOf())
        while (recent.size > 16) recent.removeAt(recent.size - 1)
        s["paint_recent"] = recent.map { it.toList() }
        PaintSettings.saveSoon()
    }

    fun addSwatch(c: DoubleArray) {
        if (swatches.any { close(it, c) }) return
        swatches.add(c.copyOf())
        saveSwatches()
    }

    fun removeSwatch(i: Int) {
        if (i in swatches.indices) swatches.removeAt(i)
        saveSwatches()
    }

    private fun saveSwatches() {
        s["paint_swatches"] = swatches.map { it.toList() }
        PaintSettings.saveSoon()
    }

    private fun close(a: DoubleArray, b: DoubleArray) = (0..2).all { kotlin.math.abs(a[it] - b[it]) < 0.002 }

    // -- layers --------------------------------------------------------------------------------

    /** The index of the layer painted on (the top one if it is gone). */
    val layerIndex: Int get() {
        val i = doc.layers.indexOfFirst { it.lid == layerLid }
        return if (i >= 0) i else doc.layers.size - 1
    }

    val layer: Layer get() = doc.layers[layerIndex]

    // -- settings ------------------------------------------------------------------------------

    fun setOption(key: String, v: Any?) {
        s[key] = v
        when (key) {
            "paint_finger" -> fingerPaint = v == true
            "paint_record" -> record = v == true
            "paint_quickshape" -> quickShape = v == true
            "paint_rotate" -> rotateView = v == true
            "paint_pressure" -> pressureCurve = (v as Number).toDouble()
            "paint_fill_tol" -> fillTolerance = (v as Number).toDouble()
            "paint_fill_gap" -> fillGap = (v as Number).toInt()
            "paint_fill_expand" -> fillExpand = (v as Number).toInt()
            "paint_fill_all" -> fillAll = v == true
            "paint_fill_contiguous" -> fillContiguous = v == true
        }
        PaintSettings.saveSoon()
    }

    companion object {
        val DEFAULT_SWATCHES: List<DoubleArray> = listOf(
            "#000000", "#4A4A4A", "#9B9B9B", "#FFFFFF", "#E53935", "#FB8C00", "#FDD835", "#43A047",
            "#00ACC1", "#1E88E5", "#5E35B1", "#D81B60", "#8D6E63", "#F5CBA7", "#FFE0B2", "#C5E1A5",
        ).map { io.github.inkpad.core.paint.Colors.parseHex(it)!! }
    }
}

