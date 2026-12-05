package io.github.inkpad.paint

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import io.github.inkpad.core.paint.Fill
import io.github.inkpad.core.paint.Homography
import io.github.inkpad.core.paint.Layer
import io.github.inkpad.core.paint.Brush
import io.github.inkpad.core.paint.Symmetry
import io.github.inkpad.core.paint.Lifted
import io.github.inkpad.core.paint.Liquify
import io.github.inkpad.core.paint.PaintDocument
import io.github.inkpad.core.paint.PaintEvent
import io.github.inkpad.core.paint.Painter
import io.github.inkpad.core.paint.QuickShape
import io.github.inkpad.core.paint.Sample
import io.github.inkpad.core.paint.Selection
import io.github.inkpad.core.paint.Surface
import io.github.inkpad.core.paint.TILE
import io.github.inkpad.core.paint.TILE_PX
import io.github.inkpad.core.paint.Tile
import io.github.inkpad.core.paint.compositeTile
import io.github.inkpad.core.paint.fillPaper
import io.github.inkpad.core.paint.layerPixels
import io.github.inkpad.core.paint.straight
import io.github.inkpad.core.paint.tileKey
import io.github.inkpad.core.paint.tileX
import io.github.inkpad.core.paint.tileY
import io.github.inkpad.core.paint.tilesOf
import io.github.inkpad.core.tr
import java.nio.IntBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The canvas of a painting: shows its layers (as 256-pixel tiles, composited in Kotlin and
 * handed to the GPU as bitmaps), and takes the pen and the fingers.
 *
 * The pen paints with the tool chosen. Fingers move, zoom and turn the canvas; two fingers
 * tapped undo, three redo, four show or hide the bars; a finger held still picks a colour.
 */
@SuppressLint("ViewConstructor")
class PaintView(context: Context, private val ui: PaintUi) : View(context) {
    var doc: PaintDocument = ui.doc
        private set
    private val dp = resources.displayMetrics.density
    private val main = Handler(Looper.getMainLooper())

    // -- the view's transform: canvas pixels to view pixels -----------------------------------
    var zoom = 1.0
        private set
    var angle = 0.0
        private set
    var flipped = false
        private set
    private var tx = 0.0
    private var ty = 0.0
    private val matrix = Matrix()
    private val inverse = Matrix()
    private var placed = false

    // -- what is shown ------------------------------------------------------------------------
    private val bitmaps = HashMap<Long, Bitmap>()
    private val dirty = LinkedHashSet<Long>()
    private val below = HashMap<Long, IntArray>()   // paper and the layers under the one being painted
    private var belowFor = -1
    private val swizzle = IntArray(TILE_PX)
    /** Layers shown in place of the document's (a filter or a transform being tried). */
    private var override: Pair<Int, Map<Long, Tile>>? = null

    // -- painting -----------------------------------------------------------------------------
    private var surface: Surface? = null
    private var surfaceLayer = -1
    private var painter: Painter? = null
    private var liquify: Liquify? = null
    private var snap: ((Double, Double) -> DoubleArray)? = null
    private val raw = ArrayList<Sample>()     // the stroke as drawn, for quick shape
    private var shaped = false
    private var lastMove = 0L
    private var lastMoveAt = doubleArrayOf(0.0, 0.0)
    private val holdCheck = Runnable { quickShapeNow() }
    private var penActive = false
    private var penUsed = 0L
    private var penErasing = false
    private var penByFinger = false
    private var path = ArrayList<DoubleArray>()   // lasso fill, selections
    // The stroke being painted, as it will be kept for the stroke eraser.
    private var recSamples = ArrayList<Sample>()
    private var recBrush: Brush? = null
    private var recBefore: Map<Long, Tile>? = null
    // The stroke eraser at work.
    private var strokeErasing = false
    private var strokeErased = false
    private var lastErase: DoubleArray? = null
    private var dragStart: DoubleArray? = null
    private var jobs = 0

    // -- transforming -------------------------------------------------------------------------
    private var lifted: Lifted? = null
    private var liftedBitmap: Bitmap? = null
    private var liftedLayer = -1
    var corners: DoubleArray? = null    // where the lifted box's corners are now (x, y pairs)
        private set
    private var startCorners: DoubleArray? = null   // where they were when this transform began
    /**
     * A piece moved earlier, as it was when first lifted: moved again (nothing else done to the layer or
     * the selection since), it is the same piece that is placed anew, so nothing of it is left behind
     * and it does not soften. The selections are put back with undo and redo.
     */
    private class Moved(
        val lid: String, val piece: Lifted, val corners: DoubleArray, val selected: Selection?,
        val before: Map<Long, Tile>, val after: Map<Long, Tile>, val selBefore: Selection?, val selAfter: Selection?,
    )
    private val moves = ArrayDeque<Moved>()
    private var again: Moved? = null

    /** The piece the selection holds, if it was moved here and is still where it was put. */
    private fun movedPiece(l: Layer): Moved? =
        moves.lastOrNull { it.lid == l.lid && it.after === l.tiles && it.selAfter === ui.selection && (it.selAfter != null || it.selected == null) }

    /** After undo or redo of a move the selection goes where what it selects went. */
    private fun followMoves() {
        for (m in moves.reversed()) {
            val t = doc.layers.firstOrNull { it.lid == m.lid }?.tiles ?: continue
            if (m.selAfter != null && ui.selection === m.selAfter && t === m.before) { ui.selection = m.selBefore; return }
            if (m.selBefore != null && ui.selection === m.selBefore && t === m.after) { ui.selection = m.selAfter; return }
        }
    }

    /** What is selected on a layer, as pixels of the whole canvas, and the layer without it. */
    fun cutOut(l: Layer, sel: Selection): Pair<IntArray, Map<Long, Tile>> {
        val w = doc.w; val h = doc.h
        val m = movedPiece(l)
        val piece = m?.piece ?: Lifted.of(l.tiles, w, h, sel) ?: return Pair(IntArray(w * h), l.tiles)
        val map = if (m == null) Homography.IDENTITY else Homography.between(piece.corners(), m.corners)
        return Pair(Lifted(IntArray(w * h), piece.px, piece.x0, piece.y0, piece.bw, piece.bh).place(map, w, h), tilesOf(piece.rest, w, h, l.tiles))
    }

    /** Delete what is selected, or what is being transformed, and let go of it. */
    fun deleteSelected() {
        val lf = lifted
        if (lf != null) {
            val l = doc.layers.getOrNull(liftedLayer)
            endTransform()
            ui.selection = null
            if (l != null) doc.setLayers(doc.layers.map { if (it.lid == l.lid) it.with(tiles = tilesOf(lf.rest, doc.w, doc.h, l.tiles)) else it })
        } else {
            val sel = ui.selection ?: return
            if (!layerOk()) return
            val l = ui.layer
            val rest = cutOut(l, sel).second
            ui.selection = null
            doc.setLayers(doc.layers.map { if (it.lid == l.lid) it.with(tiles = rest) else it })
        }
        captureFrame()
        invalidate()
    }
    private var grab: Int = -1          // 0..3 a corner, 4 inside, 5 the turning handle, 6..9 an edge
    private var grabFrom: DoubleArray? = null
    private var cornersFrom: DoubleArray? = null

    // -- fingers ------------------------------------------------------------------------------
    private val fingers = LinkedHashMap<Int, DoubleArray>()
    private var gestureStart: Triple<Double, Double, Double>? = null   // zoom, angle, plus tx/ty below
    private var gStartTx = 0.0
    private var gStartTy = 0.0
    private var gAnchor: DoubleArray? = null    // canvas point under the fingers' middle at the start
    private var gSpan = 0.0
    private var gTurn = 0.0
    private var tapMax = 0
    private var tapStart = 0L
    private var tapTravel = 0.0
    private var tapFrom: DoubleArray? = null
    private var picking = false
    private var pickAt: DoubleArray? = null
    private val pickCheck = Runnable { startPicking() }
    private var guideGrab: Int = -1

    // -- hover --------------------------------------------------------------------------------
    private var hover: DoubleArray? = null

    private val unlisten = ArrayList<() -> Unit>()

    init {
        isFocusable = true
        listen()
        // Every tile is drawn once at the start (the paper too, where nothing is painted yet).
        markAll()
        warm(doc)
    }

