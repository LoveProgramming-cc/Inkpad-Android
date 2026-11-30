package io.github.inkpad.core.paint

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * What is selected: a value 0..255 for each pixel of the canvas, kept by tiles (a tile not kept is
 * wholly unselected, or wholly selected when [full] is set for it). While something is selected,
 * painting, filling, filters and transforms touch only it.
 */
class Selection(val w: Int, val h: Int) {
    private val tiles = HashMap<Long, ByteArray>()
    private val full = HashSet<Long>()

    fun value(x: Int, y: Int): Int {
        if (x < 0 || y < 0 || x >= w || y >= h) return 0
        val k = tileKey(x / TILE, y / TILE)
        if (k in full) return 255
        val t = tiles[k] ?: return 0
        return t[(y % TILE) * TILE + x % TILE].toInt() and 255
    }

    fun set(x: Int, y: Int, v: Int) {
        if (x < 0 || y < 0 || x >= w || y >= h) return
        val k = tileKey(x / TILE, y / TILE)
        val t = tiles[k] ?: run {
            if (v == 0 && k !in full) return
            ByteArray(TILE_PX).also { arr ->
                if (full.remove(k)) java.util.Arrays.fill(arr, 255.toByte())
                tiles[k] = arr
            }
        }
        if (full.remove(k)) java.util.Arrays.fill(t, 255.toByte())
        t[(y % TILE) * TILE + x % TILE] = v.toByte()
    }

    /** The mask of one tile (null: none of it), for painting through. */
    fun tile(key: Long): ByteArray? {
        if (key in full) return FULL
        return tiles[key]
    }

    val empty: Boolean get() = full.isEmpty() && tiles.values.none { t -> t.any { it != 0.toByte() } }

    /** The box (x0, y0, x1, y1) of what is selected, or null. */
    fun bounds(): IntArray? {
        var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE; var x1 = -1; var y1 = -1
        for (k in full) {
            x0 = min(x0, tileX(k) * TILE); y0 = min(y0, tileY(k) * TILE)
            x1 = max(x1, min(w, tileX(k) * TILE + TILE) - 1); y1 = max(y1, min(h, tileY(k) * TILE + TILE) - 1)
        }
        for ((k, t) in tiles) {
            val bx = tileX(k) * TILE; val by = tileY(k) * TILE
            for (i in 0 until TILE_PX) if (t[i] != 0.toByte()) {
                val x = bx + i % TILE; val y = by + i / TILE
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
            }
        }
        return if (x1 < 0) null else intArrayOf(x0, y0, x1, y1)
    }

    /** Where this selection is once what it selects has been moved by [map]. */
    fun mapped(map: Homography): Selection {
        val out = Selection(w, h)
        val b = bounds() ?: return out
        val x0 = b[0].toDouble(); val y0 = b[1].toDouble(); val x1 = b[2] + 1.0; val y1 = b[3] + 1.0
        val xs = doubleArrayOf(map.x(x0, y0), map.x(x1, y0), map.x(x1, y1), map.x(x0, y1))
        val ys = doubleArrayOf(map.y(x0, y0), map.y(x1, y0), map.y(x1, y1), map.y(x0, y1))
        val inv = map.inverse()
        for (y in max(0, floor(ys.min()).toInt())..min(h - 1, ys.max().toInt() + 1)) for (x in max(0, floor(xs.min()).toInt())..min(w - 1, xs.max().toInt() + 1)) {
            val sx = inv.x(x + 0.5, y + 0.5) - 0.5; val sy = inv.y(x + 0.5, y + 0.5) - 0.5
            val ix = floor(sx).toInt(); val iy = floor(sy).toInt()
            val ax = sx - ix; val ay = sy - iy
            val v = (value(ix, iy) * (1 - ax) + value(ix + 1, iy) * ax) * (1 - ay) + (value(ix, iy + 1) * (1 - ax) + value(ix + 1, iy + 1) * ax) * ay
            if (v >= 1) out.set(x, y, (v + 0.5).toInt().coerceAtMost(255))
        }
        return out
    }

    fun copy(): Selection = Selection(w, h).also { s ->
        for ((k, t) in tiles) s.tiles[k] = t.copyOf()
        s.full.addAll(full)
    }

    fun invert(): Selection = Selection(w, h).also { s ->
        for (ty in 0 until (h + TILE - 1) / TILE) for (tx in 0 until (w + TILE - 1) / TILE) {
            val k = tileKey(tx, ty)
            if (k in full) continue
            val t = tiles[k]
            if (t == null) s.full.add(k) else s.tiles[k] = ByteArray(TILE_PX) { (255 - (t[it].toInt() and 255)).toByte() }
        }
    }

    /** Combine with another: "replace", "add", "subtract" or "intersect". */
    fun combine(other: Selection, mode: String): Selection {
        if (mode == "replace") return other
        val out = Selection(w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val a = value(x, y); val b = other.value(x, y)
            val v = when (mode) { "add" -> max(a, b); "subtract" -> mul(a, 255 - b); else -> mul(a, b) }
            if (v != 0) out.set(x, y, v)
        }
        return out
    }

