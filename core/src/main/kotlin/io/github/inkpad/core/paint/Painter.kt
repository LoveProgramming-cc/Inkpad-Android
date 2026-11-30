package io.github.inkpad.core.paint

import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One sample of the pen, in canvas pixels; [tilt] 0 upright .. 1 lying flat. */
class Sample(val x: Double, val y: Double, val p: Double, val tilt: Double = 0.0)

/**
 * Smoothing of the hand's tremor: the line follows the pen as a weight on a string follows the
 * hand, more slowly the stronger it is set. At the end the line is drawn on to where the pen
 * was lifted, so that nothing the hand did is lost.
 */
class Stabilizer(private val amount: Double) {
    private var sx = 0.0; private var sy = 0.0; private var sp = 0.0; private var st = 0.0
    private var started = false
    private var last: Sample? = null

    fun push(s: Sample): List<Sample> {
        last = s
        if (!started || amount <= 0.001) {
            started = true
            sx = s.x; sy = s.y; sp = s.p; st = s.tilt
            return listOf(s)
        }
        val k = 1.0 - amount.coerceIn(0.0, 1.0) * 0.93
        sx += (s.x - sx) * k; sy += (s.y - sy) * k
        sp += (s.p - sp) * max(k, 0.35); st += (s.tilt - st) * k
        return listOf(Sample(sx, sy, sp, st))
    }

    /** The rest of the way to where the pen was lifted. */
    fun finish(): List<Sample> {
        val end = last ?: return emptyList()
        if (amount <= 0.001) return emptyList()
        val out = ArrayList<Sample>()
        val steps = 6
        val x0 = sx; val y0 = sy; val p0 = sp
        for (i in 1..steps) {
            val t = i.toDouble() / steps
            out.add(Sample(x0 + (end.x - x0) * t, y0 + (end.y - y0) * t, p0 + (end.p - p0) * t, end.tilt))
        }
        return out
    }
}

/**
 * Lays a stroke of [brush] on a layer being painted ([surface], which started as [orig]).
 *
 * A painting brush keeps how much of each pixel the stroke covers (0..1) and works out the pixel
 * from the layer as it was before the stroke, so that a stroke never darkens where it crosses
 * itself beyond its opacity (unless the brush builds up, as an airbrush does). A brush that picks
 * up the paint under it, smudges or blurs works on the pixels directly.
 */
