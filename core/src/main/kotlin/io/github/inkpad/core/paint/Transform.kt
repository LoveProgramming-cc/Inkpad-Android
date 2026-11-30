package io.github.inkpad.core.paint

import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A layer's pixels as one array, [w] × [h] (premultiplied ARGB). */
fun layerPixels(tiles: Map<Long, Tile>, w: Int, h: Int): IntArray {
    val out = IntArray(w * h)
    for ((k, t) in tiles) {
        val bx = tileX(k) * TILE; val by = tileY(k) * TILE
        if (bx >= w || by >= h) continue
        val px = t.px
        val n = min(TILE, w - bx)
        for (y in 0 until min(TILE, h - by)) System.arraycopy(px, y * TILE, out, (by + y) * w + bx, n)
    }
    return out
}

/** Tiles from a whole-canvas array (empty tiles left out); those equal to [old]'s are shared. */
fun tilesOf(px: IntArray, w: Int, h: Int, old: Map<Long, Tile> = emptyMap()): Map<Long, Tile> {
    val out = HashMap<Long, Tile>()
    for (ty in 0 until (h + TILE - 1) / TILE) for (tx in 0 until (w + TILE - 1) / TILE) {
        val t = IntArray(TILE_PX)
        var any = false
        val bx = tx * TILE; val by = ty * TILE
        val n = min(TILE, w - bx)
        for (y in 0 until min(TILE, h - by)) {
            System.arraycopy(px, (by + y) * w + bx, t, y * TILE, n)
        }
        for (v in t) if (v != 0) { any = true; break }
        if (!any) continue
        val key = tileKey(tx, ty)
        val was = old[key]
        out[key] = if (was != null && was.px.contentEquals(t)) was else Tile(t)
    }
    return out
}

/** The premultiplied pixel at (x, y) of [px], [w] × [h], read between pixels (bilinear); 0 outside. */
fun sample(px: IntArray, w: Int, h: Int, x: Double, y: Double): Int {
    val fx = x - 0.5; val fy = y - 0.5
    val x0 = floor(fx).toInt(); val y0 = floor(fy).toInt()
    val ax = fx - x0; val ay = fy - y0
    fun at(i: Int, j: Int) = if (i < 0 || j < 0 || i >= w || j >= h) 0 else px[j * w + i]
    val c00 = at(x0, y0); val c10 = at(x0 + 1, y0); val c01 = at(x0, y0 + 1); val c11 = at(x0 + 1, y0 + 1)
    if (c00 == c10 && c00 == c01 && c00 == c11) return c00
    var out = 0
    for (s in intArrayOf(24, 16, 8, 0)) {
        val v = (((c00 ushr s) and 255) * (1 - ax) + ((c10 ushr s) and 255) * ax) * (1 - ay) +
            (((c01 ushr s) and 255) * (1 - ax) + ((c11 ushr s) and 255) * ax) * ay
        out = out or ((v + 0.5).toInt().coerceIn(0, 255) shl s)
    }
    return out
}

/**
 * A projective map of the plane, x' = (a x + b y + c) / (g x + h y + 1), y' = (d x + e y + f) / (...):
 * moving, scaling, turning, flipping and pulling the corners of a selection all are one.
 */
class Homography(val m: DoubleArray) {
    fun x(x: Double, y: Double) = (m[0] * x + m[1] * y + m[2]) / (m[6] * x + m[7] * y + 1)
    fun y(x: Double, y: Double) = (m[3] * x + m[4] * y + m[5]) / (m[6] * x + m[7] * y + 1)

    fun inverse(): Homography {
        val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val h = m[7]
        val i = 1.0
        val A = e * i - f * h; val B = -(d * i - f * g); val C = d * h - e * g
        val det = a * A + b * B + c * C
        val inv = doubleArrayOf(
            A / det, -(b * i - c * h) / det, (b * f - c * e) / det,
            B / det, (a * i - c * g) / det, -(a * f - c * d) / det,
            C / det, -(a * h - b * g) / det, (a * e - b * d) / det)
        val k = inv[8]
        return Homography(DoubleArray(8) { inv[it] / k })
    }