    companion object {
        private val FULL = ByteArray(TILE_PX) { 255.toByte() }

        fun all(w: Int, h: Int) = Selection(w, h).also { s ->
            for (ty in 0 until (h + TILE - 1) / TILE) for (tx in 0 until (w + TILE - 1) / TILE) s.full.add(tileKey(tx, ty))
        }

        /** The inside of a closed outline (x, y pairs), smoothed at its edge. */
        fun polygon(w: Int, h: Int, pts: List<DoubleArray>, antialias: Boolean = true): Selection {
            val s = Selection(w, h)
            if (pts.size < 3) return s
            val minY = max(0, floor(pts.minOf { it[1] }).toInt())
            val maxY = min(h - 1, floor(pts.maxOf { it[1] }).toInt())
            // Four samples a pixel down and across for a soft edge.
            val sub = if (antialias) 4 else 1
            val cover = IntArray(w)
            val xs = DoubleArray(pts.size)
            for (y in minY..maxY) {
                java.util.Arrays.fill(cover, 0)
                var lo = w; var hi = -1
                for (sy in 0 until sub) {
                    val yy = y + (sy + 0.5) / sub
                    var n = 0
                    for (i in pts.indices) {
                        val a = pts[i]; val b = pts[(i + 1) % pts.size]
                        if ((a[1] <= yy && b[1] > yy) || (b[1] <= yy && a[1] > yy)) xs[n++] = a[0] + (yy - a[1]) / (b[1] - a[1]) * (b[0] - a[0])
                    }
                    java.util.Arrays.sort(xs, 0, n)
                    var i = 0
                    while (i + 1 < n) {
                        val x0 = xs[i] * sub; val x1 = xs[i + 1] * sub
                        var sx = max(0, Math.ceil(x0 - 0.5).toInt())
                        val end = min(w * sub - 1, Math.floor(x1 - 0.5).toInt())
                        while (sx <= end) {
                            val px = sx / sub
                            cover[px]++
                            if (px < lo) lo = px; if (px > hi) hi = px
                            sx++
                        }
                        i += 2
                    }
                }
                for (x in lo..hi) if (cover[x] > 0) s.set(x, y, min(255, cover[x] * 255 / (sub * sub)))
            }
            return s
        }

        /** Pixels like the one at (x, y), joined to it (or anywhere, when not [contiguous]): the magic wand. */
        fun wand(w: Int, h: Int, sample: (Int, Int) -> Int, x: Int, y: Int, tolerance: Double, contiguous: Boolean = true): Selection {
            val region = Fill.region(w, h, sample, x, y, tolerance, 0, contiguous)
            val s = Selection(w, h)
            if (contiguous) fringe(region, w, h, sample, sample(x, y))
            for (i in 0 until w * h) if (region[i]) s.set(i % w, i / w, 255)
            return s
        }

        /**
         * Take in the soft edge round a region, up to three pixels of it: what fades from the region's
         * colour into what lies beyond. Left out, it would stay behind as an outline when what is
         * selected is moved or deleted.
         */
        private fun fringe(region: BooleanArray, w: Int, h: Int, sample: (Int, Int) -> Int, seed: Int) {
            fun diff(c: Int) = max(max(kotlin.math.abs((c ushr 24) - (seed ushr 24)), kotlin.math.abs(((c shr 16) and 255) - ((seed shr 16) and 255))),
                max(kotlin.math.abs(((c shr 8) and 255) - ((seed shr 8) and 255)), kotlin.math.abs((c and 255) - (seed and 255))))
            var edge = ArrayList<Int>()
            for (i in 0 until w * h) if (region[i]) {
                val x = i % w; val y = i / w
                if ((x > 0 && !region[i - 1]) || (x < w - 1 && !region[i + 1]) || (y > 0 && !region[i - w]) || (y < h - 1 && !region[i + w])) edge.add(i)
            }
            repeat(3) {
                val next = ArrayList<Int>()
                for (i in edge) {
                    val x = i % w; val y = i / w
                    for (dy in -1..1) for (dx in -1..1) {
                        val nx = x + dx; val ny = y + dy
                        if ((dx == 0 && dy == 0) || nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                        val j = ny * w + nx
                        if (region[j]) continue
                        val c = sample(nx, ny)
                        if (c == 0) continue
                        val d = diff(c)
                        // Still fading: further on it is even less like the region. (Where it no longer is, something else begins.)
                        var fades = false
                        for (ey in -1..1) for (ex in -1..1) {
                            val qx = nx + ex; val qy = ny + ey
                            if (qx !in 0 until w || qy !in 0 until h) continue
                            val q = sample(qx, qy)
                            if (q == 0 || diff(q) > d + 2) fades = true
                        }
                        if (fades) { region[j] = true; next.add(j) }
                    }
                }
                edge = next
            }
        }

        /** The whole thing painted at (x, y): everything joined to it, whatever its colours, up to where nothing is painted. */
        fun thing(w: Int, h: Int, sample: (Int, Int) -> Int, x: Int, y: Int, reach: Int = 24): Selection {
            val s = Selection(w, h)
            // The nearest paint to the tap: thin lines need no exact aim.
            var at = -1; var best = Int.MAX_VALUE
            for (yy in max(0, y - reach)..min(h - 1, y + reach)) for (xx in max(0, x - reach)..min(w - 1, x + reach)) {
                val d = (xx - x) * (xx - x) + (yy - y) * (yy - y)
                if (d < best && d <= reach * reach && (sample(xx, yy) ushr 24) >= 8) { best = d; at = yy * w + xx }
            }
            if (at < 0) return s
            val seen = BooleanArray(w * h)
            var stack = IntArray(4096); var sp = 0
            stack[sp++] = at; seen[at] = true
            while (sp > 0) {
                val i = stack[--sp]
                val cx = i % w; val cy = i / w
                s.set(cx, cy, 255)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = cx + dx; val ny = cy + dy
                    if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                    val j = ny * w + nx
                    if (seen[j] || (sample(nx, ny) ushr 24) == 0) continue
                    seen[j] = true
                    if (sp == stack.size) stack = stack.copyOf(sp * 2)
                    stack[sp++] = j
                }
            }
            return s
        }
    }
}
