package io.github.inkpad.core.paint

import io.github.inkpad.core.ByteSource
import io.github.inkpad.core.Ids
import io.github.inkpad.core.ImageData
import io.github.inkpad.core.Source

// Pixels of a painting: layers made of 256 × 256 tiles of premultiplied ARGB. A tile, once it is
// part of a layer, never changes: painting makes new tiles for the parts it touches and a new
// version of the layer, sharing every other tile with the old one. So undo keeps only what a
// stroke changed, a layer can be drawn or written on another thread while painting goes on, and
// a tile written to the file once is not encoded again.

const val TILE = 256
const val TILE_PX = TILE * TILE

fun tileKey(tx: Int, ty: Int): Long = (tx.toLong() shl 32) or (ty.toLong() and 0xffffffffL)
fun tileX(key: Long): Int = (key shr 32).toInt()
fun tileY(key: Long): Int = key.toInt()

/** A tile's pixels, read from its PNG the first time they are wanted. */
class Tile private constructor(private var pixels: IntArray?, png: ImageData?) {
    @Volatile private var encoded: ImageData? = png

    constructor(px: IntArray) : this(px, null)

    val px: IntArray
        get() = pixels ?: synchronized(this) {
            pixels ?: Png.decode(encoded!!.source.bytes()).let { d ->
                if (d.w == TILE && d.h == TILE) d.px else IntArray(TILE_PX).also { out ->
                    for (y in 0 until minOf(TILE, d.h)) System.arraycopy(d.px, y * d.w, out, y * TILE, minOf(TILE, d.w))
                }
            }.also { pixels = it }
        }

    /** The tile as PNG; made when first asked for (by the thread that writes the file). */
    val png: ImageData
        get() = encoded ?: synchronized(this) { encoded ?: ImageData(LazyPng(this)).also { encoded = it } }

    /** Bytes this tile holds in memory. */
    val weight: Long get() = if (pixels != null) TILE_PX * 4L else 0L

    companion object {
        fun fromPng(data: ImageData) = Tile(null, data)
    }
}

/** A tile's PNG, encoded the first time its bytes or size are asked for. */
private class LazyPng(private val tile: Tile) : Source {
    @Volatile private var bytes: ByteArray? = null
    private fun get(): ByteArray = bytes ?: synchronized(this) { bytes ?: Png.encode(tile.px, TILE, TILE).also { bytes = it } }
    override val size: Long get() = get().size.toLong()
    override fun read(offset: Long, len: Int): ByteArray {
        val b = get()
        val from = offset.toInt().coerceIn(0, b.size)
        return b.copyOfRange(from, minOf(b.size, from + len))
    }
}

/** How a layer is put on what is under it. The names are those of the file; [psd] is Photoshop's key. */
enum class Blend(val key: String, val psd: String, val label: String) {
    NORMAL("normal", "norm", "正常"),
    MULTIPLY("multiply", "mul ", "正片叠底"),
    SCREEN("screen", "scrn", "滤色"),
    OVERLAY("overlay", "over", "叠加"),
    DARKEN("darken", "dark", "变暗"),
    LIGHTEN("lighten", "lite", "变亮"),
    DODGE("dodge", "div ", "颜色减淡"),
    BURN("burn", "idiv", "颜色加深"),
    ADD("add", "lddg", "线性减淡（添加）"),
    SOFT("soft", "sLit", "柔光"),
    HARD("hard", "hLit", "强光"),
    DIFFERENCE("difference", "diff", "差值");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: NORMAL
    }
}

/** One layer, as it is at one moment. Changing anything makes a new version ([with]) with an id of
 *  its own; [lid] stays the same for the life of the layer. */