    companion object {
        val IDENTITY = Homography(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0))

        /** The map taking the four corners [src] (x, y pairs) to [dst]. */
        fun between(src: DoubleArray, dst: DoubleArray): Homography {
            val a = Array(8) { DoubleArray(9) }
            for (k in 0 until 4) {
                val x = src[2 * k]; val y = src[2 * k + 1]; val u = dst[2 * k]; val v = dst[2 * k + 1]
                a[2 * k] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
                a[2 * k + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
            }
            // Gaussian elimination with partial pivoting.
            for (col in 0 until 8) {
                var piv = col
                for (r in col + 1 until 8) if (kotlin.math.abs(a[r][col]) > kotlin.math.abs(a[piv][col])) piv = r
                val t = a[col]; a[col] = a[piv]; a[piv] = t
                val p = a[col][col]
                if (kotlin.math.abs(p) < 1e-12) return IDENTITY
                for (c in col until 9) a[col][c] /= p
                for (r in 0 until 8) if (r != col) {
                    val f = a[r][col]
                    if (f != 0.0) for (c in col until 9) a[r][c] -= f * a[col][c]
                }
            }
            return Homography(DoubleArray(8) { a[it][8] })
        }

        /** Move by (dx, dy), scale by (sx, sy) and turn by [deg] about (cx, cy). */
        fun affine(cx: Double, cy: Double, dx: Double, dy: Double, sx: Double, sy: Double, deg: Double): Homography {
            val r = Math.toRadians(deg)
            val c = cos(r); val s = sin(r)
            val a = c * sx; val b = -s * sy; val d = s * sx; val e = c * sy
            return Homography(doubleArrayOf(a, b, cx + dx - (a * cx + b * cy), d, e, cy + dy - (d * cx + e * cy), 0.0, 0.0))
        }
    }
}

/**
 * What a transform moves: the selected part of a layer (or all of it), lifted off. [rest] is the
 * layer without it; [px] the lifted pixels in the box [x0], [y0], [bw] × [bh].
 */
class Lifted(val rest: IntArray, val px: IntArray, val x0: Int, val y0: Int, val bw: Int, val bh: Int) {
    companion object {
        fun of(tiles: Map<Long, Tile>, w: Int, h: Int, selection: Selection?): Lifted? {
            val all = layerPixels(tiles, w, h)
            val box: IntArray = if (selection != null) selection.bounds() ?: return null else {
                var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
                for (y in 0 until h) for (x in 0 until w) if (all[y * w + x] != 0) {
                    if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                }
                if (x1 < 0) return null
                intArrayOf(x0, y0, x1, y1)
            }
            val bw = box[2] - box[0] + 1; val bh = box[3] - box[1] + 1
            val px = IntArray(bw * bh)
            for (y in 0 until bh) for (x in 0 until bw) {
                val gx = box[0] + x; val gy = box[1] + y
                val i = gy * w + gx
                val m = selection?.value(gx, gy) ?: 255
                if (m == 0) continue
                val c = all[i]
                px[y * bw + x] = withAlpha(c, m)
                all[i] = if (m >= 255) 0 else withAlpha(c, 255 - m)
            }
            return Lifted(all, px, box[0], box[1], bw, bh)
        }
    }

    /** The corners of the lifted box, x, y pairs from the top left, clockwise. */
    fun corners() = doubleArrayOf(x0.toDouble(), y0.toDouble(), (x0 + bw).toDouble(), y0.toDouble(),
        (x0 + bw).toDouble(), (y0 + bh).toDouble(), x0.toDouble(), (y0 + bh).toDouble())

