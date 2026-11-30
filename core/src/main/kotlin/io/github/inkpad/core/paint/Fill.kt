package io.github.inkpad.core.paint

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The paint bucket. The region is found on a reference (the whole picture, or one layer) and the
 * colour is laid on the layer being painted.
 *
 * A gap in the line art up to [gap] pixels wide does not let the colour run out: the lines are
 * thickened by that much, the region found inside them, and then grown back by as much again up to
 * the lines as they really are. [expand] grows the result further, under the lines, so that no
 * pale fringe is left between colour and line.
 */
object Fill {
    /** Whether two premultiplied pixels are alike within [tol] (0..1). */
    fun alike(a: Int, b: Int, tol: Int): Boolean =
        abs((a ushr 24) - (b ushr 24)) <= tol && abs(((a shr 16) and 255) - ((b shr 16) and 255)) <= tol &&
            abs(((a shr 8) and 255) - ((b shr 8) and 255)) <= tol && abs((a and 255) - (b and 255)) <= tol

    /** The pixels the bucket fills from (x, y): true for each one in the region. */
    fun region(w: Int, h: Int, sample: (Int, Int) -> Int, x: Int, y: Int, tolerance: Double, gap: Int, contiguous: Boolean = true): BooleanArray {
        val out = BooleanArray(w * h)
        if (x < 0 || y < 0 || x >= w || y >= h) return out
        val tol = (tolerance.coerceIn(0.0, 1.0) * 255).toInt()
        val seed = sample(x, y)
        // The lines: whatever is not like the pixel tapped.
        val wall = BooleanArray(w * h)
        for (j in 0 until h) for (i in 0 until w) wall[j * w + i] = !alike(sample(i, j), seed, tol)
        if (!contiguous) {
            for (i in 0 until w * h) out[i] = !wall[i]
            return out
        }
        var closed = wall
        if (gap > 0) {
            closed = within(wall, w, h, gap)
            if (closed[y * w + x]) closed = wall   // tapped inside a thin place: no closing there
        }
        flood(closed, w, h, x, y, out)
        if (gap > 0 && closed !== wall) grow(out, wall, w, h, gap + 1)
        return out
    }