class Layer(
    val lid: String = Ids.short(),
    val name: String,
    val opacity: Double = 1.0,
    val blend: Blend = Blend.NORMAL,
    val visible: Boolean = true,
    val locked: Boolean = false,
    val alphaLock: Boolean = false,
    val clip: Boolean = false,
    val z: Double = 0.0,
    val tiles: Map<Long, Tile> = emptyMap(),
    val id: String = Ids.short(),
) {
    fun with(
        name: String = this.name, opacity: Double = this.opacity, blend: Blend = this.blend, visible: Boolean = this.visible,
        locked: Boolean = this.locked, alphaLock: Boolean = this.alphaLock, clip: Boolean = this.clip, z: Double = this.z,
        tiles: Map<Long, Tile> = this.tiles,
    ) = Layer(lid, name, opacity, blend, visible, locked, alphaLock, clip, z, tiles)

    /** A new layer with the same pixels and settings (a duplicate is a layer of its own). */
    fun copy(name: String, z: Double) = Layer(Ids.short(), name, opacity, blend, visible, false, alphaLock, clip, z, tiles)

    fun pixel(x: Int, y: Int): Int {
        if (x < 0 || y < 0) return 0
        val t = tiles[tileKey(x / TILE, y / TILE)] ?: return 0
        return t.px[(y % TILE) * TILE + x % TILE]
    }
}

/** A layer being painted on: tiles are copied when first written, the rest shared. */
class Surface(val w: Int, val h: Int, base: Map<Long, Tile>) {
    private val tiles = HashMap(base)
    private val own = HashMap<Long, IntArray>()
    /** Tiles written since [takeDirty] was last called (for redrawing them). */
    private val dirty = HashSet<Long>()
    val tilesX get() = (w + TILE - 1) / TILE
    val tilesY get() = (h + TILE - 1) / TILE

    /** Pixels of a tile for reading; null where the layer is empty. */
    fun read(key: Long): IntArray? = own[key] ?: tiles[key]?.px

    /** Pixels of a tile for writing (made if it was empty). */
    fun write(key: Long): IntArray {
        dirty.add(key)
        return own.getOrPut(key) { tiles[key]?.px?.copyOf() ?: IntArray(TILE_PX) }
    }

    fun get(x: Int, y: Int): Int {
        if (x < 0 || y < 0 || x >= w || y >= h) return 0
        val t = read(tileKey(x / TILE, y / TILE)) ?: return 0
        return t[(y % TILE) * TILE + x % TILE]
    }

    fun set(x: Int, y: Int, c: Int) {
        if (x < 0 || y < 0 || x >= w || y >= h) return
        write(tileKey(x / TILE, y / TILE))[(y % TILE) * TILE + x % TILE] = c
    }

    val changed: Boolean get() = own.isNotEmpty()
    fun touched(): Set<Long> = own.keys

    fun takeDirty(): Set<Long> = HashSet(dirty).also { dirty.clear() }

    /** Put a tile back as it was in [base] (a stroke undone while being drawn). */
    fun reset(base: Map<Long, Tile>) {
        dirty.addAll(own.keys)
        own.clear()
        tiles.clear()
        tiles.putAll(base)
    }

    /** The tiles as they are now: those written become new tiles; empty ones are left out. */
    fun commit(): Map<Long, Tile> {
        val out = HashMap(tiles)
        for ((k, px) in own) {
            if (px.all { it == 0 }) out.remove(k) else out[k] = Tile(px.copyOf())
        }
        return out
    }
}

// -- compositing ------------------------------------------------------------------------------

/** The paper under every layer, premultiplied; 0 for a transparent canvas. */
fun paperColor(bg: DoubleArray, transparent: Boolean): Int {
    if (transparent) return 0
    fun c(v: Double) = (v.coerceIn(0.0, 1.0) * 255 + 0.5).toInt()
    return (255 shl 24) or (c(bg[0]) shl 16) or (c(bg[1]) shl 8) or c(bg[2])
}