    /** The layer with the lifted pixels put down again through [map] (from where they were). */
    fun place(map: Homography, w: Int, h: Int, smooth: Boolean = true): IntArray {
        val out = rest.copyOf()
        val c = corners()
        val xs = (0 until 4).map { map.x(c[2 * it], c[2 * it + 1]) }
        val ys = (0 until 4).map { map.y(c[2 * it], c[2 * it + 1]) }
        val dx0 = max(0, floor(xs.min()).toInt()); val dx1 = min(w - 1, ceil(xs.max()).toInt())
        val dy0 = max(0, floor(ys.min()).toInt()); val dy1 = min(h - 1, ceil(ys.max()).toInt())
        val inv = map.inverse()
        for (y in dy0..dy1) for (x in dx0..dx1) {
            val sx = inv.x(x + 0.5, y + 0.5) - x0; val sy = inv.y(x + 0.5, y + 0.5) - y0
            if (sx < -1 || sy < -1 || sx > bw + 1 || sy > bh + 1) continue
            val s = if (smooth) sample(px, bw, bh, sx, sy) else {
                val ix = floor(sx).toInt(); val iy = floor(sy).toInt()
                if (ix < 0 || iy < 0 || ix >= bw || iy >= bh) 0 else px[iy * bw + ix]
            }
            if (s != 0) out[y * w + x] = blendPixel(out[y * w + x], s, 256, Blend.NORMAL)
        }
        return out
    }
}

/** The liquify brush: pushes, twirls, pinches or swells the pixels under it, in place. */
class Liquify(private val surface: Surface, val mode: String, val size: Double, val strength: Double, private val selection: Selection?) {
    private var last: DoubleArray? = null

    fun add(x: Double, y: Double, p: Double) {
        val was = last
        last = doubleArrayOf(x, y)
        val r = size / 2 * (0.4 + 0.6 * p)
        if (mode == "push") {
            if (was == null) return
            val dx = x - was[0]; val dy = y - was[1]
            val d = hypot(dx, dy)
            if (d < 0.5) { last = was; return }
            // In steps no longer than a quarter of the brush, so that a fast stroke still drags.
            val n = max(1, ceil(d / (r * 0.25)).toInt())
            for (k in 1..n) {
                val cx = was[0] + dx * k / n; val cy = was[1] + dy * k / n
                warp(cx, cy, r) { u, v, f -> doubleArrayOf(u - dx / n * f * strength * 1.6, v - dy / n * f * strength * 1.6) }
            }
        } else {
            val k = strength * 0.08 * p
            warp(x, y, r) { u, v, f ->
                val ox = u - x; val oy = v - y
                when (mode) {
                    "twirl" -> { val a = f * k * 3; val c = cos(a); val s = sin(a); doubleArrayOf(x + ox * c - oy * s, y + ox * s + oy * c) }
                    "pinch" -> { val s = 1 + f * k; doubleArrayOf(x + ox * s, y + oy * s) }
                    else -> { val s = 1 - f * k; doubleArrayOf(x + ox * s, y + oy * s) }   // "expand"
                }
            }
        }
    }

    /** Each pixel within [r] of (cx, cy) takes the colour from where [from] says (f: 1 in the middle, 0 at the edge). */
    private inline fun warp(cx: Double, cy: Double, r: Double, from: (Double, Double, Double) -> DoubleArray) {
        val x0 = floor(cx - r).toInt(); val y0 = floor(cy - r).toInt(); val x1 = ceil(cx + r).toInt(); val y1 = ceil(cy + r).toInt()
        val pad = max(2, ceil(r).toInt())
        val bw = x1 - x0 + 1 + 2 * pad; val bh = y1 - y0 + 1 + 2 * pad
        val src = IntArray(bw * bh)
        for (j in 0 until bh) for (i in 0 until bw) src[j * bw + i] = surface.get(x0 - pad + i, y0 - pad + j)
        for (y in max(0, y0)..min(surface.h - 1, y1)) for (x in max(0, x0)..min(surface.w - 1, x1)) {
            val d = hypot(x + 0.5 - cx, y + 0.5 - cy) / r
            if (d >= 1) continue
            var f = 1 - d * d
            f *= f
            val sel = selection?.value(x, y) ?: 255
            if (sel == 0) continue
            f *= sel / 255.0
            val q = from(x + 0.5, y + 0.5, f)
            surface.set(x, y, sample(src, bw, bh, q[0] - (x0 - pad), q[1] - (y0 - pad)))
        }
    }

    companion object {
        val MODES = listOf("push" to "推动", "twirl" to "旋转", "pinch" to "收缩", "expand" to "膨胀")
    }
}
