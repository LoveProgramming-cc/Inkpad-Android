package io.github.inkpad.core.paint

import kotlin.math.cos
import kotlin.math.sin

/**
 * Symmetric painting: every dab is laid again at its mirror images.
 *
 * "vertical": mirrored across a vertical line (left and right alike); "horizontal": across a
 * horizontal one; "quad": both; "radial": [count] copies turned about the centre; "kaleido":
 * radial with each copy mirrored as well. The axis passes through ([cx], [cy]) at [angle] degrees.
 */
data class Symmetry(
    val kind: String = "vertical",
    val cx: Double,
    val cy: Double,
    val angle: Double = 0.0,
    val count: Int = 6,
) {
    /** An affine map (a, b, c, d, e, f): x' = a x + c y + e, y' = b x + d y + f; and whether it mirrors. */
    class Map(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
        val mirrors get() = a * d - b * c < 0
        fun x(x: Double, y: Double) = a * x + c * y + e
        fun y(x: Double, y: Double) = b * x + d * y + f
        /** A direction (degrees) after the map. */
        fun angle(deg: Double): Double {
            val r = Math.toRadians(deg)
            val dx = a * cos(r) + c * sin(r)
            val dy = b * cos(r) + d * sin(r)
            return Math.toDegrees(Math.atan2(dy, dx))
        }
    }

    /** Every copy of a dab, the dab itself first. */
    fun maps(): List<Map> {
        val out = ArrayList<Map>()
        out.add(Map(1.0, 0.0, 0.0, 1.0, 0.0, 0.0))
        val th = Math.toRadians(angle)
        when (kind) {
            "vertical" -> out.add(mirror(th + Math.PI / 2))
            "horizontal" -> out.add(mirror(th))
            "quad" -> {
                out.add(mirror(th + Math.PI / 2))
                out.add(mirror(th))
                out.add(rotation(Math.PI))
            }
            "radial", "kaleido" -> {
                val n = count.coerceIn(2, 32)
                for (k in 1 until n) out.add(rotation(2 * Math.PI * k / n))
                if (kind == "kaleido") {
                    val m = mirror(th + Math.PI / 2)
                    for (k in 0 until n) out.add(compose(rotation(2 * Math.PI * k / n), m))
                }
            }
        }
        return out
    }

    /** Mirror across the line through the centre at angle [t] (radians). */
    private fun mirror(t: Double): Map {
        val c2 = cos(2 * t); val s2 = sin(2 * t)
        return about(c2, s2, s2, -c2)
    }

    private fun rotation(t: Double): Map = about(cos(t), sin(t), -sin(t), cos(t))

    /** The linear map (a b; c d) taken about the centre. */
    private fun about(a: Double, b: Double, c: Double, d: Double) =
        Map(a, b, c, d, cx - (a * cx + c * cy), cy - (b * cx + d * cy))

    private fun compose(p: Map, q: Map) = Map(
        p.a * q.a + p.c * q.b, p.b * q.a + p.d * q.b,
        p.a * q.c + p.c * q.d, p.b * q.c + p.d * q.d,
        p.a * q.e + p.c * q.f + p.e, p.b * q.e + p.d * q.f + p.f)

    /** The axis lines to show, as segments (x0, y0, x1, y1) of length [len] through the centre. */
    fun guides(len: Double): List<DoubleArray> {
        val th = Math.toRadians(angle)
        fun line(t: Double) = doubleArrayOf(cx - cos(t) * len, cy - sin(t) * len, cx + cos(t) * len, cy + sin(t) * len)
        return when (kind) {
            "vertical" -> listOf(line(th + Math.PI / 2))
            "horizontal" -> listOf(line(th))
            "quad" -> listOf(line(th), line(th + Math.PI / 2))
            else -> {
                // Radial: the edges of the n turned copies. Kaleidoscope: its mirrors too, twice as many.
                val n = count.coerceIn(2, 32) * (if (kind == "kaleido") 2 else 1)
                (0 until n).map { k ->
                    val t = th - Math.PI / 2 + 2 * Math.PI * k / n
                    doubleArrayOf(cx, cy, cx + cos(t) * len, cy + sin(t) * len)
                }
            }
        }
    }

    companion object {
        val KINDS = listOf("vertical" to "左右对称", "horizontal" to "上下对称", "quad" to "四向对称", "radial" to "旋转对称", "kaleido" to "万花筒")
        /** What each kind does, in a line. */
        val NOTES = mapOf(
            "vertical" to "画一边，另一边镜像出现",
            "horizontal" to "画上面，下面镜像出现",
            "quad" to "上下左右四份都镜像",
            "radial" to "绕中心转着复制，每份方向相同（像风车）",
            "kaleido" to "绕中心复制，相邻两份互为镜像（像雪花）",
        )
    }
}