/** Put [src] (premultiplied ARGB, the layer's opacity [op] in 0..256 already to be applied) over [dst]. */
fun blendPixel(dst: Int, src0: Int, op: Int, mode: Blend): Int {
    var src = src0
    if (op < 256) src = scale(src, op)
    val sa = src ushr 24
    if (sa == 0) return dst
    val da = dst ushr 24
    if (mode == Blend.NORMAL || da == 0) {
        if (sa == 255) return src
        val k = 255 - sa
        return (((sa + mul(da, k)) shl 24) or ((((src shr 16) and 255) + mul((dst shr 16) and 255, k)) shl 16) or
            ((((src shr 8) and 255) + mul((dst shr 8) and 255, k)) shl 8) or ((src and 255) + mul(dst and 255, k)))
    }
    // The W3C formula: Cs(1 - ab) + Cb(1 - as) + as·ab·B(Cb/ab, Cs/as), all premultiplied.
    val ao = sa + da - mul(sa, da)
    var out = ao shl 24
    for (shift in intArrayOf(16, 8, 0)) {
        val cs = (src shr shift) and 255
        val cb = (dst shr shift) and 255
        val b = mix(mode, unpremul(cb, da), unpremul(cs, sa))
        val v = mul(cs, 255 - da) + mul(cb, 255 - sa) + mul(mul(sa, da), b)
        out = out or (v.coerceIn(0, 255) shl shift)
    }
    return out
}

/** The blend function on straight channels 0..255. */
private fun mix(mode: Blend, b: Int, s: Int): Int = when (mode) {
    Blend.NORMAL -> s
    Blend.MULTIPLY -> mul(b, s)
    Blend.SCREEN -> b + s - mul(b, s)
    Blend.OVERLAY -> if (b < 128) mul(2 * b, s) else 255 - mul(2 * (255 - b), 255 - s)
    Blend.DARKEN -> minOf(b, s)
    Blend.LIGHTEN -> maxOf(b, s)
    Blend.DODGE -> if (b == 0) 0 else if (s >= 255) 255 else minOf(255, b * 255 / (255 - s))
    Blend.BURN -> if (b >= 255) 255 else if (s <= 0) 0 else 255 - minOf(255, (255 - b) * 255 / s)
    Blend.ADD -> minOf(255, b + s)
    Blend.HARD -> if (s < 128) mul(2 * s, b) else 255 - mul(2 * (255 - s), 255 - b)
    Blend.SOFT -> {
        val cb = b / 255.0; val cs = s / 255.0
        val d = if (cb <= 0.25) ((16 * cb - 12) * cb + 4) * cb else Math.sqrt(cb)
        val r = if (cs <= 0.5) cb - (1 - 2 * cs) * cb * (1 - cb) else cb + (2 * cs - 1) * (d - cb)
        (r * 255 + 0.5).toInt()
    }
    Blend.DIFFERENCE -> kotlin.math.abs(b - s)
}

/** a × b / 255, rounded. */
fun mul(a: Int, b: Int): Int {
    val t = a * b + 128
    return (t + (t shr 8)) shr 8
}

/** A premultiplied pixel scaled by k/256. */
fun scale(c: Int, k: Int): Int {
    if (k >= 256) return c
    if (k <= 0) return 0
    return ((((c ushr 24) * k) shr 8) shl 24) or (((((c shr 16) and 255) * k) shr 8) shl 16) or
        (((((c shr 8) and 255) * k) shr 8) shl 8) or (((c and 255) * k) shr 8)
}

/** A pixel's alpha scaled by m/255 (all channels, as it is premultiplied). */
fun withAlpha(c: Int, m: Int): Int = if (m >= 255) c else if (m <= 0) 0 else scale(c, m + (m shr 7))

/**
 * Composite one tile of the layers (bottom first) onto [out], which holds what is under them.
 * [live] gives the pixels of a layer being painted on in place of its own tiles (by layer
 * index). Hidden layers are skipped; a clipping layer shows only where the layer it clips to
 * (the nearest one under it that does not clip) has paint.
 */