class Painter(
    private val surface: Surface,
    private val orig: Map<Long, Tile>,
    val brush: Brush,
    color: DoubleArray,
    symmetry: Symmetry?,
    private val selection: Selection?,
    private val alphaLock: Boolean,
) {
    private val w = surface.w
    private val h = surface.h
    private val cr = (color[0].coerceIn(0.0, 1.0) * 255 + 0.5).toInt()
    private val cg = (color[1].coerceIn(0.0, 1.0) * 255 + 0.5).toInt()
    private val cb = (color[2].coerceIn(0.0, 1.0) * 255 + 0.5).toInt()
    private val maps = symmetry?.maps() ?: listOf(Symmetry.Map(1.0, 0.0, 0.0, 1.0, 0.0, 0.0))
    private val masked = brush.kind == "erase" || (brush.kind == "paint" && brush.mixing <= 0.001)
    private val mask = HashMap<Long, FloatArray>()
    private val stab = Stabilizer(brush.stabilizer)
    private var prev: Sample? = null
    private var left = 0.0         // path to go before the next dab
    private var travelled = 0.0
    private var dirAngle = brush.angle
    private val rnd = java.util.Random(42)
    /** Per copy (for symmetry): the paint a wet brush carries, r g b a premultiplied 0..1. */
    private val carry = Array(maps.size) { doubleArrayOf(cr / 255.0, cg / 255.0, cb / 255.0, 1.0) }
    /** Per copy: what a smudge drags along, around the middle of the dab. */
    private val patches = arrayOfNulls<FloatArray>(maps.size)
    private var patchSide = 0
    var dabs = 0
        private set

    fun add(s: Sample) {
        for (q in stab.push(s)) walk(q)
    }

    fun finish() {
        for (q in stab.finish()) walk(q)
        if (dabs == 0) prev?.let { dab(it.x, it.y, it.p, it.tilt) }
    }

    /** Start the stroke again from nothing (a quick shape replaces what was drawn). */
    fun restart() {
        surface.reset(orig)
        mask.clear()
        prev = null
        left = 0.0
        travelled = 0.0
        dabs = 0
        for (c in carry) { c[0] = cr / 255.0; c[1] = cg / 255.0; c[2] = cb / 255.0; c[3] = 1.0 }
        patches.fill(null)
    }

    /** The diameter of a dab at pressure [p] and tilt [tilt]. */
    fun diameter(p: Double, tilt: Double = 0.0): Double {
        val f = 1 - brush.sizePressure * (1 - p.coerceIn(0.0, 1.0))
        var d = brush.size * max(brush.minSize, f)
        if (brush.tilt > 0) d *= 1 + brush.tilt * 2.5 * tilt.coerceIn(0.0, 1.0)
        if (brush.taper > 0) d *= (0.15 + 0.85 * min(1.0, travelled / (brush.taper * brush.size + 1e-9)))
        return max(0.5, d)
    }

    private fun walk(s: Sample) {
        val a = prev
        if (a == null) {
            prev = s
            dab(s.x, s.y, s.p, s.tilt)
            left = step(s.p, s.tilt)
            return
        }
        val dx = s.x - a.x; val dy = s.y - a.y
        val seg = hypot(dx, dy)
        if (seg < 1e-6) {
            prev = Sample(a.x, a.y, max(a.p, s.p), s.tilt)
            return
        }
        if (brush.followAngle) dirAngle = Math.toDegrees(atan2(dy, dx))
        var pos = 0.0
        while (seg - pos >= left) {
            pos += left
            val t = pos / seg
            val p = a.p + (s.p - a.p) * t
            val tilt = a.tilt + (s.tilt - a.tilt) * t
            travelled += left
            dab(a.x + dx * t, a.y + dy * t, p, tilt)
            left = step(p, tilt)
        }
        left -= seg - pos
        travelled += seg - pos
        prev = s
    }

    private fun step(p: Double, tilt: Double) = max(0.4, brush.spacing * diameter(p, tilt))

    private fun dab(x0: Double, y0: Double, p: Double, tilt: Double) {
        dabs++
        val d = diameter(p, tilt)
        var x = x0; var y = y0
        if (brush.scatter > 0) {
            val r = brush.scatter * d * 0.5 * sqrt(rnd.nextDouble())
            val t = rnd.nextDouble() * 2 * Math.PI
            x += cos(t) * r; y += sin(t) * r
        }
        val alpha = 1 - brush.opacityPressure * (1 - p.coerceIn(0.0, 1.0))
        val dScaled = if (brush.scatter > 0) d * (0.35 + 0.65 * rnd.nextDouble()) else d
        for ((i, m) in maps.withIndex()) {
            val ang = if (m.mirrors) m.angle(dirAngle) else m.angle(dirAngle)
            val mx = m.x(x, y); val my = m.y(x, y)
            when {
                masked -> maskDab(mx, my, dScaled / 2, alpha, ang)
                brush.kind == "smudge" -> smudgeDab(i, mx, my, dScaled / 2, alpha * brush.opacity, ang)
                brush.kind == "blur" -> blurDab(mx, my, dScaled / 2, alpha * brush.opacity, ang)
                else -> wetDab(i, mx, my, dScaled / 2, alpha, ang)
            }
        }
    }

    /** How much a dab of radius [r] at (cx, cy) covers the pixel whose middle is (px, py). */
    private fun coverage(px: Double, py: Double, cx: Double, cy: Double, r: Double, ca: Double, sa: Double): Double {
        val dx = px - cx; val dy = py - cy
        var u = dx * ca + dy * sa
        var v = -dx * sa + dy * ca
        if (brush.roundness < 0.999) v /= max(0.05, brush.roundness)
        var rr = r
        var shrink = 1.0
        if (rr < 0.75) { shrink = (rr / 0.75) * (rr / 0.75); rr = 0.75 }
        val dist = sqrt(u * u + v * v)
        if (dist >= rr + 0.5) return 0.0
        var c = if (brush.hardness >= 0.98) (rr - dist + 0.5).coerceIn(0.0, 1.0) else {
            val inner = rr * brush.hardness
            if (dist <= inner) 1.0 else if (dist >= rr) 0.0 else {
                val t = (dist - inner) / (rr - inner)
                1 - t * t * (3 - 2 * t)
            }
        }
        if (brush.wetEdge > 0) {
            val e = (dist / rr).coerceIn(0.0, 1.0)
            c *= (1 - brush.wetEdge) + brush.wetEdge * (0.35 + 0.65 * e * e)
        }
        if (brush.grain > 0) {
            val g = Noise.value(px / brush.grainScale, py / brush.grainScale)
            c *= (1 - brush.grain + brush.grain * (g * 1.9 - 0.45)).coerceIn(0.0, 1.0)
        }
        return c * shrink
    }

    /** Run [fn] for each tile the box x0..x1, y0..y1 (pixels, inclusive) touches, with the box's part in it. */
    private inline fun tilesOf(x0: Int, y0: Int, x1: Int, y1: Int, fn: (key: Long, bx: Int, by: Int, ax: Int, ay: Int, zx: Int, zy: Int) -> Unit) {
        val ax0 = max(0, x0); val ay0 = max(0, y0); val ax1 = min(w - 1, x1); val ay1 = min(h - 1, y1)
        if (ax0 > ax1 || ay0 > ay1) return
        for (ty in ay0 / TILE..ay1 / TILE) for (tx in ax0 / TILE..ax1 / TILE) {
            val bx = tx * TILE; val by = ty * TILE
            fn(tileKey(tx, ty), bx, by, max(ax0, bx), max(ay0, by), min(ax1, bx + TILE - 1), min(ay1, by + TILE - 1))
        }
    }

    // -- painting and erasing through the stroke's coverage --------------------------------------

    private fun maskDab(cx: Double, cy: Double, r: Double, alpha: Double, angle: Double) {
        val ext = r / max(0.05, min(1.0, brush.roundness)) + 1
        val ca = cos(Math.toRadians(angle)); val sa = sin(Math.toRadians(angle))
        val flow = brush.flow
        val opacity = brush.opacity
        tilesOf(floor(cx - ext).toInt(), floor(cy - ext).toInt(), ceil(cx + ext).toInt(), ceil(cy + ext).toInt()) { key, bx, by, ax, ay, zx, zy ->
            val m = mask.getOrPut(key) { FloatArray(TILE_PX) }
            val sel = selection?.tile(key)
            if (selection != null && sel == null) return@tilesOf
            val base = orig[key]?.px
            if (alphaLock && base == null) return@tilesOf
            if (brush.kind == "erase" && base == null) return@tilesOf
            val out = surface.write(key)
            for (y in ay..zy) for (x in ax..zx) {
                val c = coverage(x + 0.5, y + 0.5, cx, cy, r, ca, sa) * alpha
                if (c <= 0.0) continue
                val i = (y - by) * TILE + (x - bx)
                val was = m[i].toDouble()
                val now = if (brush.buildup) was + flow * c * (1 - was) else if (c > was) was + flow * (c - was) else was
                if (now <= was) continue
                m[i] = now.toFloat()
                var k = now * opacity
                if (sel != null) k *= (sel[i].toInt() and 255) / 255.0
                out[i] = paintPixel(base?.get(i) ?: 0, k)
            }
        }
    }

    /** The layer's pixel [b] (as it was before the stroke) with the stroke on it at strength [k]. */
    private fun paintPixel(b: Int, k: Double): Int {
        val a = (k * 255 + 0.5).toInt().coerceIn(0, 255)
        if (a == 0) return b
        if (brush.kind == "erase") return scale(b, 256 - (a + (a shr 7)))
        if (alphaLock) {
            val ba = b ushr 24
            if (ba == 0) return b
            val inv = 255 - a
            return (ba shl 24) or ((mul((b shr 16) and 255, inv) + mul(mul(cr, ba), a)) shl 16) or
                ((mul((b shr 8) and 255, inv) + mul(mul(cg, ba), a)) shl 8) or (mul(b and 255, inv) + mul(mul(cb, ba), a))
        }
        return blendPixel(b, argb(cr, cg, cb, a), 256, Blend.NORMAL)
    }

    // -- brushes that work on the pixels directly ------------------------------------------------

    /** A wet brush: picks up some of the colour under it, and lays what it carries. */
    private fun wetDab(copy: Int, cx: Double, cy: Double, r: Double, alpha: Double, angle: Double) {
        val c = carry[copy]
        // What is under the brush, sampled at a few points.
        var sr = 0.0; var sg = 0.0; var sb = 0.0; var sa = 0.0; var n = 0
        for (k in 0 until 9) {
            val t = k * 2.399963; val rad = r * 0.7 * sqrt((k + 0.5) / 9)
            val px = surface.get(floor(cx + cos(t) * rad).toInt(), floor(cy + sin(t) * rad).toInt())
            sa += (px ushr 24) / 255.0; sr += ((px shr 16) and 255) / 255.0; sg += ((px shr 8) and 255) / 255.0; sb += (px and 255) / 255.0
            n++
        }
        sr /= n; sg /= n; sb /= n; sa /= n
        val mix = brush.mixing
        // The brush keeps its own colour where there is nothing to pick up.
        val pick = mix * sa
        val fr = cr / 255.0; val fg = cg / 255.0; val fb = cb / 255.0
        c[0] = c[0] * (1 - pick) + (if (sa > 0) sr / sa else 0.0) * pick
        c[1] = c[1] * (1 - pick) + (if (sa > 0) sg / sa else 0.0) * pick
        c[2] = c[2] * (1 - pick) + (if (sa > 0) sb / sa else 0.0) * pick
        // ...and is loaded again with its own paint a little at every dab.
        val reload = 0.12 * (1 - mix)
        c[0] += (fr - c[0]) * reload; c[1] += (fg - c[1]) * reload; c[2] += (fb - c[2]) * reload
        val pr = (c[0] * 255).toInt().coerceIn(0, 255); val pg = (c[1] * 255).toInt().coerceIn(0, 255); val pb = (c[2] * 255).toInt().coerceIn(0, 255)
        val ext = r / max(0.05, min(1.0, brush.roundness)) + 1
        val ca = cos(Math.toRadians(angle)); val sn = sin(Math.toRadians(angle))
        val strength = brush.opacity * brush.flow * alpha
        tilesOf(floor(cx - ext).toInt(), floor(cy - ext).toInt(), ceil(cx + ext).toInt(), ceil(cy + ext).toInt()) { key, bx, by, ax, ay, zx, zy ->
            val sel = selection?.tile(key)
            if (selection != null && sel == null) return@tilesOf
            if (alphaLock && surface.read(key) == null) return@tilesOf
            val out = surface.write(key)
            for (y in ay..zy) for (x in ax..zx) {
                var k = coverage(x + 0.5, y + 0.5, cx, cy, r, ca, sn) * strength
                if (k <= 0) continue
                val i = (y - by) * TILE + (x - bx)
                if (sel != null) k *= (sel[i].toInt() and 255) / 255.0
                val a = (k * 255 + 0.5).toInt().coerceIn(0, 255)
                if (a == 0) continue
                val b = out[i]
                out[i] = if (alphaLock) {
                    val ba = b ushr 24
                    val inv = 255 - a
                    (ba shl 24) or ((mul((b shr 16) and 255, inv) + mul(mul(pr, ba), a)) shl 16) or
                        ((mul((b shr 8) and 255, inv) + mul(mul(pg, ba), a)) shl 8) or (mul(b and 255, inv) + mul(mul(pb, ba), a))
                } else blendPixel(b, argb(pr, pg, pb, a), 256, Blend.NORMAL)
            }
        }
    }

    /** Smudge: what was under the last dab is laid down here, and what is here is taken along. */
    private fun smudgeDab(copy: Int, cx: Double, cy: Double, r: Double, strength: Double, angle: Double) {
        val side = (ceil(brush.size) + 3).toInt()
        if (patchSide != side) { patchSide = side; patches.fill(null) }
        val half = side / 2
        val ca = cos(Math.toRadians(angle)); val sn = sin(Math.toRadians(angle))
        val ix = floor(cx).toInt(); val iy = floor(cy).toInt()
        var patch = patches[copy]
        if (patch == null) {
            // The first dab only picks up.
            patch = FloatArray(side * side * 4)
            for (j in 0 until side) for (i in 0 until side) {
                val px = surface.get(ix - half + i, iy - half + j)
                val o = (j * side + i) * 4
                patch[o] = (px ushr 24).toFloat(); patch[o + 1] = ((px shr 16) and 255).toFloat()
                patch[o + 2] = ((px shr 8) and 255).toFloat(); patch[o + 3] = (px and 255).toFloat()
            }
            patches[copy] = patch
            return
        }
        tilesOf(ix - half, iy - half, ix - half + side - 1, iy - half + side - 1) { key, bx, by, ax, ay, zx, zy ->
            val sel = selection?.tile(key)
            if (selection != null && sel == null) return@tilesOf
            val out = surface.write(key)
            for (y in ay..zy) for (x in ax..zx) {
                val pi = ((y - iy + half) * side + (x - ix + half)) * 4
                if (pi < 0 || pi + 3 >= patch.size) continue
                var k = coverage(x + 0.5, y + 0.5, cx, cy, r, ca, sn) * strength
                val i = (y - by) * TILE + (x - bx)
                val b = out[i]
                if (k > 0) {
                    if (sel != null) k *= (sel[i].toInt() and 255) / 255.0
                    val ba = b ushr 24
                    val na = if (alphaLock) ba.toDouble() else ba + (patch[pi] - ba) * k
                    val nr = ((b shr 16) and 255) + (patch[pi + 1] - ((b shr 16) and 255)) * k
                    val ng = ((b shr 8) and 255) + (patch[pi + 2] - ((b shr 8) and 255)) * k
                    val nb = (b and 255) + (patch[pi + 3] - (b and 255)) * k
                    val a = na.toInt().coerceIn(0, 255)
                    out[i] = (a shl 24) or (nr.toInt().coerceIn(0, a) shl 16) or (ng.toInt().coerceIn(0, a) shl 8) or nb.toInt().coerceIn(0, a)
                }
                // Take some of what is here along.
                val now = out[i]
                val keep = 0.55 + 0.4 * strength
                patch[pi] = (patch[pi] * keep + (now ushr 24) * (1 - keep)).toFloat()
                patch[pi + 1] = (patch[pi + 1] * keep + ((now shr 16) and 255) * (1 - keep)).toFloat()
                patch[pi + 2] = (patch[pi + 2] * keep + ((now shr 8) and 255) * (1 - keep)).toFloat()
                patch[pi + 3] = (patch[pi + 3] * keep + (now and 255) * (1 - keep)).toFloat()
            }
        }
    }

    /** Blur: each pixel under the dab moves toward the average around it. */
    private fun blurDab(cx: Double, cy: Double, r: Double, strength: Double, angle: Double) {
        val ext = r + 1
        val rb = max(1, (r / 5).toInt())
        val ca = cos(Math.toRadians(angle)); val sn = sin(Math.toRadians(angle))
        val x0 = floor(cx - ext).toInt(); val y0 = floor(cy - ext).toInt(); val x1 = ceil(cx + ext).toInt(); val y1 = ceil(cy + ext).toInt()
        // Read from the pixels as they were before this dab, so that the blur does not run one way.
        val bw = x1 - x0 + 1 + 2 * rb; val bh = y1 - y0 + 1 + 2 * rb
        val src = IntArray(bw * bh)
        for (j in 0 until bh) for (i in 0 until bw) src[j * bw + i] = surface.get(x0 - rb + i, y0 - rb + j)
        tilesOf(x0, y0, x1, y1) { key, bx, by, ax, ay, zx, zy ->
            val sel = selection?.tile(key)
            if (selection != null && sel == null) return@tilesOf
            if (surface.read(key) == null) return@tilesOf
            val out = surface.write(key)
            for (y in ay..zy) for (x in ax..zx) {
                var k = coverage(x + 0.5, y + 0.5, cx, cy, r, ca, sn) * strength
                if (k <= 0) continue
                val i = (y - by) * TILE + (x - bx)
                if (sel != null) k *= (sel[i].toInt() and 255) / 255.0
                var sa = 0; var sr = 0; var sg = 0; var sb = 0; var n = 0
                val lx = x - x0 + rb; val ly = y - y0 + rb
                var dy = -rb
                while (dy <= rb) {
                    var dx = -rb
                    while (dx <= rb) {
                        val c = src[(ly + dy) * bw + lx + dx]
                        sa += c ushr 24; sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255; n++
                        dx += max(1, rb / 2)
                    }
                    dy += max(1, rb / 2)
                }
                val b = out[i]
                val ba = b ushr 24
                val na = if (alphaLock) ba else (ba + (sa / n - ba) * k).toInt()
                val a = na.coerceIn(0, 255)
                val nr = (((b shr 16) and 255) + (sr / n - ((b shr 16) and 255)) * k).toInt().coerceIn(0, a)
                val ng = (((b shr 8) and 255) + (sg / n - ((b shr 8) and 255)) * k).toInt().coerceIn(0, a)
                val nb = ((b and 255) + (sb / n - (b and 255)) * k).toInt().coerceIn(0, a)
                out[i] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }
}