    /** Decode a painting's tiles off the main thread, so that it comes up at once instead of tile by tile. */
    private fun warm(d: PaintDocument) {
        val tiles = d.layers.flatMap { it.tiles.values }
        if (tiles.isEmpty()) return
        val next = java.util.concurrent.atomic.AtomicInteger()
        val threads = minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        repeat(threads) {
            Thread {
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= tiles.size || d !== doc) break
                    runCatching { tiles[i].px }
                }
                postInvalidateOnAnimation()
            }.apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }.start()
        }
    }

    private fun listen() {
        unlisten.forEach { it() }
        unlisten.clear()
        unlisten.add(doc.listen { e ->
            post {
                when (e) {
                    is PaintEvent.Tiles -> {
                        val ks = e.keys
                        if (ks == null) markAll() else dirty.addAll(ks)
                        below.clear()
                        followMoves()
                    }
                    is PaintEvent.Layers, is PaintEvent.Canvas -> {
                        markAll()
                        below.clear()
                        followMoves()
                    }
                    else -> {}
                }
                invalidate()
            }
        })
    }

    fun setDocument(d: PaintDocument) {
        cancelStroke()
        doc = d
        strokeLogs.clear()
        moves.clear()
        override = null
        listen()
        markAll()
        warm(d)
        invalidate()
    }

    fun release() {
        unlisten.forEach { it() }
        unlisten.clear()
        strokeLogs.clear()
        moves.clear()
        for (b in bitmaps.values) b.recycle()
        bitmaps.clear()
        liftedBitmap?.recycle()
    }

    fun busy(): Boolean = surface != null || lifted != null || jobs > 0

    private fun markAll() {
        for (ty in 0 until (doc.h + TILE - 1) / TILE) for (tx in 0 until (doc.w + TILE - 1) / TILE) dirty.add(tileKey(tx, ty))
        // Tiles past a canvas made smaller are let go.
        val keep = dirty.toHashSet()
        val it = bitmaps.entries.iterator()
        while (it.hasNext()) { val e = it.next(); if (e.key !in keep) { e.value.recycle(); it.remove() } }
    }

    // -- the view transform -------------------------------------------------------------------

    private fun updateMatrix() {
        matrix.reset()
        if (flipped) {
            matrix.postScale(-1f, 1f, (doc.w / 2.0).toFloat(), 0f)
        }
        matrix.postScale(zoom.toFloat(), zoom.toFloat())
        matrix.postRotate(angle.toFloat())
        matrix.postTranslate(tx.toFloat(), ty.toFloat())
        matrix.invert(inverse)
    }

    fun fit() {
        if (width == 0) return
        // Clear of the bars floating at the top of the canvas (the header is above it).
        val top = 64 * dp; val bottom = 24 * dp; val side = 24 * dp
        zoom = min((width - 2 * side) / doc.w.toDouble(), (height - top - bottom) / doc.h.toDouble())
        angle = 0.0
        tx = (width - doc.w * zoom) / 2
        ty = top + (height - top - bottom - doc.h * zoom) / 2
        updateMatrix()
        invalidate()
    }

    fun flip() {
        // Flipped about the middle of the screen, so the picture stays where it is.
        val c = toCanvas(width / 2.0, height / 2.0)
        flipped = !flipped
        updateMatrix()
        val v = toView(c[0], c[1])
        tx += width / 2.0 - v[0]; ty += height / 2.0 - v[1]
        updateMatrix()
        invalidate()
    }

    fun actualSize() {
        val c = toCanvas(width / 2.0, height / 2.0)
        zoom = 1.0
        updateMatrix()
        val v = toView(c[0], c[1])
        tx += width / 2.0 - v[0]; ty += height / 2.0 - v[1]
        updateMatrix()
        invalidate()
    }

    fun toCanvas(x: Double, y: Double): DoubleArray {
        val p = floatArrayOf(x.toFloat(), y.toFloat())
        inverse.mapPoints(p)
        return doubleArrayOf(p[0].toDouble(), p[1].toDouble())
    }

    fun toView(x: Double, y: Double): DoubleArray {
        val p = floatArrayOf(x.toFloat(), y.toFloat())
        matrix.mapPoints(p)
        return doubleArrayOf(p[0].toDouble(), p[1].toDouble())
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (!placed && w > 0) {
            placed = true
            fit()
        } else {
            tx += (w - ow) / 2.0; ty += (h - oh) / 2.0
            updateMatrix()
        }
    }

    // -- compositing --------------------------------------------------------------------------

    private fun layersShown(): List<Layer> {
        val o = override ?: return doc.layers
        return doc.layers.mapIndexed { i, l -> if (i == o.first) l.with(tiles = o.second) else l }
    }

    /** One tile of the picture as it is to be shown now. */
    private fun compose(key: Long): IntArray {
        val layers = layersShown()
        val out = IntArray(TILE_PX)
        val s = surface
        val paper = doc.paperPixel
        val tex = doc.texture
        if (s != null && surfaceLayer in layers.indices) {
            if (belowFor != surfaceLayer) { below.clear(); belowFor = surfaceLayer }
            val b = below.getOrPut(key) {
                IntArray(TILE_PX).also { fillPaper(it, tileX(key), tileY(key), paper, tex); compositeTile(layers, key, it, 0, surfaceLayer) }
            }
            System.arraycopy(b, 0, out, 0, TILE_PX)
            compositeTile(layers, key, out, surfaceLayer, layers.size, live = mapOf(surfaceLayer to s.read(key)))
        } else {
            fillPaper(out, tileX(key), tileY(key), paper, tex)
            compositeTile(layers, key, out)
        }
        return out
    }

    private fun upload(key: Long, px: IntArray) {
        val bmp = bitmaps.getOrPut(key) { Bitmap.createBitmap(TILE, TILE, Bitmap.Config.ARGB_8888) }
        // Premultiplied ARGB ints to the bitmap's bytes, R G B A in memory.
        for (i in 0 until TILE_PX) {
            val c = px[i]
            swizzle[i] = (c and 0xFF00FF00.toInt()) or ((c shr 16) and 0xFF) or ((c and 0xFF) shl 16)
        }
        bmp.copyPixelsFromBuffer(IntBuffer.wrap(swizzle))
    }

    /** Bring dirty tiles up to date, those on screen first, for at most [budget] ms. */
    private fun refresh(budget: Long) {
        if (dirty.isEmpty()) return
        val start = SystemClock.uptimeMillis()
        val seen = visibleTiles()
        val order = dirty.sortedBy { if (it in seen) 0 else 1 }
        for (k in order) {
            if (k !in seen && bitmaps.containsKey(k) && SystemClock.uptimeMillis() - start > budget / 2) continue
            dirty.remove(k)
            upload(k, compose(k))
            if (SystemClock.uptimeMillis() - start > budget) break
        }
        if (dirty.isNotEmpty()) postInvalidateOnAnimation()
    }

    private fun visibleTiles(): Set<Long> {
        val pts = listOf(toCanvas(0.0, 0.0), toCanvas(width.toDouble(), 0.0), toCanvas(0.0, height.toDouble()), toCanvas(width.toDouble(), height.toDouble()))
        val x0 = max(0, (pts.minOf { it[0] } / TILE).toInt()); val x1 = min((doc.w - 1) / TILE, (pts.maxOf { it[0] } / TILE).toInt())
        val y0 = max(0, (pts.minOf { it[1] } / TILE).toInt()); val y1 = min((doc.h - 1) / TILE, (pts.maxOf { it[1] } / TILE).toInt())
        val out = HashSet<Long>()
        for (y in y0..y1) for (x in x0..x1) out.add(tileKey(x, y))
        return out
    }

    // -- drawing ------------------------------------------------------------------------------

    private val tilePaint = Paint().apply { isFilterBitmap = true }
    private val tileDst = RectF()
    private val checker: Paint by lazy {
        val b = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.WHITE)
        val g = Paint().apply { color = Color.rgb(214, 214, 214) }
        c.drawRect(0f, 0f, 8f, 8f, g); c.drawRect(8f, 8f, 16f, 16f, g)
        Paint().apply { shader = BitmapShader(b, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) }
    }
    private val shadow = Paint().apply { color = Color.argb(40, 0, 0, 0) }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * resources.displayMetrics.density }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * resources.displayMetrics.density }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private var selOverlay: Bitmap? = null
    private var selFor: Selection? = null
    private var antsPhase = 0f

    override fun onDraw(c: Canvas) {
        refresh(if (surface != null) 10 else 14)
        c.drawColor(if (ui.dark) Color.rgb(30, 30, 33) else Color.rgb(222, 222, 224))
        c.save()
        c.concat(matrix)
        val r = RectF(0f, 0f, doc.w.toFloat(), doc.h.toFloat())
        c.drawRect(r.left + 3 / zoom.toFloat(), r.top + 4 / zoom.toFloat(), r.right + 3 / zoom.toFloat(), r.bottom + 4 / zoom.toFloat(), shadow)
        if (doc.transparent) {
            c.save()
            c.scale(1 / zoom.toFloat(), 1 / zoom.toFloat())
            c.drawRect(0f, 0f, (doc.w * zoom).toFloat(), (doc.h * zoom).toFloat(), checker)
            c.restore()
        }
        c.clipRect(r)
        tilePaint.isFilterBitmap = zoom < 2.0
        // Each tile drawn a little over its right and bottom neighbours, in order, so that no seam shows
        // where filtering fades a tile's edge.
        val over = (0.75 / zoom).toFloat().coerceAtMost(2f)
        for (k in bitmaps.keys.sortedWith(compareBy({ tileY(it) }, { tileX(it) }))) {
            val b = bitmaps[k] ?: continue
            val x = (tileX(k) * TILE).toFloat(); val y = (tileY(k) * TILE).toFloat()
            tileDst.set(x, y, x + TILE + over, y + TILE + over)
            c.drawBitmap(b, null, tileDst, tilePaint)
        }
        liftedBitmap?.let { lb ->
            val l = lifted ?: return@let
            val cs = corners ?: return@let
            val m = Matrix()
            val src = floatArrayOf(0f, 0f, l.bw.toFloat(), 0f, l.bw.toFloat(), l.bh.toFloat(), 0f, l.bh.toFloat())
            m.setPolyToPoly(src, 0, FloatArray(8) { cs[it].toFloat() }, 0, 4)
            c.drawBitmap(lb, m, tilePaint)
        }
        c.save()
        selectionMove()?.let { c.concat(it) }
        drawSelection(c)
        c.restore()
        c.restore()
        drawAnts(c)
        drawGuides(c)
        drawPath(c)
        drawTransform(c)
        drawCursor(c)
        drawLoupe(c)
        if (dirty.isNotEmpty()) postInvalidateOnAnimation()
    }

    private var selEdges: Path? = null
    private var selBounds: RectF? = null

    /**
     * The edge of a mask as closed outlines (each cell's sides between inside and outside, joined
     * end to end and straight runs merged), so that dashes run along it unbroken.
     */
    private fun outline(inside: BooleanArray, w: Int, h: Int, sc: Float): Path {
        fun inn(x: Int, y: Int) = x in 0 until w && y in 0 until h && inside[y * w + x]
        // Edges go clockwise round each inside cell: from vertex a to vertex b (vertex = y * (w + 1) + x).
        val next = HashMap<Int, MutableList<Int>>()
        fun edge(ax: Int, ay: Int, bx: Int, by: Int) { next.getOrPut(ay * (w + 1) + ax) { ArrayList(2) }.add(by * (w + 1) + bx) }
        for (y in 0 until h) for (x in 0 until w) if (inside[y * w + x]) {
            if (!inn(x, y - 1)) edge(x, y, x + 1, y)
            if (!inn(x + 1, y)) edge(x + 1, y, x + 1, y + 1)
            if (!inn(x, y + 1)) edge(x + 1, y + 1, x, y + 1)
            if (!inn(x - 1, y)) edge(x, y + 1, x, y)
        }
        val out = Path()
        val W = w + 1
        for (start in next.keys.toIntArray()) while (start in next) {
            var at = start
            out.moveTo((at % W) * sc, (at / W) * sc)
            var dx = 0; var dy = 0
            var guard = 0
            while (guard++ < 4_000_000) {
                val list = next[at] ?: break
                val to = list.removeAt(list.size - 1)
                if (list.isEmpty()) next.remove(at)
                val ndx = (to % W) - (at % W); val ndy = (to / W) - (at / W)
                // A turn: the run so far ends at the corner.
                if (ndx != dx || ndy != dy) out.lineTo((at % W) * sc, (at / W) * sc)
                dx = ndx; dy = ndy
                at = to
                if (at == start) break
            }
            out.lineTo((at % W) * sc, (at / W) * sc)
            out.close()
        }
        return out
    }
    private var selScale = 4
    private var selBorn = 0L
    private val antsWhite = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }
    private val antsDark = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.rgb(25, 25, 30) }

    /**
     * The selection: what is selected is tinted, and its edge walks (marching ants), as selections
     * show everywhere; a new selection flashes for a moment so that it is seen to have been made.
     */
    private fun drawSelection(c: Canvas) {
        val sel = ui.selection ?: run { selOverlay = null; selFor = null; selEdges = null; selBounds = null; return }
        if (selFor !== sel) {
            selFor = sel
            selOverlay = null; selEdges = null; selBounds = null
            traceSelection(sel)
        }
        val o = selOverlay ?: return
        val age = SystemClock.uptimeMillis() - selBorn
        val flash = if (age < 600) 1f + 2.2f * (1f - age / 600f) else 1f
        val paint = Paint().apply { isFilterBitmap = true }
        // The flash: the tint drawn again over itself, fading to once.
        val sc = selScale.toFloat()
        val dst = RectF(0f, 0f, o.width * sc, o.height * sc)
        c.drawBitmap(o, null, dst, paint)
        if (flash > 1f) {
            paint.alpha = (255 * (flash - 1f) / 2.2f).toInt().coerceIn(0, 255)
            c.drawBitmap(o, null, dst, paint)
            c.drawBitmap(o, null, dst, paint)
        }
    }

    /** Work out a selection's tint and outline off the main thread; it shows when they are done. */
    private fun traceSelection(sel: Selection) {
        val dw = doc.w; val dh = doc.h
        Thread {
            val sc = if (maxOf(dw, dh) <= 4096) 2 else 4
            val w = (dw + sc - 1) / sc; val h = (dh + sc - 1) / sc
            val px = IntArray(w * h)
            val inside = BooleanArray(w * h)
            var bx0 = w; var by0 = h; var bx1 = -1; var by1 = -1
            for (y in 0 until h) for (x in 0 until w) {
                val v = sel.value(minOf(dw - 1, x * sc + sc / 2), minOf(dh - 1, y * sc + sc / 2))
                px[y * w + x] = Color.argb(v * 60 / 255, 53, 132, 228)
                if (v >= 128) {
                    inside[y * w + x] = true
                    if (x < bx0) bx0 = x; if (x > bx1) bx1 = x; if (y < by0) by0 = y; if (y > by1) by1 = y
                }
            }
            val shown = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
            val edges = outline(inside, w, h, sc.toFloat())
            main.post {
                if (selFor !== sel) return@post
                selScale = sc
                selBorn = SystemClock.uptimeMillis()
                selOverlay = shown
                selEdges = edges
                selBounds = if (bx1 < 0) null else RectF(bx0 * sc.toFloat(), by0 * sc.toFloat(), (bx1 + 1) * sc.toFloat(), (by1 + 1) * sc.toFloat())
                invalidate()
            }
        }.start()
    }

    /** Where a transform under way has taken the selection (canvas to canvas), or null. */
    private fun selectionMove(): Matrix? {
        val a = startCorners ?: return null
        val b = corners ?: return null
        return Matrix().apply { setPolyToPoly(FloatArray(8) { a[it].toFloat() }, 0, FloatArray(8) { b[it].toFloat() }, 0, 4) }
    }

    /** The selection's walking edge (marching ants), in view pixels: the same width at any zoom. */
    private fun drawAnts(c: Canvas) {
        val e = selEdges ?: run { if (ui.selectionBox != null) ui.selectionBox = null; return }
        if (ui.selection == null) return
        val v = Path()
        e.transform(Matrix().apply { selectionMove()?.let { set(it) }; postConcat(matrix) }, v)
        antsWhite.strokeWidth = 1.2f * dp
        antsDark.strokeWidth = 1.2f * dp
        val phase = ((SystemClock.uptimeMillis() / 60) % 12).toFloat() * dp
        antsDark.pathEffect = DashPathEffect(floatArrayOf(6 * dp, 6 * dp), 12 * dp - phase)
        c.drawPath(v, antsWhite)
        c.drawPath(v, antsDark)
        postInvalidateDelayed(60)
        // Where it is on the screen, for the bar of what can be done with it.
        selBounds?.let { b ->
            val r = RectF()
            matrix.mapRect(r, b)
            val now = ui.selectionBox
            if (now == null || kotlin.math.abs(now.left - r.left) > 1 || kotlin.math.abs(now.bottom - r.bottom) > 1 ||
                kotlin.math.abs(now.right - r.right) > 1 || kotlin.math.abs(now.top - r.top) > 1) ui.selectionBox = r
        }
    }

    private fun drawGuides(c: Canvas) {
        val accent = Color.rgb(53, 132, 228)
        if (ui.symmetryOn) {
            dash.color = accent
            dash.pathEffect = DashPathEffect(floatArrayOf(10 * dp, 6 * dp), 0f)
            for (g in ui.symmetry.guides(hypot(doc.w.toDouble(), doc.h.toDouble()))) {
                val a = toView(g[0], g[1]); val b = toView(g[2], g[3])
                c.drawLine(a[0].toFloat(), a[1].toFloat(), b[0].toFloat(), b[1].toFloat(), dash)
            }
            if (ui.editingGuide == "symmetry") {
                val v = toView(ui.symmetry.cx, ui.symmetry.cy)
                handle(c, v[0], v[1], accent)
                val h = symmetryTurnHandle()
                handle(c, h[0], h[1], Color.rgb(230, 120, 40))
            }
        }
        val ruler = ui.ruler
        if (ruler != null && ui.rulerOn) {
            line.color = Color.rgb(230, 120, 40)
            val pts = ruler.pts.map { toView(it[0], it[1]) }
            when (ruler.kind) {
                "line" -> c.drawLine(pts[0][0].toFloat(), pts[0][1].toFloat(), pts[1][0].toFloat(), pts[1][1].toFloat(), line)
                "circle" -> {
                    c.drawCircle(pts[0][0].toFloat(), pts[0][1].toFloat(), 6 * dp, line)
                }
                "ellipse" -> {
                    val cx = ruler.pts[0]; val ax = ruler.pts[1]; val ay = ruler.pts[2]
                    val rx = hypot(ax[0] - cx[0], ax[1] - cx[1]); val ry = hypot(ay[0] - cx[0], ay[1] - cx[1])
                    val th = Math.toDegrees(atan2(ax[1] - cx[1], ax[0] - cx[0]))
                    c.save(); c.concat(matrix)
                    c.rotate(th.toFloat(), cx[0].toFloat(), cx[1].toFloat())
                    line.strokeWidth = (1.5f * dp) / zoom.toFloat()
                    c.drawOval(RectF((cx[0] - rx).toFloat(), (cx[1] - ry).toFloat(), (cx[0] + rx).toFloat(), (cx[1] + ry).toFloat()), line)
                    line.strokeWidth = 1.5f * dp
                    c.restore()
                }
                else -> {
                    // Lines from each vanishing point, fanning out over the canvas.
                    line.color = Color.argb(110, 230, 120, 40)
                    for (vp in ruler.pts) for (k in 0 until 12) {
                        val t = k / 11.0
                        val ex = doc.w * t; val ey0 = 0.0; val ey1 = doc.h.toDouble()
                        for (ey in doubleArrayOf(ey0, ey1)) {
                            val a = toView(vp[0], vp[1]); val b = toView(ex, ey)
                            c.drawLine(a[0].toFloat(), a[1].toFloat(), b[0].toFloat(), b[1].toFloat(), line)
                        }
                    }
                    line.color = Color.rgb(230, 120, 40)
                }
            }
            if (ui.editingGuide == "ruler") for (p in pts) handle(c, p[0], p[1], Color.rgb(230, 120, 40))
        }
    }

    private fun handle(c: Canvas, x: Double, y: Double, color: Int) {
        dot.color = Color.WHITE
        c.drawCircle(x.toFloat(), y.toFloat(), 9 * dp, dot)
        dot.color = color
        c.drawCircle(x.toFloat(), y.toFloat(), 6 * dp, dot)
    }

    private fun symmetryTurnHandle(): DoubleArray {
        val s = ui.symmetry
        val v = toView(s.cx, s.cy)
        val a = Math.toRadians(s.angle + angle - 90)
        return doubleArrayOf(v[0] + Math.cos(a) * 70 * dp, v[1] + Math.sin(a) * 70 * dp)
    }

    private fun drawPath(c: Canvas) {
        if (path.size < 2) return
        dash.color = Color.rgb(30, 30, 34)
        antsPhase = (antsPhase + 1) % 16
        dash.pathEffect = DashPathEffect(floatArrayOf(6 * dp, 4 * dp), antsPhase)
        val p = Path()
        val first = toView(path[0][0], path[0][1])
        p.moveTo(first[0].toFloat(), first[1].toFloat())
        for (q in path.drop(1)) { val v = toView(q[0], q[1]); p.lineTo(v[0].toFloat(), v[1].toFloat()) }
        if (ui.tool == "lassofill" || ui.selectMode == "lasso") p.close()
        c.drawPath(p, dash)
    }

    private fun drawTransform(c: Canvas) {
        val cs = corners ?: return
        val v = (0 until 4).map { toView(cs[2 * it], cs[2 * it + 1]) }
        line.color = Color.rgb(53, 132, 228)
        val p = Path()
        p.moveTo(v[0][0].toFloat(), v[0][1].toFloat())
        for (i in 1..3) p.lineTo(v[i][0].toFloat(), v[i][1].toFloat())
        p.close()
        c.drawPath(p, line)
        for (q in v) handle(c, q[0], q[1], Color.rgb(53, 132, 228))
        if (ui.transformMode == "free") {
            val t = turnHandle()
            c.drawLine(((v[0][0] + v[1][0]) / 2).toFloat(), ((v[0][1] + v[1][1]) / 2).toFloat(), t[0].toFloat(), t[1].toFloat(), line)
            handle(c, t[0], t[1], Color.rgb(46, 160, 90))
        }
    }

    private fun turnHandle(): DoubleArray {
        val cs = corners!!
        val v = (0 until 4).map { toView(cs[2 * it], cs[2 * it + 1]) }
        val mx = (v[0][0] + v[1][0]) / 2; val my = (v[0][1] + v[1][1]) / 2
        val cx = v.sumOf { it[0] } / 4; val cy = v.sumOf { it[1] } / 4
        val d = max(1.0, hypot(mx - cx, my - cy))
        return doubleArrayOf(mx + (mx - cx) / d * 36 * dp, my + (my - cy) / d * 36 * dp)
    }

    private fun drawCursor(c: Canvas) {
        val h = hover ?: return
        if (!ui.isBrushTool && ui.tool != "liquify") return
        val size = if (ui.tool == "liquify") ui.liquifySize else ui.brush().size
        val r = (size / 2 * zoom).toFloat()
        val v = toView(h[0], h[1])
        line.color = Color.argb(150, 0, 0, 0)
        c.drawCircle(v[0].toFloat(), v[1].toFloat(), max(2f, r), line)
        line.color = Color.argb(150, 255, 255, 255)
        c.drawCircle(v[0].toFloat(), v[1].toFloat(), max(2f, r) + 1.5f * dp, line)
    }

    private fun drawLoupe(c: Canvas) {
        if (!picking) return
        val at = pickAt ?: return
        val v = toView(at[0], at[1])
        val col = pickColor(at[0], at[1]) ?: return
        val rgb = straight(col)
        dot.color = Color.rgb((rgb[0] * 255).toInt(), (rgb[1] * 255).toInt(), (rgb[2] * 255).toInt())
        val cy = v[1] - 90 * dp
        c.drawCircle(v[0].toFloat(), cy.toFloat(), 44 * dp, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        c.drawCircle(v[0].toFloat(), cy.toFloat(), 38 * dp, dot)
        val cur = ui.color
        dot.color = Color.rgb((cur[0] * 255).toInt(), (cur[1] * 255).toInt(), (cur[2] * 255).toInt())
        c.drawArc(RectF((v[0] - 38 * dp).toFloat(), (cy - 38 * dp).toFloat(), (v[0] + 38 * dp).toFloat(), (cy + 38 * dp).toFloat()), 0f, 180f, true, dot)
    }

    // -- input --------------------------------------------------------------------------------

    override fun onHoverEvent(e: MotionEvent): Boolean {
        if (e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) {
            hover = if (e.actionMasked == MotionEvent.ACTION_HOVER_EXIT) null else toCanvas(e.x.toDouble(), e.y.toDouble())
            penUsed = SystemClock.uptimeMillis()
            invalidate()
            return true
        }
        return super.onHoverEvent(e)
    }

    private fun isPen(e: MotionEvent, i: Int): Boolean {
        val t = e.getToolType(i)
        return t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER || t == MotionEvent.TOOL_TYPE_MOUSE
    }

    private fun pressure(e: MotionEvent, i: Int, h: Int = -1): Double {
        if (e.getToolType(i) == MotionEvent.TOOL_TYPE_FINGER || e.getToolType(i) == MotionEvent.TOOL_TYPE_MOUSE) return 1.0
        val p = (if (h >= 0) e.getHistoricalPressure(i, h) else e.getPressure(i)).toDouble().coerceIn(0.0, 1.0)
        return p.pow(ui.pressureCurve)
    }

    private fun tilt(e: MotionEvent, i: Int, h: Int = -1): Double {
        val t = (if (h >= 0) e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, i, h) else e.getAxisValue(MotionEvent.AXIS_TILT, i)).toDouble()
        return (t / (Math.PI / 2)).coerceIn(0.0, 1.0)
    }

    @SuppressLint("ClickableViewAccessibility")
    private var toolPointer = -1

    private fun resetTouchStream() {
        main.removeCallbacks(pickCheck)
        if (penActive) cancelStroke()
        penActive = false
        penByFinger = false
        toolPointer = -1
        fingers.clear()
        gestureStart = null
        gAnchor = null
        tapFrom = null
        guideGrab = -1
        picking = false
        pickAt = null
        dragStart = null
        grab = -1
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val i = e.actionIndex
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_DOWN) {
            resetTouchStream()
            if (action == MotionEvent.ACTION_CANCEL) {
                invalidate()
                return true
            }
        }
        // Touching the canvas puts away a panel (not the adjustments: they preview on it).
        if (e.actionMasked == MotionEvent.ACTION_DOWN && ui.panel != null && ui.panel != "adjust") ui.panel = null
        // A second finger down while one finger was working a tool: it was the start of a pinch.
        if (penActive && penByFinger && !isPen(e, i) && e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            cancelStroke()
            grab = -1
            penActive = false
            dragStart = null
            picking = false
            fingers.clear()
            for (k in 0 until e.pointerCount) fingers[e.getPointerId(k)] = doubleArrayOf(e.getX(k).toDouble(), e.getY(k).toDouble())
            tapMax = fingers.size; tapStart = SystemClock.uptimeMillis(); tapTravel = 1000.0
            startGesture()
            invalidate()
            return true
        }
        // The pen paints; with "paint with a finger" on, so does one finger alone.
        if (isPen(e, i) && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)) {
            resetTouchStream()
            toolPointer = e.getPointerId(i)
            penEvent(e, i, MotionEvent.ACTION_DOWN)
            return true
        }
        if (penActive) {
            val index = e.findPointerIndex(toolPointer)
            if (index >= 0 && action == MotionEvent.ACTION_MOVE) penEvent(e, index, action)
            if (index == i && (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP)) {
                penEvent(e, index, MotionEvent.ACTION_UP)
                toolPointer = -1
            }
            return true
        }
        // The pen works the tools and fingers move the canvas, whatever the tool, as in the notebooks;
        // "paint with a finger" (for tablets without a pen) gives one finger the tools as well.
        // The colour panel's eyedropper waits for a tap of either.
        val fingerWorks = ui.fingerPaint || ui.picking != null
        if (fingerWorks && fingers.isEmpty() && e.pointerCount == 1 && e.actionMasked == MotionEvent.ACTION_DOWN &&
            SystemClock.uptimeMillis() - penUsed > 400 && ui.editingGuide == null) {
            toolPointer = e.getPointerId(i)
            penEvent(e, i, action)
            return true
        }
        fingerEvent(e)
        return true
    }

    private fun penEvent(e: MotionEvent, i: Int, action: Int) {
        // Only a real pen holds fingers off for a moment after it (a resting hand); a finger painting does not.
        if (isPen(e, i)) penUsed = SystemClock.uptimeMillis()
        val c = toCanvas(e.getX(i).toDouble(), e.getY(i).toDouble())
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                penActive = true
                penByFinger = !isPen(e, i)
                penErasing = e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER
                hover = null
                if (ui.editingGuide != null && grabGuide(e.getX(i).toDouble(), e.getY(i).toDouble())) return
                begin(c[0], c[1], pressure(e, i), tilt(e, i))
            }
            MotionEvent.ACTION_MOVE -> {
                if (guideGrab >= 0) { moveGuide(e.getX(i).toDouble(), e.getY(i).toDouble()); return }
                for (h in 0 until e.historySize) {
                    val hc = toCanvas(e.getHistoricalX(i, h).toDouble(), e.getHistoricalY(i, h).toDouble())
                    move(hc[0], hc[1], pressure(e, i, h), tilt(e, i, h))
                }
                move(c[0], c[1], pressure(e, i), tilt(e, i))
                flush()
            }
            MotionEvent.ACTION_UP -> {
                if (guideGrab >= 0) { penActive = false; guideGrab = -1; return }
                // Where the pen was lifted is the stroke's last point.
                // (A pen reports no pressure as it leaves the screen: the stroke keeps the last it had.)
                val up = pressure(e, i).takeIf { it > 0.01 } ?: raw.lastOrNull()?.p ?: 1.0
                move(c[0], c[1], up, tilt(e, i))
                penActive = false
                end(c[0], c[1])
            }
            MotionEvent.ACTION_CANCEL -> {
                penActive = false
                guideGrab = -1
                cancelStroke()
            }
        }
    }

    // -- tools --------------------------------------------------------------------------------

    private val tool get() = if (penErasing) "erase" else if (ui.picking != null) "eyedropper" else ui.tool

    private fun layerOk(): Boolean {
        val l = ui.layer
        if (l.locked) { ui.app.show(tr("图层已锁定")); return false }
        if (!l.visible) { ui.app.show(tr("图层已隐藏")); return false }
        return true
    }

    private fun begin(x: Double, y: Double, p: Double, t: Double) {
        dragStart = doubleArrayOf(x, y)
        when (tool) {
            "erase" -> if (ui.brushId("erase") == Brush.STROKE_ERASER) beginStrokeErase(x, y) else beginBrush(x, y, p, t)
            "paint", "smudge", "blur" -> beginBrush(x, y, p, t)
            "liquify" -> {
                if (!layerOk()) { dragStart = null; return }
                val idx = ui.layerIndex
                val s = Surface(doc.w, doc.h, doc.layers[idx].tiles)
                surface = s
                surfaceLayer = idx
                below.clear()
                liquify = Liquify(s, ui.liquifyMode, ui.liquifySize, ui.liquifyStrength, ui.selection)
                liquify!!.add(x, y, p)
                flush()
            }
            "lassofill" -> path = arrayListOf(doubleArrayOf(x, y))
            "select" -> path = arrayListOf(doubleArrayOf(x, y))
            "transform" -> grabTransform(x, y)
            "eyedropper" -> { pickAt = doubleArrayOf(x, y); picking = true; invalidate() }
        }
    }

    private fun beginBrush(x: Double, y: Double, p: Double, t: Double) {
        if (!layerOk()) { dragStart = null; return }
        val idx = ui.layerIndex
        val l = doc.layers[idx]
        val s = Surface(doc.w, doc.h, l.tiles)
        surface = s
        surfaceLayer = idx
        below.clear()
        val b = ui.brush(tool)
        painter = Painter(s, l.tiles, b, ui.color, if (ui.symmetryOn) ui.symmetry else null, ui.selection, l.alphaLock)
        recSamples = ArrayList()
        recBrush = b
        recBefore = l.tiles

        snap = ui.ruler?.takeIf { ui.rulerOn }?.snapper(doubleArrayOf(x, y))
        raw.clear()
        shaped = false
        lastMove = SystemClock.uptimeMillis()
        lastMoveAt = doubleArrayOf(x, y)
        move(x, y, p, t)
        flush()
    }

    private fun move(x0: Double, y0: Double, p: Double, t: Double) {
        var x = x0; var y = y0
        if (strokeErasing) { strokeEraseAt(x, y); return }
        when (tool) {
            "paint", "smudge", "blur", "erase" -> {
                val pt = painter ?: return
                if (shaped) return
                snap?.let { val q = it(x, y); x = q[0]; y = q[1] }
                raw.add(Sample(x, y, p, t))
                recSamples.add(Sample(x, y, p, t))
                pt.add(Sample(x, y, p, t))
                // Held still at the end: a quick shape, a moment later.
                if (ui.quickShape && tool == "paint") {
                    if (hypot(x - lastMoveAt[0], y - lastMoveAt[1]) > 3 / zoom) {
                        lastMoveAt = doubleArrayOf(x, y)
                        main.removeCallbacks(holdCheck)
                        main.postDelayed(holdCheck, 600)
                    }
                }
            }
            "liquify" -> liquify?.add(x, y, p)
            "lassofill" -> path.add(doubleArrayOf(x, y))
            "select" -> {
                val st = dragStart ?: return
                when (ui.selectMode) {
                    "lasso" -> path.add(doubleArrayOf(x, y))
                    "rect" -> path = arrayListOf(st, doubleArrayOf(x, st[1]), doubleArrayOf(x, y), doubleArrayOf(st[0], y), st)
                    "ellipse" -> {
                        val cx = (st[0] + x) / 2; val cy = (st[1] + y) / 2; val rx = abs(x - st[0]) / 2; val ry = abs(y - st[1]) / 2
                        path = ArrayList((0..64).map { k -> val a = 2 * Math.PI * k / 64; doubleArrayOf(cx + Math.cos(a) * rx, cy + Math.sin(a) * ry) })
                    }
                }
                invalidate()
            }
            "transform" -> dragTransform(x, y)
            "eyedropper" -> { pickAt = doubleArrayOf(x, y); invalidate() }
        }
        if (tool == "lassofill") invalidate()
    }

    /** Show what was painted since the last frame. */
    private fun flush() {
        val s = surface ?: return
        dirty.addAll(s.takeDirty())
        invalidate()
    }

    private fun end(x: Double, y: Double) {
        main.removeCallbacks(holdCheck)
        if (strokeErasing) { strokeErasing = false; dragStart = null; return }
        when (tool) {
            "paint", "smudge", "blur", "erase" -> {
                painter?.finish()
                commitSurface()
                if (tool == "paint") ui.rememberColor(ui.color)
            }
            "liquify" -> commitSurface()
            "fill" -> bucket(x, y)
            "lassofill" -> {
                val pts = path
                path = ArrayList()
                if (pts.size > 2) fillCover { Fill.lasso(doc.w, doc.h, pts) }
                invalidate()
            }
            "select" -> {
                val pts = path
                path = ArrayList()
                val st = dragStart
                if (ui.selectMode == "thing") thing(x, y)
                else if (ui.selectMode == "wand" || (pts.size < 3 && st != null && hypot(x - st[0], y - st[1]) < 4 / zoom)) {
                    if (ui.selectMode == "wand") wand(x, y) else ui.selection = null
                } else if (pts.size > 2) {
                    val made = Selection.polygon(doc.w, doc.h, pts)
                    val cur = ui.selection
                    ui.selection = if (cur == null || ui.selectCombine == "replace") made else cur.combine(made, ui.selectCombine)
                    if (ui.selection?.empty == true) ui.selection = null
                }
                invalidate()
            }
            "transform" -> { grab = -1 }
            "eyedropper" -> {
                picking = false
                val then = ui.picking
                ui.picking = null
                pickColor(x, y)?.let { c ->
                    if ((c ushr 24) > 0) { if (then != null) then(straight(c)) else ui.setColor(straight(c), remember = true) }
                }
                invalidate()
            }
        }
        dragStart = null
    }

    private fun commitSurface() {
        val s = surface ?: return
        val idx = surfaceLayer
        surface = null
        painter = null
        liquify = null
        surfaceLayer = -1
        val brush = recBrush
        val before = recBefore
        recBrush = null; recBefore = null
        if (s.changed && idx in doc.layers.indices) {
            val l = doc.layers[idx]
            val touched = s.touched().toSet()
            val after = s.commit()
            doc.setLayers(doc.layers.mapIndexed { i, it -> if (i == idx) l.with(tiles = after) else it }, touched)
            if (brush != null && before != null && before === l.tiles) {
                record(l.lid, StrokeRec(recSamples, brush, ui.color.copyOf(), if (ui.symmetryOn) ui.symmetry else null, ui.selection, l.alphaLock, before, after))
            }
            captureFrame()
        } else {
            below.clear()
            markAll()
        }
        invalidate()
    }

    fun finishStroke() {
        main.removeCallbacks(holdCheck)
        if (surface != null) {
            painter?.finish()
            commitSurface()
        }
        if (lifted != null) applyTransform(wait = true)   // the painting may be about to close
    }

    private fun cancelStroke() {
        main.removeCallbacks(holdCheck)
        strokeErasing = false
        recBrush = null; recBefore = null
        val s = surface
        surface = null
        painter = null
        liquify = null
        surfaceLayer = -1
        path = ArrayList()
        if (s != null) {
            below.clear()
            markAll()
            invalidate()
        }
    }

    /** The pen held still at the end of a stroke: it becomes the shape it was meant to be. */
    private fun quickShapeNow() {
        val pt = painter ?: return
        if (shaped || !penActive || raw.size < 5) return
        val fit = QuickShape.fit(raw) ?: return
        shaped = true
        val idx = surfaceLayer
        val l = doc.layers.getOrNull(idx) ?: return
        val s = surface ?: return
        pt.restart()
        val again = Painter(s, l.tiles, pt.brush.copy(stabilizer = 0.0), ui.color, if (ui.symmetryOn) ui.symmetry else null, ui.selection, l.alphaLock)
        for (q in fit.pts) again.add(q)
        again.finish()
        recSamples = ArrayList(fit.pts)
        recBrush = again.brush
        painter = again
        flush()
        ui.app.show(tr(when (fit.kind) { "line" -> "直线"; "circle" -> "圆"; "ellipse" -> "椭圆"; "rectangle" -> "矩形"; "triangle" -> "三角形"; else -> "折线" }))
    }

    // -- the stroke eraser ----------------------------------------------------------------------

    /** A stroke as painted, to paint it again (deterministically) when one under it is taken away. */
    private class StrokeRec(
        val samples: List<Sample>, val brush: Brush, val color: DoubleArray, val symmetry: Symmetry?, val selection: Selection?,
        val alphaLock: Boolean, val before: Map<Long, Tile>, val after: Map<Long, Tile>,
    ) {
        /** What keeping it holds on to: the tiles it changed. */
        val cost = after.count { (k, t) -> before[k] !== t } * TILE_PX * 4L
    }

    /**
     * Per layer, versions of the run of strokes painted on it (newest first): a run holds while each
     * stroke was painted on what the one before it left. Older versions are kept for undo and redo.
     */
    private val strokeLogs = HashMap<String, ArrayDeque<List<StrokeRec>>>()

    /** The strokes that led to [tiles] on a layer, if they were painted here since it was opened. */
    private fun strokesTo(lid: String, tiles: Map<Long, Tile>): List<StrokeRec>? {
        for (v in strokeLogs[lid] ?: return null) {
            val j = v.indexOfLast { it.after === tiles }
            if (j >= 0) return v.subList(0, j + 1)
        }
        return null
    }

    private fun pushLog(lid: String, list: List<StrokeRec>) {
        val q = strokeLogs.getOrPut(lid) { ArrayDeque() }
        q.addFirst(if (list.size > 300) list.takeLast(300) else list)
        while (q.size > 30) q.removeLast()
        // Kept within a share of the memory undo may use: old versions go first, then old strokes.
        val budget = doc.undoBudget / 2
        fun held() = q.flatten().distinctBy { System.identityHashCode(it) }.sumOf { it.cost }
        while (held() > budget && (q.size > 1 || q.first().size > 1)) {
            if (q.size > 1) q.removeLast() else q.addFirst(q.removeFirst().let { it.subList(it.size / 2, it.size).toList() })
        }
    }

    private fun record(lid: String, r: StrokeRec) {
        pushLog(lid, (strokesTo(lid, r.before) ?: emptyList()) + r)
    }

    private fun beginStrokeErase(x: Double, y: Double) {
        if (!layerOk()) { dragStart = null; return }
        val l = ui.layer
        if (strokesTo(l.lid, l.tiles).isNullOrEmpty()) {
            ui.app.show(tr("这一层没有可以整笔擦掉的笔画：笔画橡皮只擦这次打开后、在这一层画的笔画"))
            dragStart = null
            return
        }
        strokeErasing = true
        strokeErased = false
        lastErase = null
        strokeEraseAt(x, y)
    }

    /** Take away the newest stroke under the eraser (and those it crosses on the way from the last point). */
    private fun strokeEraseAt(x: Double, y: Double) {
        val l = ui.layer
        val r = maxOf(ui.brush("erase").size / 2, 10 * dp / zoom)
        val from = lastErase ?: doubleArrayOf(x, y)
        lastErase = doubleArrayOf(x, y)
        val steps = maxOf(1, (hypot(x - from[0], y - from[1]) / r).toInt())
        for (k in 1..steps) {
            val t = k / steps.toDouble()
            val px = from[0] + (x - from[0]) * t; val py = from[1] + (y - from[1]) * t
            val log = strokesTo(l.lid, ui.layer.tiles) ?: return
            val hit = log.indexOfLast { touches(it, px, py, r) }
            if (hit < 0) continue
            removeStroke(ui.layer, log, hit)
        }
    }

    /** Whether a stroke changed any pixel within [r] of a point. */
    private fun touches(s: StrokeRec, x: Double, y: Double, r: Double): Boolean {
        val step = maxOf(1.0, r / 3)
        var dy = -r
        while (dy <= r) {
            var dx = -r
            while (dx <= r) {
                if (dx * dx + dy * dy <= r * r) {
                    val px = (x + dx).toInt(); val py = (y + dy).toInt()
                    if (px in 0 until doc.w && py in 0 until doc.h) {
                        val k = tileKey(px / TILE, py / TILE)
                        val a = s.after[k]; val b = s.before[k]
                        if (a !== b) {
                            val i = (py % TILE) * TILE + px % TILE
                            if ((a?.px?.get(i) ?: 0) != (b?.px?.get(i) ?: 0)) return true
                        }
                    }
                }
                dx += step
            }
            dy += step
        }
        return false
    }

    private fun removeStroke(l: Layer, log: List<StrokeRec>, i: Int) {
        val out = ArrayList<StrokeRec>(log.subList(0, i))
        var base = log[i].before
        // The strokes painted after it, painted again on what is left.
        for (k in i + 1 until log.size) {
            val o = log[k]
            val s = Surface(doc.w, doc.h, base)
            val pt = Painter(s, base, o.brush, o.color, o.symmetry, o.selection, o.alphaLock)
            for (q in o.samples) pt.add(q)
            pt.finish()
            val after = s.commit()
            out.add(StrokeRec(o.samples, o.brush, o.color, o.symmetry, o.selection, o.alphaLock, base, after))
            base = after
        }
        val idx = doc.layers.indexOfFirst { it.lid == l.lid }
        if (idx < 0) return
        val next = doc.layers.mapIndexed { j, it -> if (j == idx) it.with(tiles = base) else it }
        // One stroke of the eraser is one step of undo, however many strokes it takes away.
        if (strokeErased) doc.replaceLayers(next) else doc.setLayers(next)
        strokeErased = true
        pushLog(l.lid, out)
    }

    // -- the bucket ---------------------------------------------------------------------------

    private fun bucket(x: Double, y: Double) {
        if (!layerOk()) return
        val ix = x.toInt(); val iy = y.toInt()
        if (ix !in 0 until doc.w || iy !in 0 until doc.h) return
        val layers = doc.layers
        val idx = ui.layerIndex
        val w = doc.w; val h = doc.h
        val all = ui.fillAll
        val tol = ui.fillTolerance; val gap = ui.fillGap; val expand = ui.fillExpand; val contiguous = ui.fillContiguous
        fillCover {
            val ref = if (all) io.github.inkpad.core.paint.flatten(layers.filter { it.visible }, w, h, 0) else layerPixels(layers[idx].tiles, w, h)
            val region = Fill.region(w, h, { px, py -> ref[py * w + px] }, ix, iy, tol, gap, contiguous)
            Fill.coverage(region, w, h, expand)
        }
    }

    /** Work out a fill's cover off the main thread, then lay the colour on the layer. */
    private fun fillCover(work: () -> ByteArray) {
        if (!layerOk()) return
        val idx = ui.layerIndex
        val l = doc.layers[idx]
        val color = ui.color.copyOf()
        val sel = ui.selection
        val w = doc.w; val h = doc.h
        val d = doc
        jobs++
        ui.busyText = tr("正在填充…")
        Thread {
            val result = runCatching {
                val cover = work()
                Fill.apply(w, h, l.tiles, cover, color, 1.0, sel, l.alphaLock)
            }
            main.post {
                jobs--
                ui.busyText = null
                result.exceptionOrNull()?.let { err ->
                    android.util.Log.e("InkpadPaint", "fill", err)
                    ui.app.show(tr("填充失败") + ": " + (err.message ?: err.toString()))
                }
                val (tiles, changed) = result.getOrNull() ?: return@post
                if (d !== doc || changed.isEmpty()) return@post
                val now = doc.layers.indexOfFirst { it.lid == l.lid }
                if (now < 0) return@post
                doc.setLayers(doc.layers.mapIndexed { i, it -> if (i == now) it.with(tiles = tiles) else it }, changed)
                ui.rememberColor(color)
                captureFrame()
            }
        }.start()
    }

    /** Select the whole thing painted under a tap, on the layer painted on. */
    private fun thing(x: Double, y: Double) {
        val l = ui.layer
        val w = doc.w; val h = doc.h
        val cur = ui.selection
        val combine = ui.selectCombine
        val reach = (14 * dp / zoom).toInt().coerceIn(2, 200)
        jobs++
        ui.busyText = tr("正在选取…")
        Thread {
            val made = runCatching {
                val px = layerPixels(l.tiles, w, h)
                val t = Selection.thing(w, h, { a, b -> px[b * w + a] }, x.toInt(), y.toInt(), reach)
                if (cur == null || combine == "replace") t else cur.combine(t, combine)
            }
            main.post {
                jobs--
                ui.busyText = null
                val sel = made.getOrNull() ?: return@post
                ui.selection = if (sel.empty) null else sel
                if (sel.empty) ui.app.show(tr("这一层的这里没有画东西"))
                invalidate()
            }
        }.start()
    }

    private fun wand(x: Double, y: Double) {
        val ix = x.toInt(); val iy = y.toInt()
        if (ix !in 0 until doc.w || iy !in 0 until doc.h) return
        val layers = doc.layers
        val idx = ui.layerIndex
        val w = doc.w; val h = doc.h
        val all = ui.fillAll
        val tol = ui.wandTolerance
        val cur = ui.selection
        val combine = ui.selectCombine
        jobs++
        ui.busyText = tr("正在选取…")
        Thread {
            val ref = if (all) io.github.inkpad.core.paint.flatten(layers.filter { it.visible }, w, h, 0) else layerPixels(layers[idx].tiles, w, h)
            val made = Selection.wand(w, h, { px, py -> ref[py * w + px] }, ix, iy, tol)
            val next = if (cur == null || combine == "replace") made else cur.combine(made, combine)
            main.post {
                jobs--
                ui.busyText = null
                ui.selection = if (next.empty) null else next
                invalidate()
            }
        }.start()
    }

    /** The colour of the picture at (x, y), premultiplied. */
    private fun pickColor(x: Double, y: Double): Int? {
        val ix = x.toInt(); val iy = y.toInt()
        if (ix !in 0 until doc.w || iy !in 0 until doc.h) return null
        val t = compose(tileKey(ix / TILE, iy / TILE))
        return t[(iy % TILE) * TILE + ix % TILE]
    }

    // -- transform ----------------------------------------------------------------------------

    /** Lift the selection (or the whole layer) to move, scale, turn or distort it. */
    fun startTransform(): Boolean {
        if (lifted != null) return true
        if (!layerOk()) return false
        val idx = ui.layerIndex
        val l = doc.layers[idx]
        again = movedPiece(l)
        val lf = again?.piece ?: Lifted.of(l.tiles, doc.w, doc.h, ui.selection) ?: run { ui.app.show(tr("这一层没有可变换的内容")); return false }
        lifted = lf
        liftedLayer = idx
        val swz = IntArray(lf.px.size)
        for (i in lf.px.indices) { val c = lf.px[i]; swz[i] = (c and 0xFF00FF00.toInt()) or ((c shr 16) and 0xFF) or ((c and 0xFF) shl 16) }
        liftedBitmap = Bitmap.createBitmap(lf.bw, lf.bh, Bitmap.Config.ARGB_8888).also { it.copyPixelsFromBuffer(IntBuffer.wrap(swz)) }
        corners = again?.corners?.copyOf() ?: lf.corners()
        startCorners = corners!!.copyOf()
        override = Pair(idx, tilesOf(lf.rest, doc.w, doc.h, l.tiles))
        markAll()
        ui.transformActive = true
        invalidate()
        return true
    }

    fun flipLifted(horizontal: Boolean) {
        val cs = corners ?: return
        corners = if (horizontal) doubleArrayOf(cs[2], cs[3], cs[0], cs[1], cs[6], cs[7], cs[4], cs[5])
        else doubleArrayOf(cs[6], cs[7], cs[4], cs[5], cs[2], cs[3], cs[0], cs[1])
        invalidate()
    }

    fun rotateLifted(deg: Double) {
        val cs = corners ?: return
        val cx = (cs[0] + cs[2] + cs[4] + cs[6]) / 4; val cy = (cs[1] + cs[3] + cs[5] + cs[7]) / 4
        val r = Math.toRadians(deg); val co = Math.cos(r); val si = Math.sin(r)
        corners = DoubleArray(8) { i ->
            val x = cs[i - i % 2] - cx; val y = cs[i - i % 2 + 1] - cy
            if (i % 2 == 0) cx + x * co - y * si else cy + x * si + y * co
        }
        invalidate()
    }

    fun applyTransform(wait: Boolean = false) {
        val lf = lifted ?: return
        val cs = corners ?: return
        val idx = liftedLayer
        val l = doc.layers.getOrNull(idx)
        val before = startCorners ?: cs
        // The selection as it was when the piece was first lifted.
        val selBefore = ui.selection
        val selected = if (again != null) again!!.selected else selBefore
        val w = doc.w; val h = doc.h
        endTransform()
        if (l == null || (0 until 8).all { abs(before[it] - cs[it]) < 1e-3 }) return   // put back where it was
        val map = Homography.between(lf.corners(), cs)
        fun work() = Pair(tilesOf(lf.place(map, w, h), w, h, l.tiles), selected?.mapped(map)?.takeIf { !it.empty })
        fun done(tiles: Map<Long, Tile>, sel: Selection?) {
            val now = doc.layers.indexOfFirst { it.lid == l.lid }
            if (now < 0) return
            if (ui.selection === selBefore) ui.selection = sel   // the selection moves with what it selected
            moves.addLast(Moved(l.lid, lf, cs.copyOf(), selected, l.tiles, tiles, selBefore, sel))
            while (moves.size > 6) moves.removeFirst()
            doc.setLayers(doc.layers.mapIndexed { i, it -> if (i == now) it.with(tiles = tiles) else it })
            captureFrame()
        }
        if (wait) work().let { done(it.first, it.second) } else {
            jobs++
            ui.busyText = tr("正在变换…")
            Thread {
                val r = runCatching { work() }
                main.post {
                    jobs--
                    ui.busyText = null
                    r.onSuccess { done(it.first, it.second) }
                    r.onFailure { ui.app.show(tr("变换失败") + ": " + (it.message ?: it.toString())) }
                }
            }.start()
        }
    }

    fun cancelTransform() = endTransform()

    private fun endTransform() {
        lifted = null
        liftedBitmap?.recycle()
        liftedBitmap = null
        corners = null
        startCorners = null
        again = null
        override = null
        liftedLayer = -1
        ui.transformActive = false
        markAll()
        invalidate()
    }

    private fun grabTransform(x: Double, y: Double) {
        if (lifted == null && !startTransform()) return
        val cs = corners ?: return
        val v = toView(x, y)
        val reach = 26 * dp
        grab = -1
        if (ui.transformMode == "free") {
            val t = turnHandle()
            if (hypot(v[0] - t[0], v[1] - t[1]) < reach) grab = 5
        }
        if (grab < 0) for (k in 0 until 4) {
            val q = toView(cs[2 * k], cs[2 * k + 1])
            if (hypot(v[0] - q[0], v[1] - q[1]) < reach) { grab = k; break }
        }
        if (grab < 0) grab = 4   // anywhere else moves it
        grabFrom = doubleArrayOf(x, y)
        cornersFrom = cs.copyOf()
    }

    private fun dragTransform(x: Double, y: Double) {
        val from = grabFrom ?: return
        val cs0 = cornersFrom ?: return
        val dx = x - from[0]; val dy = y - from[1]
        val cx = (cs0[0] + cs0[2] + cs0[4] + cs0[6]) / 4; val cy = (cs0[1] + cs0[3] + cs0[5] + cs0[7]) / 4
        corners = when {
            grab == 4 -> DoubleArray(8) { if (it % 2 == 0) cs0[it] + dx else cs0[it] + dy }
            grab == 5 -> {
                val a0 = atan2(from[1] - cy, from[0] - cx); val a1 = atan2(y - cy, x - cx)
                var d = Math.toDegrees(a1 - a0)
                // Snap to whole quarter turns near them.
                val q = (d / 90).roundToInt() * 90.0
                if (abs(d - q) < 3) d = q
                val r = Math.toRadians(d); val co = Math.cos(r); val si = Math.sin(r)
                DoubleArray(8) { i ->
                    val px = cs0[i - i % 2] - cx; val py = cs0[i - i % 2 + 1] - cy
                    if (i % 2 == 0) cx + px * co - py * si else cy + px * si + py * co
                }
            }
            grab in 0..3 && ui.transformMode == "distort" -> cs0.copyOf().also { it[2 * grab] += dx; it[2 * grab + 1] += dy }
            grab in 0..3 -> {
                // Scaled about the opposite corner, keeping its shape.
                val o = (grab + 2) % 4
                val ox = cs0[2 * o]; val oy = cs0[2 * o + 1]
                val d0 = hypot(cs0[2 * grab] - ox, cs0[2 * grab + 1] - oy)
                val d1 = hypot(cs0[2 * grab] + dx - ox, cs0[2 * grab + 1] + dy - oy)
                val k = if (d0 < 1e-6) 1.0 else d1 / d0
                DoubleArray(8) { i -> if (i % 2 == 0) ox + (cs0[i] - ox) * k else oy + (cs0[i] - oy) * k }
            }
            else -> cs0
        }
        invalidate()
    }

    // -- the symmetry's and the ruler's handles ------------------------------------------------

    private fun grabGuide(vx: Double, vy: Double): Boolean {
        val reach = 28 * dp
        guideGrab = -1
        if (ui.editingGuide == "symmetry") {
            val t = symmetryTurnHandle()
            if (hypot(vx - t[0], vy - t[1]) < reach) guideGrab = 1
            else {
                val c = toView(ui.symmetry.cx, ui.symmetry.cy)
                if (hypot(vx - c[0], vy - c[1]) < reach) guideGrab = 0
            }
        } else if (ui.editingGuide == "ruler") {
            val r = ui.ruler ?: return false
            for ((k, p) in r.pts.withIndex()) {
                val v = toView(p[0], p[1])
                if (hypot(vx - v[0], vy - v[1]) < reach) { guideGrab = k; break }
            }
        }
        return guideGrab >= 0
    }

    private fun moveGuide(vx: Double, vy: Double) {
        val c = toCanvas(vx, vy)
        if (ui.editingGuide == "symmetry") {
            val s = ui.symmetry
            ui.symmetry = if (guideGrab == 0) s.copy(cx = c[0].coerceIn(0.0, doc.w.toDouble()), cy = c[1].coerceIn(0.0, doc.h.toDouble()))
            else {
                var a = Math.toDegrees(atan2(c[1] - s.cy, c[0] - s.cx)) + 90
                val q = (a / 45).roundToInt() * 45.0
                if (abs(a - q) < 4) a = q
                s.copy(angle = a)
            }
        } else {
            val r = ui.ruler ?: return
            ui.ruler = r.copy(pts = r.pts.mapIndexed { i, p -> if (i == guideGrab) c else p })
        }
        invalidate()
    }

    // -- fingers ------------------------------------------------------------------------------

    private fun fingerEvent(e: MotionEvent) {
        val now = SystemClock.uptimeMillis()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                // A hand resting while the pen writes is no gesture.
                if (penActive || now - penUsed < 250) return
                val i = e.actionIndex
                if (e.getSize(i) > 0.6f) return
                if (fingers.isEmpty()) {
                    tapMax = 0; tapStart = now; tapTravel = 0.0
                    tapFrom = doubleArrayOf(e.getX(i).toDouble(), e.getY(i).toDouble())
                    if (ui.editingGuide != null && grabGuide(e.getX(i).toDouble(), e.getY(i).toDouble())) {
                        fingers[e.getPointerId(i)] = doubleArrayOf(e.getX(i).toDouble(), e.getY(i).toDouble())
                        return
                    }
                    // A finger held still picks the colour under it.
                    main.postDelayed(pickCheck, 450)
                } else {
                    main.removeCallbacks(pickCheck)
                }
                fingers[e.getPointerId(i)] = doubleArrayOf(e.getX(i).toDouble(), e.getY(i).toDouble())
                tapMax = max(tapMax, fingers.size)
                startGesture()
            }
            MotionEvent.ACTION_MOVE -> {
                for (k in 0 until e.pointerCount) {
                    val id = e.getPointerId(k)
                    val f = fingers[id] ?: continue
                    val nx = e.getX(k).toDouble(); val ny = e.getY(k).toDouble()
                    tapTravel = max(tapTravel, hypot(nx - (tapFrom?.get(0) ?: nx), ny - (tapFrom?.get(1) ?: ny)))
                    f[0] = nx; f[1] = ny
                }
                if (guideGrab >= 0) {
                    fingers.values.firstOrNull()?.let { moveGuide(it[0], it[1]) }
                    return
                }
                if (picking) {
                    fingers.values.firstOrNull()?.let { pickAt = toCanvas(it[0], it[1]) }
                    invalidate()
                    return
                }
                if (tapTravel > 10 * dp) main.removeCallbacks(pickCheck)
                if (fingers.isNotEmpty() && (tapTravel > 6 * dp || fingers.size > 1)) gesture()
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val id = e.getPointerId(e.actionIndex)
                val was = fingers.remove(id)
                main.removeCallbacks(pickCheck)
                if (guideGrab >= 0 && fingers.isEmpty()) { guideGrab = -1; return }
                if (picking && fingers.isEmpty()) {
                    picking = false
                    pickAt?.let { p -> pickColor(p[0], p[1])?.let { c -> if ((c ushr 24) > 0) ui.setColor(straight(c), remember = true) } }
                    invalidate()
                    return
                }
                if (fingers.isEmpty()) {
                    // Taps of two, three, four fingers.
                    if (was != null && now - tapStart < 320 && tapTravel < 14 * dp) {
                        when (tapMax) {
                            2 -> if (lifted != null) cancelTransform() else if (doc.canUndo) { doc.undo(); ui.app.show(tr("撤销")) }
                            3 -> if (doc.canRedo) { doc.redo(); ui.app.show(tr("重做")) }
                            4 -> ui.fullscreen = !ui.fullscreen
                        }
                    }
                    snapAngle()
                } else startGesture()
            }
        }
    }

    private fun startPicking() {
        if (fingers.size != 1 || penActive) return
        picking = true
        val f = fingers.values.first()
        pickAt = toCanvas(f[0], f[1])
        invalidate()
    }

    private fun centre(): DoubleArray {
        val n = fingers.size.toDouble()
        return doubleArrayOf(fingers.values.sumOf { it[0] } / n, fingers.values.sumOf { it[1] } / n)
    }

    private fun startGesture() {
        if (fingers.isEmpty()) return
        val c = centre()
        gAnchor = toCanvas(c[0], c[1])
        gestureStart = Triple(zoom, angle, 0.0)
        gStartTx = tx; gStartTy = ty
        val pts = fingers.values.toList()
        if (pts.size >= 2) {
            gSpan = hypot(pts[1][0] - pts[0][0], pts[1][1] - pts[0][1])
            gTurn = Math.toDegrees(atan2(pts[1][1] - pts[0][1], pts[1][0] - pts[0][0]))
        }
    }

    private fun gesture() {
        val start = gestureStart ?: return
        val anchor = gAnchor ?: return
        val c = centre()
        val pts = fingers.values.toList()
        if (pts.size >= 2 && gSpan > 10) {
            val span = hypot(pts[1][0] - pts[0][0], pts[1][1] - pts[0][1])
            zoom = (start.first * span / gSpan).coerceIn(0.05, 32.0)
            if (ui.rotateView) {
                val turn = Math.toDegrees(atan2(pts[1][1] - pts[0][1], pts[1][0] - pts[0][0]))
                angle = start.second + (turn - gTurn)
            }
        }
        updateMatrix()
        // The canvas point that was between the fingers stays between them.
        val v = toView(anchor[0], anchor[1])
        tx += c[0] - v[0]; ty += c[1] - v[1]
        updateMatrix()
        invalidate()
    }

    /** A turn of the canvas near a right angle is made one. */
    private fun snapAngle() {
        val q = (angle / 90).roundToInt() * 90.0
        if (abs(angle - q) < 5 && angle != q) {
            val c = toCanvas(width / 2.0, height / 2.0)
            angle = q
            updateMatrix()
            val v = toView(c[0], c[1])
            tx += width / 2.0 - v[0]; ty += height / 2.0 - v[1]
            updateMatrix()
            invalidate()
        }
    }

    // -- previews and the recording -----------------------------------------------------------

    /** Show [tiles] for layer [index] in place of its own (a filter being tried); null shows the layer again. */
    fun preview(index: Int, tiles: Map<Long, Tile>?) {
        override = if (tiles == null) null else Pair(index, tiles)
        markAll()
        invalidate()
    }

    /** One frame of the recording: the picture as shown, small, as JPEG (written off the main thread). */
    fun captureFrame() {
        if (!ui.record) return
        val side = 720.0
        val k = min(1.0, side / max(doc.w, doc.h))
        val bw = max(1, (doc.w * k).toInt()); val bh = max(1, (doc.h * k).toInt())
        main.post {
            // The tiles shown are up to date once the stroke's tiles have been drawn.
            refresh(200)
            val frame = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            val c = Canvas(frame)
            c.drawColor(Color.WHITE)
            c.scale(k.toFloat(), k.toFloat())
            val p = Paint().apply { isFilterBitmap = true }
            for ((key, b) in bitmaps) c.drawBitmap(b, (tileX(key) * TILE).toFloat(), (tileY(key) * TILE).toFloat(), p)
            val d = doc
            Thread {
                val out = java.io.ByteArrayOutputStream()
                frame.compress(Bitmap.CompressFormat.JPEG, 82, out)
                frame.recycle()
                main.post { if (d === doc) { d.addFrame(out.toByteArray()) } }
            }.start()
        }
    }
}