fun compositeTile(layers: List<Layer>, key: Long, out: IntArray, from: Int = 0, to: Int = layers.size,
                  live: Map<Int, IntArray?> = emptyMap(), base: IntArray? = null) {
    // The layer a clipping run clips to may lie below [from]: find it, to read its alpha.
    var clipBase: IntArray? = base
    var clipBaseShown = true
    if (from > 0 && from < layers.size && layers[from].clip) {
        var b = from - 1
        while (b > 0 && layers[b].clip) b--
        clipBase = if (live.containsKey(b)) live[b] else layers[b].tiles[key]?.px
        clipBaseShown = layers[b].visible
    }
    for (i in from until to) {
        val layer = layers[i]
        val px = if (live.containsKey(i)) live[i] else layer.tiles[key]?.px
        if (!layer.clip) {
            clipBase = px
            clipBaseShown = layer.visible
        }
        if (!layer.visible || px == null) continue
        if (layer.clip && (!clipBaseShown || clipBase == null)) continue
        val op = (layer.opacity.coerceIn(0.0, 1.0) * 256 + 0.5).toInt()
        if (op <= 0) continue
        val mask = if (layer.clip) clipBase else null
        val mode = layer.blend
        for (p in 0 until TILE_PX) {
            var s = px[p]
            if (s == 0) continue
            if (mask != null) {
                s = withAlpha(s, mask[p] ushr 24)
                if (s == 0) continue
            }
            out[p] = blendPixel(out[p], s, op, mode)
        }
    }
}

/** The whole picture as premultiplied ARGB, [w] × [h], with its paper (0 alpha if transparent). */
fun flatten(layers: List<Layer>, w: Int, h: Int, paper: Int, texture: PaperTexture? = null): IntArray {
    val out = IntArray(w * h)
    val tile = IntArray(TILE_PX)
    for (ty in 0 until (h + TILE - 1) / TILE) for (tx in 0 until (w + TILE - 1) / TILE) {
        val key = tileKey(tx, ty)
        fillPaper(tile, tx, ty, paper, texture)
        compositeTile(layers, key, tile)
        for (y in 0 until TILE) {
            val py = ty * TILE + y
            if (py >= h) break
            val n = minOf(TILE, w - tx * TILE)
            System.arraycopy(tile, y * TILE, out, py * w + tx * TILE, n)
        }
    }
    return out
}

/** A tile of plain paper, with its texture. */
fun fillPaper(tile: IntArray, tx: Int, ty: Int, paper: Int, texture: PaperTexture?) {
    if (texture == null || paper == 0) {
        java.util.Arrays.fill(tile, paper)
        return
    }
    for (y in 0 until TILE) for (x in 0 until TILE) tile[y * TILE + x] = texture.apply(paper, tx * TILE + x, ty * TILE + y)
}

/** A scaled-down copy of the picture, at most [side] pixels on its longer side (box filtered). */
fun thumbnail(layers: List<Layer>, w: Int, h: Int, paper: Int, side: Int, texture: PaperTexture? = null): Triple<IntArray, Int, Int> {
    val full = flatten(layers, w, h, paper, texture)
    return shrink(full, w, h, side)
}

fun shrink(full: IntArray, w: Int, h: Int, side: Int): Triple<IntArray, Int, Int> {
    val s = maxOf(1.0, maxOf(w, h).toDouble() / side)
    val ow = maxOf(1, (w / s).toInt())
    val oh = maxOf(1, (h / s).toInt())
    val out = IntArray(ow * oh)
    for (oy in 0 until oh) for (ox in 0 until ow) {
        val x0 = (ox * s).toInt(); val x1 = maxOf(x0 + 1, minOf(w, ((ox + 1) * s).toInt()))
        val y0 = (oy * s).toInt(); val y1 = maxOf(y0 + 1, minOf(h, ((oy + 1) * s).toInt()))
        var a = 0L; var r = 0L; var g = 0L; var b = 0L; var n = 0
        for (y in y0 until y1) for (x in x0 until x1) {
            val c = full[y * w + x]
            a += c ushr 24; r += (c shr 16) and 255; g += (c shr 8) and 255; b += c and 255; n++
        }
        out[oy * ow + ox] = ((a / n).toInt() shl 24) or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
    }
    return Triple(out, ow, oh)
}

