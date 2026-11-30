package io.github.inkpad.core.paint

import io.github.inkpad.core.Changed
import io.github.inkpad.core.Clock
import io.github.inkpad.core.Ids
import io.github.inkpad.core.ImageData
import io.github.inkpad.core.Json
import io.github.inkpad.core.JsonOut
import io.github.inkpad.core.OpenFile
import io.github.inkpad.core.Source
import io.github.inkpad.core.ZipReader
import io.github.inkpad.core.ZipWriter
import io.github.inkpad.core.arr
import io.github.inkpad.core.fileLock
import io.github.inkpad.core.fileSign
import io.github.inkpad.core.num
import io.github.inkpad.core.obj
import io.github.inkpad.core.point
import io.github.inkpad.core.tr
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.IdentityHashMap
import kotlin.concurrent.withLock

// A painting: one canvas of pixels in layers, apart from the notebooks and whiteboards (it shares
// their file container, library and sync, and nothing of their model). See docs/PAINT.md.
//
// The file is a zip, as a notebook is, so the library, the trash and the sync handle it alike:
//   document.json   {"format": "inkpaint", "version": 1, "id", "w", "h", "bg", "paper",
//                    "transparent", "mt", "layers": [...], "refs": [...], "gone": [...]}
//   img/N.png       the tiles of the layers and the reference pictures
//   timelapse/N.jpg the recording of the painting, one frame a stroke
//   cover.png, id   as in a notebook
// A notebook reader finds no "inkpad" format there and refuses the file, so an app that does not
// know paintings can never open one and write it back without its layers.

const val PAINT_FORMAT = "inkpaint"
const val PAINT_VERSION = 1
/** Canvases are at most this many pixels on a side. */
const val PAINT_MAX_SIDE = 8192

/** A picture kept beside the canvas to paint from (not part of the painting). */
class RefImage(val data: ImageData, val id: String = Ids.short())

/** What one undo step puts back. */
class PaintState(
    val layers: List<Layer>,
    val w: Int,
    val h: Int,
    val bg: DoubleArray,
    val paper: String,
    val transparent: Boolean,
)

sealed class PaintEvent {
    /** Pixels of some tiles of a layer changed (null: maybe all of them). */
    class Tiles(val keys: Set<Long>?) : PaintEvent()
    /** The list of layers or their settings. */
    object Layers : PaintEvent()
    /** Size, paper, background. */
    object Canvas : PaintEvent()
    /** The undo or saved state may have changed. */
    object State : PaintEvent()
    object Refs : PaintEvent()
}

class PaintSnapshot(
    val json: String,
    val images: List<Source>,
    val frames: List<Source>,
    makeCover: () -> ByteArray,
    val rev: Int,
    val id: String,
) {
    val cover: ByteArray by lazy(makeCover)
}