    /** Pixels within [r] of a true one (a chamfer distance, capped). */
    fun within(src: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val cap = min(250, r * 3 + 3)
        val d = IntArray(w * h) { if (src[it]) 0 else cap }
        // Two passes: 3 for a step across or down, 4 diagonally (about 3 a pixel).
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            var v = d[i]
            if (v == 0) continue
            if (x > 0) v = min(v, d[i - 1] + 3)
            if (y > 0) {
                v = min(v, d[i - w] + 3)
                if (x > 0) v = min(v, d[i - w - 1] + 4)
                if (x < w - 1) v = min(v, d[i - w + 1] + 4)
            }
            d[i] = v
        }
        for (y in h - 1 downTo 0) for (x in w - 1 downTo 0) {
            val i = y * w + x
            var v = d[i]
            if (v == 0) continue
            if (x < w - 1) v = min(v, d[i + 1] + 3)
            if (y < h - 1) {
                v = min(v, d[i + w] + 3)
                if (x < w - 1) v = min(v, d[i + w + 1] + 4)
                if (x > 0) v = min(v, d[i + w - 1] + 4)
            }
            d[i] = v
        }
        return BooleanArray(w * h) { d[it] <= r * 3 }
    }

    /** Fill [out] with the 4-connected open pixels reached from (x, y). */
    private fun flood(wall: BooleanArray, w: Int, h: Int, x: Int, y: Int, out: BooleanArray) {
        if (wall[y * w + x]) return
        val stack = IntArray(w * h / 4 + 1024)
        var stackArr = stack
        var sp = 0
        stackArr[sp++] = y * w + x
        while (sp > 0) {
            val i = stackArr[--sp]
            val yy = i / w
            var l = i % w
            var r = l
            if (out[i]) continue
            while (l > 0 && !wall[yy * w + l - 1] && !out[yy * w + l - 1]) l--
            while (r < w - 1 && !wall[yy * w + r + 1] && !out[yy * w + r + 1]) r++
            for (xx in l..r) out[yy * w + xx] = true
            for (ny in intArrayOf(yy - 1, yy + 1)) {
                if (ny < 0 || ny >= h) continue
                var xx = l
                while (xx <= r) {
                    val j = ny * w + xx
                    if (!wall[j] && !out[j]) {
                        if (sp >= stackArr.size) stackArr = stackArr.copyOf(stackArr.size * 2)
                        stackArr[sp++] = j
                        while (xx <= r && !wall[ny * w + xx] && !out[ny * w + xx]) xx++
                    } else xx++
                }
            }
        }
    }

    /** Grow the region by up to [steps] pixels, only into pixels that are not lines. */
    private fun grow(region: BooleanArray, wall: BooleanArray, w: Int, h: Int, steps: Int) {
        var edge = ArrayList<Int>()
        for (i in region.indices) if (region[i]) {
            val x = i % w; val y = i / w
            if ((x > 0 && !region[i - 1]) || (x < w - 1 && !region[i + 1]) || (y > 0 && !region[i - w]) || (y < h - 1 && !region[i + w])) edge.add(i)
        }
        repeat(steps) {
            val next = ArrayList<Int>()
            for (i in edge) {
                val x = i % w; val y = i / w
                fun visit(j: Int) { if (!region[j] && !wall[j]) { region[j] = true; next.add(j) } }
                if (x > 0) visit(i - 1); if (x < w - 1) visit(i + 1); if (y > 0) visit(i - w); if (y < h - 1) visit(i + w)
            }
            if (next.isEmpty()) return
            edge = next
        }
    }

    /** How much of each pixel the fill covers, 0..255: the region grown by [expand], with a soft edge. */
    fun coverage(region: BooleanArray, w: Int, h: Int, expand: Int, antialias: Boolean = true): ByteArray {
        val grown = if (expand > 0) within(region, w, h, expand) else region
        val out = ByteArray(w * h)
        for (i in grown.indices) if (grown[i]) out[i] = 255.toByte()
        if (antialias) {
            // A pixel just outside takes the share of its neighbours that are in.
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (grown[i]) continue
                var n = 0
                if (x > 0 && grown[i - 1]) n++
                if (x < w - 1 && grown[i + 1]) n++
                if (y > 0 && grown[i - w]) n++
                if (y < h - 1 && grown[i + w]) n++
                if (n > 0) out[i] = (n * 50).toByte()
            }
        }
        return out
    }

    /**
     * The layer's tiles with [color] (straight r, g, b 0..1, at [opacity]) laid where [cover] says,
     * within the selection if there is one. Returns the new tiles and which of them changed.
     */
    fun apply(w: Int, h: Int, tiles: Map<Long, Tile>, cover: ByteArray, color: DoubleArray, opacity: Double,
              selection: Selection?, alphaLock: Boolean): Pair<Map<Long, Tile>, Set<Long>> {
        val s = Surface(w, h, tiles)
        val r = (color[0] * 255 + 0.5).toInt().coerceIn(0, 255)
        val g = (color[1] * 255 + 0.5).toInt().coerceIn(0, 255)
        val b = (color[2] * 255 + 0.5).toInt().coerceIn(0, 255)
        for (ty in 0 until (h + TILE - 1) / TILE) for (tx in 0 until (w + TILE - 1) / TILE) {
            val key = tileKey(tx, ty)
            val sel = selection?.tile(key)
            if (selection != null && sel == null) continue
            var any = false
            loop@ for (y in ty * TILE until min(h, ty * TILE + TILE)) for (x in tx * TILE until min(w, tx * TILE + TILE)) {
                if (cover[y * w + x] != 0.toByte()) { any = true; break@loop }
            }
            if (!any) continue
            if (alphaLock && s.read(key) == null) continue
            val out = s.write(key)
            for (y in ty * TILE until min(h, ty * TILE + TILE)) for (x in tx * TILE until min(w, tx * TILE + TILE)) {
                var k = (cover[y * w + x].toInt() and 255) * opacity
                if (k <= 0) continue
                val i = (y - ty * TILE) * TILE + (x - tx * TILE)
                if (sel != null) k = k * (sel[i].toInt() and 255) / 255.0
                val a = k.toInt().coerceIn(0, 255)
                if (a == 0) continue
                val d = out[i]
                out[i] = if (alphaLock) {
                    val da = d ushr 24
                    val inv = 255 - a
                    (da shl 24) or ((mul((d shr 16) and 255, inv) + mul(mul(r, da), a)) shl 16) or
                        ((mul((d shr 8) and 255, inv) + mul(mul(g, da), a)) shl 8) or (mul(d and 255, inv) + mul(mul(b, da), a))
                } else blendPixel(d, argb(r, g, b, a), 256, Blend.NORMAL)
            }
        }
        val changed = s.touched().toSet()
        return Pair(s.commit(), changed)
    }

    /** The cover of a closed outline (the lasso fill). */
    fun lasso(w: Int, h: Int, pts: List<DoubleArray>): ByteArray {
        val sel = Selection.polygon(w, h, pts)
        val out = ByteArray(w * h)
        val b = sel.bounds() ?: return out
        for (y in b[1]..b[3]) for (x in b[0]..b[2]) out[y * w + x] = sel.value(x, y).toByte()
        return out
    }

}
