package io.github.inkpad.core.paint

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A ruler the pen follows. "line": strokes run parallel to the line through [pts] 0 and 1;
 * "circle" / "ellipse": round the centre [pts] 0 (the ellipse's axes through pts 1 and 2), at
 * whatever distance the stroke begins; "perspective": toward one of the vanishing points in
 * [pts] (one, two or three of them; with fewer than three, upright lines are offered too).
 */
data class Ruler(val kind: String, val pts: List<DoubleArray>) {
    /** Where the pen at (x, y) is drawn, for a stroke that began at [start]. */
    fun snapper(start: DoubleArray): (Double, Double) -> DoubleArray {
        val sx = start[0]; val sy = start[1]
        when (kind) {
            "line" -> {
                val a = pts[0]; val b = pts[1]
                val dx = b[0] - a[0]; val dy = b[1] - a[1]
                val len = max(1e-9, hypot(dx, dy))
                val ux = dx / len; val uy = dy / len
                return { x, y -> val t = (x - sx) * ux + (y - sy) * uy; doubleArrayOf(sx + ux * t, sy + uy * t) }
            }
            "circle" -> {
                val c = pts[0]
                val r = max(1.0, hypot(sx - c[0], sy - c[1]))
                return { x, y ->
                    val a = atan2(y - c[1], x - c[0])
                    doubleArrayOf(c[0] + cos(a) * r, c[1] + sin(a) * r)
                }
            }
            "ellipse" -> {
                val c = pts[0]
                val ax = pts[1][0] - c[0]; val ay = pts[1][1] - c[1]
                val rx = max(1.0, hypot(ax, ay))
                val ry = max(1.0, hypot(pts[2][0] - c[0], pts[2][1] - c[1]))
                val th = atan2(ay, ax)
                val ct = cos(th); val st = sin(th)
                fun local(x: Double, y: Double): DoubleArray { val dx = x - c[0]; val dy = y - c[1]; return doubleArrayOf((dx * ct + dy * st) / rx, (-dx * st + dy * ct) / ry) }
                val l0 = local(sx, sy)
                val k = max(0.01, hypot(l0[0], l0[1]))
                return { x, y ->
                    val l = local(x, y)
                    val a = atan2(l[1], l[0])
                    val u = cos(a) * k * rx; val v = sin(a) * k * ry
                    doubleArrayOf(c[0] + u * ct - v * st, c[1] + u * st + v * ct)
                }
            }
            else -> {
                // Perspective: the direction is chosen once the pen has gone a little way.
                var dir: DoubleArray? = null
                val choices = ArrayList<DoubleArray>()
                for (p in pts) choices.add(p)
                return { x, y ->
                    val mx = x - sx; val my = y - sy
                    var d = dir
                    if (d == null && hypot(mx, my) > 10) {
                        // The vanishing point (or the upright) whose line from the start runs most nearly as the pen moves.
                        var best = Double.MAX_VALUE
                        val cands = ArrayList<DoubleArray>()
                        for (p in choices) {
                            val vx = p[0] - sx; val vy = p[1] - sy
                            val l = max(1e-9, hypot(vx, vy))
                            cands.add(doubleArrayOf(vx / l, vy / l))
                        }
                        if (choices.size < 3) cands.add(doubleArrayOf(0.0, 1.0))
                        val ml = hypot(mx, my)
                        for (cd in cands) {
                            val cosA = abs((mx * cd[0] + my * cd[1]) / ml)
                            val e = 1 - cosA
                            if (e < best) { best = e; d = cd }
                        }
                        dir = d
                    }
                    if (d == null) doubleArrayOf(x, y) else {
                        val t = mx * d[0] + my * d[1]
                        doubleArrayOf(sx + d[0] * t, sy + d[1] * t)
                    }
                }
            }
        }
    }

    companion object {
        val KINDS = listOf("line" to "直线尺", "circle" to "圆形尺", "ellipse" to "椭圆尺", "perspective1" to "一点透视", "perspective2" to "两点透视", "perspective3" to "三点透视")

        /** A ruler of [kind] laid out sensibly on a [w] × [h] canvas. */
        fun default(kind: String, w: Int, h: Int): Ruler {
            val cx = w / 2.0; val cy = h / 2.0; val s = min(w, h).toDouble()
            return when (kind) {
                "line" -> Ruler("line", listOf(doubleArrayOf(cx - s * 0.3, cy), doubleArrayOf(cx + s * 0.3, cy)))
                "circle" -> Ruler("circle", listOf(doubleArrayOf(cx, cy)))
                "ellipse" -> Ruler("ellipse", listOf(doubleArrayOf(cx, cy), doubleArrayOf(cx + s * 0.3, cy), doubleArrayOf(cx, cy + s * 0.15)))
                "perspective1" -> Ruler("perspective", listOf(doubleArrayOf(cx, cy * 0.8)))
                "perspective2" -> Ruler("perspective", listOf(doubleArrayOf(-w * 0.2, cy * 0.8), doubleArrayOf(w * 1.2, cy * 0.8)))
                else -> Ruler("perspective", listOf(doubleArrayOf(-w * 0.2, cy * 0.7), doubleArrayOf(w * 1.2, cy * 0.7), doubleArrayOf(cx, h * 2.2)))
            }
        }
    }
}

/**
 * Quick shape: a stroke held still at its end becomes the shape it was meant to be: a straight
 * line, a circle, an ellipse, a rectangle, or a few straight sides.
 */
object QuickShape {
    class Result(val kind: String, val pts: List<Sample>)

    fun fit(samples: List<Sample>): Result? {
        if (samples.size < 4) return null
        val xs = samples.map { it.x }; val ys = samples.map { it.y }
        val p = samples.map { it.p }.average().coerceIn(0.15, 1.0)
        val first = samples.first(); val last = samples.last()
        val span = hypot(xs.max() - xs.min(), ys.max() - ys.min())
        if (span < 8) return null
        val chord = hypot(last.x - first.x, last.y - first.y)
        var length = 0.0
        for (i in 1 until samples.size) length += hypot(samples[i].x - samples[i - 1].x, samples[i].y - samples[i - 1].y)
        // A line: nothing strays far from the straight way between the ends.
        if (chord > 0.85 * length) return Result("line", line(first.x, first.y, last.x, last.y, p))
        val closed = chord < 0.18 * span || chord < 0.12 * length
        val corners = simplify(samples.map { doubleArrayOf(it.x, it.y) }, span * 0.06)
        if (closed) {
            val cx = xs.average(); val cy = ys.average()
            val rs = samples.map { hypot(it.x - cx, it.y - cy) }
            val rm = rs.average()
            val spread = sqrt(rs.map { (it - rm) * (it - rm) }.average()) / rm
            // Four sides with corners near right angles: a rectangle (turned as it was drawn).
            val poly = if (corners.size > 2 && hypot(corners.first()[0] - corners.last()[0], corners.first()[1] - corners.last()[1]) < span * 0.2) corners.dropLast(1) else corners
            if (poly.size == 4 && spread > 0.08) {
                val pts = poly + listOf(poly[0])
                return Result("rectangle", polyline(pts, p))
            }
            if (poly.size == 3 && spread > 0.12) return Result("triangle", polyline(poly + listOf(poly[0]), p))
            if (spread < 0.09) return Result("circle", ellipse(cx, cy, rm, rm, 0.0, p))
            // An ellipse along the stroke's principal axes.
            var sxx = 0.0; var syy = 0.0; var sxy = 0.0
            for (s in samples) { val dx = s.x - cx; val dy = s.y - cy; sxx += dx * dx; syy += dy * dy; sxy += dx * dy }
            val th = 0.5 * atan2(2 * sxy, sxx - syy)
            var a = 0.0; var b = 0.0
            for (s in samples) {
                val dx = s.x - cx; val dy = s.y - cy
                a = max(a, abs(dx * cos(th) + dy * sin(th)))
                b = max(b, abs(-dx * sin(th) + dy * cos(th)))
            }
            return Result("ellipse", ellipse(cx, cy, a * 0.97, b * 0.97, th, p))
        }
        if (corners.size in 3..6) return Result("polyline", polyline(corners, p))
        return null
    }

    private fun line(x0: Double, y0: Double, x1: Double, y1: Double, p: Double): List<Sample> {
        val n = max(2, (hypot(x1 - x0, y1 - y0) / 3).toInt())
        return (0..n).map { val t = it.toDouble() / n; Sample(x0 + (x1 - x0) * t, y0 + (y1 - y0) * t, p) }
    }

    private fun polyline(pts: List<DoubleArray>, p: Double): List<Sample> {
        val out = ArrayList<Sample>()
        for (i in 1 until pts.size) {
            val seg = line(pts[i - 1][0], pts[i - 1][1], pts[i][0], pts[i][1], p)
            out.addAll(if (i == 1) seg else seg.drop(1))
        }
        return out
    }

    private fun ellipse(cx: Double, cy: Double, a: Double, b: Double, th: Double, p: Double): List<Sample> {
        val n = max(24, ((a + b) * Math.PI / 3).toInt())
        return (0..n).map { k ->
            val t = 2 * Math.PI * k / n
            val u = cos(t) * a; val v = sin(t) * b
            Sample(cx + u * cos(th) - v * sin(th), cy + u * sin(th) + v * cos(th), p)
        }
    }

    /** Ramer–Douglas–Peucker: the corners of a line drawn with straight sides. */
    fun simplify(pts: List<DoubleArray>, eps: Double): List<DoubleArray> {
        if (pts.size < 3) return pts
        val keep = BooleanArray(pts.size)
        keep[0] = true; keep[pts.size - 1] = true
        fun go(a: Int, b: Int) {
            var far = -1; var dist = 0.0
            val ax = pts[a][0]; val ay = pts[a][1]; val bx = pts[b][0]; val by = pts[b][1]
            val len = max(1e-9, hypot(bx - ax, by - ay))
            for (i in a + 1 until b) {
                val d = abs((bx - ax) * (ay - pts[i][1]) - (ax - pts[i][0]) * (by - ay)) / len
                if (d > dist) { dist = d; far = i }
            }
            if (far >= 0 && dist > eps) { keep[far] = true; go(a, far); go(far, b) }
        }
        // A closed loop: split it at its farthest point from the start, so that both halves have corners.
        var mid = 0; var md = 0.0
        for (i in pts.indices) { val d = hypot(pts[i][0] - pts[0][0], pts[i][1] - pts[0][1]); if (d > md) { md = d; mid = i } }
        if (mid in 1 until pts.size - 1 && hypot(pts.last()[0] - pts[0][0], pts.last()[1] - pts[0][1]) < md * 0.3) {
            keep[mid] = true; go(0, mid); go(mid, pts.size - 1)
        } else go(0, pts.size - 1)
        return pts.filterIndexed { i, _ -> keep[i] }
    }
}