class PaintDocument(w: Int = 2048, h: Int = 2048) {
    var id: String = Ids.hex()
    var w = w
        private set
    var h = h
        private set
    var bg: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0)
        private set
    var paper: String = "blank"
        private set
    var transparent = false
        private set
    var layers: List<Layer> = listOf(Layer(name = tr("图层") + " 1", z = 1.0))
        private set
    var refs: List<RefImage> = emptyList()
        private set
    var gone = HashSet<String>()
    /** The recording, one JPEG a stroke (the app makes them). */
    val frames = ArrayList<ImageData>()
    var mt = 0.0                         // when size, paper or background were last changed
    private var settingsSign: String? = null
    var file: File? = null
    var sign: String? = null
    var rev = 0
    var savedRev = 0
    val modified get() = rev != savedRev

    private val undoStack = ArrayList<PaintState>()
    private val redoStack = ArrayList<PaintState>()
    val canUndo get() = undoStack.isNotEmpty()
    val canRedo get() = redoStack.isNotEmpty()
    /** Pixels kept for undo, past which the oldest steps are let go. */
    var undoBudget = 384L * 1024 * 1024
    var undoLimit = 200

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(PaintEvent) -> Unit>()

    fun listen(fn: (PaintEvent) -> Unit): () -> Unit {
        listeners.add(fn)
        return { listeners.remove(fn) }
    }

    fun emit(e: PaintEvent) {
        for (fn in listeners) fn(e)
    }

    val paperPixel: Int get() = paperColor(bg, transparent)
    val texture: PaperTexture? get() = if (transparent) null else PaperTexture.of(paper)

    fun state() = PaintState(layers, w, h, bg, paper, transparent)

    // -- changes ------------------------------------------------------------------------------

    /** Put new layers in place, as one step of undo. [tiles]: which tiles changed, if only some did. */
    fun setLayers(next: List<Layer>, tiles: Set<Long>? = null) {
        val before = state()
        apply(PaintState(next, w, h, bg, paper, transparent))
        push(before)
        if (!sameSettings(before.layers, next)) emit(PaintEvent.Layers)
        emit(PaintEvent.Tiles(tiles))
        emit(PaintEvent.State)
    }

    /** Put new layers in place as part of the last step of undo (a slider still moving). */
    fun replaceLayers(next: List<Layer>) {
        val before = layers
        apply(PaintState(next, w, h, bg, paper, transparent))
        rev += 1
        if (!sameSettings(before, next)) emit(PaintEvent.Layers)
        emit(PaintEvent.Tiles(null))
        emit(PaintEvent.State)
    }

    /** Whether only pixels differ between two lists of layers. */
    private fun sameSettings(a: List<Layer>, b: List<Layer>) = a.size == b.size && a.indices.all {
        val x = a[it]; val y = b[it]
        x.lid == y.lid && x.name == y.name && x.opacity == y.opacity && x.blend == y.blend && x.visible == y.visible &&
            x.locked == y.locked && x.alphaLock == y.alphaLock && x.clip == y.clip
    }

    internal fun restore(layers: List<Layer>, w: Int, h: Int, bg: DoubleArray, paper: String, transparent: Boolean, refs: List<RefImage>) {
        this.layers = layers
        this.w = w; this.h = h; this.bg = bg; this.paper = paper; this.transparent = transparent
        this.refs = refs
        settingsSign = currentSettingsSign()
    }

    /** Change the canvas itself (size, paper, background), as one step of undo. */
    fun setCanvas(w: Int = this.w, h: Int = this.h, bg: DoubleArray = this.bg, paper: String = this.paper,
                  transparent: Boolean = this.transparent, layers: List<Layer> = this.layers) {
        val before = state()
        apply(PaintState(layers, w, h, bg.copyOf(), paper, transparent))
        push(before)
        emit(PaintEvent.Canvas)
        emit(PaintEvent.Layers)
        emit(PaintEvent.State)
    }

    fun addRef(data: ImageData) {
        refs = refs + RefImage(data)
        touch()
        emit(PaintEvent.Refs)
    }

    fun removeRef(r: RefImage) {
        refs = refs.filter { it !== r }
        gone.add(r.id)
        touch()
        emit(PaintEvent.Refs)
    }

    fun addFrame(jpeg: ByteArray) {
        frames.add(ImageData(bytesSource(jpeg)))
        rev += 1   // kept with the next save, without a step of undo
        // A long painting keeps every other frame: the recording stays short enough to keep.
        if (frames.size > 3000) {
            val kept = frames.filterIndexed { i, _ -> i % 2 == 0 }
            frames.clear()
            frames.addAll(kept)
        }
    }

    /** A change that is not undone (references, the recording). */
    fun touch() {
        rev += 1
        emit(PaintEvent.State)
    }

    private fun apply(s: PaintState) {
        val was = layers
        layers = s.layers
        w = s.w; h = s.h; bg = s.bg; paper = s.paper; transparent = s.transparent
        // Versions of layers that are no longer here leave tombstones, so that a sync can tell.
        val now = layers.map { it.id }.toHashSet()
        for (l in was) if (l.id !in now) gone.add(l.id)
        for (l in layers) gone.remove(l.id)
    }

    private fun push(before: PaintState) {
        undoStack.add(before)
        redoStack.clear()
        trimUndo()
        rev += 1
    }

    /** Let go of the oldest steps of undo past the limit, or past the memory they may hold. */
    private fun trimUndo() {
        while (undoStack.size > undoLimit) undoStack.removeAt(0)
        var weight = 0L
        val counted = java.util.Collections.newSetFromMap(IdentityHashMap<Tile, Boolean>())
        for (l in layers) counted.addAll(l.tiles.values)
        var keep = 0
        for (i in undoStack.indices.reversed()) {
            for (l in undoStack[i].layers) for (t in l.tiles.values) if (counted.add(t)) weight += t.weight
            if (weight > undoBudget && keep > 0) break
            keep++
        }
        if (keep < undoStack.size) undoStack.subList(0, undoStack.size - keep).clear()
    }

    fun undo() {
        val s = undoStack.removeLastOrNull() ?: return
        redoStack.add(state())
        apply(s)
        rev += 1
        emit(PaintEvent.Canvas)
        emit(PaintEvent.Layers)
        emit(PaintEvent.Tiles(null))
        emit(PaintEvent.State)
    }

    fun redo() {
        val s = redoStack.removeLastOrNull() ?: return
        undoStack.add(state())
        apply(s)
        rev += 1
        emit(PaintEvent.Canvas)
        emit(PaintEvent.Layers)
        emit(PaintEvent.Tiles(null))
        emit(PaintEvent.State)
    }

    fun clearHistory() {
        undoStack.clear()
        redoStack.clear()
    }

    /** A z between two layers' (or past the end), for a layer put there. */
    fun zBetween(below: Layer?, above: Layer?): Double = when {
        below == null && above == null -> 1.0
        below == null -> above!!.z - 1.0
        above == null -> below.z + 1.0
        else -> (below.z + above.z) / 2
    }

    // -- file ---------------------------------------------------------------------------------

    private fun currentSettingsSign() = JsonOut.write(listOf(w, h, bg.toList(), paper, transparent))

    fun stamp() {
        val s = currentSettingsSign()
        if (s != settingsSign) {
            if (settingsSign != null) mt = Clock.now()
            settingsSign = s
        }
    }

    fun snapshot(): PaintSnapshot {
        stamp()
        val images = ArrayList<ImageData>()
        val index = IdentityHashMap<ImageData, Int>()
        fun ref(d: ImageData) = index.getOrPut(d) { images.add(d); images.size - 1 }
        val ls = layers.map { l ->
            val tiles = l.tiles.entries.sortedBy { it.key }.map { (k, t) -> listOf(tileX(k), tileY(k), ref(t.png)) }
            linkedMapOf<String, Any?>("id" to l.id, "lid" to l.lid, "name" to l.name, "z" to l.z, "opacity" to l.opacity,
                "blend" to l.blend.key, "visible" to l.visible, "locked" to l.locked, "alpha_lock" to l.alphaLock,
                "clip" to l.clip, "tiles" to tiles)
        }
        val rs = refs.map { linkedMapOf<String, Any?>("id" to it.id, "img" to ref(it.data)) }
        val meta = linkedMapOf<String, Any?>("format" to PAINT_FORMAT, "version" to PAINT_VERSION, "id" to id, "w" to w, "h" to h,
            "bg" to bg.toList(), "paper" to paper, "transparent" to transparent, "layers" to ls, "refs" to rs,
            "gone" to gone.sorted().takeLast(20000))
        if (mt != 0.0) meta["mt"] = mt
        val frozen = layers
        val fw = w; val fh = h
        val paperPx = paperPixel.takeIf { it != 0 } ?: argb(255, 255, 255)
        val tex = texture
        val cover = {
            val (px, cw, ch) = thumbnail(frozen, fw, fh, paperPx, 400, tex)
            Png.encode(px, cw, ch)
        }
        return PaintSnapshot(JsonOut.write(meta), images.map { it.source }, frames.map { it.source }, cover, rev, id)
    }

    fun stale(): Boolean {
        val f = file ?: return false
        val s = sign ?: return false
        val now = fileSign(f)
        return now != null && now != s
    }

    /** Write to its file (or to [to], which then becomes its file), folding in a sync's version first. */
    fun save(to: File? = null) {
        val target = to ?: file ?: error("no file to save to")
        val snap: PaintSnapshot
        fileLock.withLock {
            if (target == file && stale()) runCatching { absorb() }
            snap = snapshot()
            sign = writeSnapshot(target, snap)
        }
        file = target
        savedRev = snap.rev
        emit(PaintEvent.State)
    }

    /** Take in what something else wrote to the file, keeping what was done here since. */
    fun absorb() {
        val f = file ?: return
        val other = fileLock.withLock { load(f).also { sign = it.sign } }
        if (merge(this, other) > 0) {
            emit(PaintEvent.Canvas)
            emit(PaintEvent.Layers)
            emit(PaintEvent.Tiles(null))
            emit(PaintEvent.Refs)
        }
        emit(PaintEvent.State)
    }

    companion object {
        /** Whether a zip holds a painting. */
        fun isPaint(z: ZipReader): Boolean = runCatching {
            z.has("document.json") && Json.parse(z.text("document.json")).obj()["format"] == PAINT_FORMAT
        }.getOrDefault(false)

        fun isPaint(file: File): Boolean = runCatching { OpenFile(file).use { isPaint(ZipReader.open(it)) } }.getOrDefault(false)

        fun writeSnapshot(file: File, snap: PaintSnapshot, expect: String? = null): String = fileLock.withLock {
            if (expect != null && fileSign(file) != expect) throw Changed(file.path)
            file.parentFile?.mkdirs()
            val tmp = File(file.path + ".tmp")
            tmp.outputStream().buffered(1 shl 16).use { out ->
                val z = ZipWriter(out)
                z.add("document.json", snap.json)
                z.add("id", snap.id, compress = false)
                z.add("cover.png", snap.cover, compress = false)
                snap.images.forEachIndexed { i, s -> z.addStored("img/$i.png", s) }
                snap.frames.forEachIndexed { i, s -> z.addStored("timelapse/%05d.jpg".format(i), s) }
                z.finish()
            }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            fileSign(file)!!
        }

        fun load(file: File): PaintDocument {
            val sign = fileSign(file)
            return load(OpenFile(file)).also {
                it.file = file
                it.sign = sign
            }
        }

        fun load(source: Source): PaintDocument {
            val z = ZipReader.open(source)
            val meta = Json.parse(z.text("document.json")).obj()
            if (meta["format"] != PAINT_FORMAT) throw IllegalArgumentException(tr("不是 Inkpad 绘画"))
            if ((meta["version"]?.num() ?: 1.0) > PAINT_VERSION) throw IllegalArgumentException(tr("这幅画是用更新的版本画的，请先更新 Inkpad"))
            val images = ArrayList<ImageData>()
            while (z.has("img/${images.size}.png")) images.add(ImageData(z.sourceOf("img/${images.size}.png")))
            val tiles = HashMap<Int, Tile>()   // one tile used twice is read once
            val doc = PaintDocument(meta["w"].num().toInt(), meta["h"].num().toInt())
            doc.id = meta["id"] as String? ?: doc.id
            doc.bg = meta["bg"]?.point() ?: doubleArrayOf(1.0, 1.0, 1.0)
            doc.paper = meta["paper"] as String? ?: "blank"
            doc.transparent = meta["transparent"] == true
            doc.mt = meta["mt"]?.num() ?: 0.0
            doc.layers = meta["layers"].arr().map { it.obj() }.map { d ->
                val map = HashMap<Long, Tile>()
                for (t in (d["tiles"] ?: emptyList<Any?>()).arr()) {
                    val a = t.arr()
                    val n = a[2].num().toInt()
                    if (n in images.indices) map[tileKey(a[0].num().toInt(), a[1].num().toInt())] = tiles.getOrPut(n) { Tile.fromPng(images[n]) }
                }
                Layer(d["lid"] as String? ?: Ids.short(), d["name"] as String? ?: "", d["opacity"]?.num() ?: 1.0, Blend.of(d["blend"] as String?),
                    d["visible"] != false, d["locked"] == true, d["alpha_lock"] == true, d["clip"] == true, d["z"]?.num() ?: 0.0, map,
                    d["id"] as String? ?: Ids.short())
            }.sortedWith(compareBy({ it.z }, { it.lid }))
            doc.refs = (meta["refs"] ?: emptyList<Any?>()).arr().map { it.obj() }.mapNotNull { d ->
                val n = d["img"].num().toInt()
                if (n in images.indices) RefImage(images[n], d["id"] as String? ?: Ids.short()) else null
            }
            doc.gone = HashSet((meta["gone"] ?: emptyList<Any?>()).arr().map { it as String })
            var i = 0
            while (z.has("timelapse/%05d.jpg".format(i))) {
                doc.frames.add(ImageData(z.sourceOf("timelapse/%05d.jpg".format(i))))
                i++
            }
            doc.settingsSign = doc.currentSettingsSign()
            return doc
        }

        /** A new painting of [w] × [h] pixels. */
        fun create(w: Int, h: Int, bg: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0), paper: String = "blank", transparent: Boolean = false) =
            PaintDocument(w.coerceIn(16, PAINT_MAX_SIDE), h.coerceIn(16, PAINT_MAX_SIDE)).also {
                it.bg = bg.copyOf()
                it.paper = paper
                it.transparent = transparent
                it.settingsSign = it.currentSettingsSign()
                it.rev = 1
            }
    }
}