/** Paper with a grain: the paper's colour darkened a little by a fixed noise. */
class PaperTexture(val kind: String) {
    private val strength = when (kind) { "sketch" -> 0.10; "watercolor" -> 0.16; "canvas" -> 0.14; else -> 0.0 }

    fun apply(paper: Int, x: Int, y: Int): Int {
        val v = value(x, y)
        val k = (255 - (v * strength * 255).toInt()).coerceIn(0, 255)
        val a = paper ushr 24
        return (a shl 24) or (mul((paper shr 16) and 255, k) shl 16) or (mul((paper shr 8) and 255, k) shl 8) or mul(paper and 255, k)
    }

    /** 0..1: how much darker the paper is at (x, y). */
    fun value(x: Int, y: Int): Double = when (kind) {
        "canvas" -> {
            // A weave: threads across and down.
            val a = (Math.sin(x * 0.9) * 0.5 + 0.5) * (Math.sin(y * 0.9 + Math.sin(x * 0.11)) * 0.5 + 0.5)
            0.6 * a + 0.4 * Noise.value(x / 3.0, y / 3.0)
        }
        "watercolor" -> 0.55 * Noise.fbm(x / 22.0, y / 22.0) + 0.45 * Noise.value(x / 2.0, y / 2.0)
        else -> Noise.value(x / 1.6, y / 1.6)
    }

    companion object {
        val KINDS = listOf("blank" to "无纹理", "sketch" to "素描纸", "watercolor" to "水彩纸", "canvas" to "画布")
        fun of(paper: String) = if (paper == "sketch" || paper == "watercolor" || paper == "canvas") PaperTexture(paper) else null
    }
}

/** Value noise: the same everywhere, for paper grain and brush texture. */
object Noise {
    private fun hash(x: Int, y: Int): Double {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return (h and 0xffff) / 65535.0
    }

    fun value(x: Double, y: Double): Double {
        val xi = Math.floor(x).toInt(); val yi = Math.floor(y).toInt()
        val fx = x - xi; val fy = y - yi
        val sx = fx * fx * (3 - 2 * fx); val sy = fy * fy * (3 - 2 * fy)
        val a = hash(xi, yi); val b = hash(xi + 1, yi); val c = hash(xi, yi + 1); val d = hash(xi + 1, yi + 1)
        return (a + (b - a) * sx) + ((c + (d - c) * sx) - (a + (b - a) * sx)) * sy
    }

    fun fbm(x: Double, y: Double): Double = 0.5 * value(x, y) + 0.3 * value(x * 2.1, y * 2.1) + 0.2 * value(x * 4.3, y * 4.3)
}

/** The ints of a straight-alpha colour as premultiplied ARGB. */
fun argb(r: Int, g: Int, b: Int, a: Int = 255): Int = (a shl 24) or (premul(r, a) shl 16) or (premul(g, a) shl 8) or premul(b, a)

/** A premultiplied pixel as straight 0..1 r, g, b (black where it is empty). */
fun straight(c: Int): DoubleArray {
    val a = c ushr 24
    if (a == 0) return doubleArrayOf(0.0, 0.0, 0.0)
    return doubleArrayOf(unpremul((c shr 16) and 255, a) / 255.0, unpremul((c shr 8) and 255, a) / 255.0, unpremul(c and 255, a) / 255.0)
}

internal fun bytesSource(b: ByteArray): Source = ByteSource(b)