/**
 * Fold another version of the same painting into mine. Each version of a layer is kept unless one
 * side has let go of it: a layer painted on one side only comes out as painted there, and one
 * painted on both sides is kept twice (two layers, nothing lost). The canvas settings are those of
 * the side that changed them last. Returns how many things changed in mine.
 */
fun merge(mine: PaintDocument, theirs: PaintDocument): Int {
    mine.stamp()
    theirs.stamp()
    val gone = HashSet(mine.gone).apply { addAll(theirs.gone) }
    var changed = 0
    val have = mine.layers.map { it.id }.toHashSet()
    val fresh = theirs.layers.filter { it.id !in have && it.id !in gone }
    val kept = mine.layers.filter { it.id !in gone }
    changed += fresh.size + (mine.layers.size - kept.size)
    var w = mine.w; var h = mine.h; var bg = mine.bg; var paper = mine.paper; var transparent = mine.transparent
    if (theirs.mt > mine.mt) {
        w = theirs.w; h = theirs.h; bg = theirs.bg; paper = theirs.paper; transparent = theirs.transparent
        mine.mt = theirs.mt
        changed++
    }
    val layers = (kept + fresh).sortedWith(compareBy({ it.z }, { it.lid })).ifEmpty { listOf(Layer(name = tr("图层") + " 1", z = 1.0)) }
    val refIds = mine.refs.map { it.id }.toHashSet()
    val refs = (mine.refs + theirs.refs.filter { it.id !in refIds }).filter { it.id !in gone }
    if (refs.size != mine.refs.size) changed++
    if (mine.frames.isEmpty() && theirs.frames.isNotEmpty()) mine.frames.addAll(theirs.frames)
    if (changed > 0 || gone != mine.gone) {
        mine.restore(layers, w, h, bg, paper, transparent, refs)
        mine.gone = gone
        mine.clearHistory()
        mine.rev += 1
    }
    return changed
}
