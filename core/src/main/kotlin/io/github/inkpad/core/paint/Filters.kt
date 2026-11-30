package io.github.inkpad.core.paint

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Adjustments of a layer: each works on the layer's pixels and is laid back within the selection
 * (fully where it is selected, partly at its soft edge).
 */
object Filters {
    val LIST = listOf("blur" to "高斯模糊", "sharpen" to "锐化", "hsb" to "色相 / 饱和度 / 亮度", "curves" to "曲线",
        "balance" to "色彩平衡", "invert" to "反相", "gray" to "去色", "noise" to "杂色")

    /** The layer's tiles with [fn] applied to its pixels (a whole-canvas array, straight in, straight out). */
    fun apply(tiles: Map<Long, Tile>, w: Int, h: Int, selection: Selection?, fn: (IntArray) -> IntArray): Map<Long, Tile> {
        val before = layerPixels(tiles, w, h)
        val after = fn(before.copyOf())
        if (selection != null) {
            for (i in after.indices) {
                val m = selection.value(i % w, i / w)
                if (m >= 255) continue
                after[i] = if (m == 0) before[i] else lerpPixel(before[i], after[i], m)
            }
        }
        return tilesOf(after, w, h, tiles)
    }

    private fun lerpPixel(a: Int, b: Int, m: Int): Int {
        var out = 0
        for (s in intArrayOf(24, 16, 8, 0)) {
            val x = (a ushr s) and 255; val y = (b ushr s) and 255
            out = out or ((x + (y - x) * m / 255) shl s)
        }
        return out
    }

    /** A gaussian blur of [radius] pixels (three box blurs), premultiplied so edges do not darken. */
    fun blur(px: IntArray, w: Int, h: Int, radius: Double): IntArray {
        if (radius < 0.5) return px
        // Box sizes for three passes approximating a gaussian of this sigma.
        val sigma = radius / 2
        val n = 3
        val wIdeal = Math.sqrt(12 * sigma * sigma / n + 1)
        var wl = wIdeal.toInt(); if (wl % 2 == 0) wl--
        val wu = wl + 2
        val mIdeal = (12 * sigma * sigma - n * wl * wl - 4 * n * wl - 3 * n) / (-4 * wl - 4)
        val m = mIdeal.roundToInt()
        var cur = px
        for (i in 0 until n) {
            val r = ((if (i < m) wl else wu) - 1) / 2
            cur = box(cur, w, h, r, true)
            cur = box(cur, w, h, r, false)
        }
        return cur
    }

    private fun box(src: IntArray, w: Int, h: Int, r: Int, across: Boolean): IntArray {
        if (r <= 0) return src
        val out = IntArray(src.size)
        val len = if (across) w else h
        val lines = if (across) h else w
        val acc = IntArray(4)
        val span = 2 * r + 1
        for (l in 0 until lines) {
            fun at(i: Int): Int {
                val k = i.coerceIn(0, len - 1)
                return if (across) src[l * w + k] else src[k * w + l]
            }
            acc.fill(0)
            for (i in -r..r) { val c = at(i); acc[0] += c ushr 24; acc[1] += (c shr 16) and 255; acc[2] += (c shr 8) and 255; acc[3] += c and 255 }
            for (i in 0 until len) {
                val v = ((acc[0] / span) shl 24) or ((acc[1] / span) shl 16) or ((acc[2] / span) shl 8) or (acc[3] / span)
                if (across) out[l * w + i] = v else out[i * w + l] = v
                val a = at(i + r + 1); val b = at(i - r)
                acc[0] += (a ushr 24) - (b ushr 24); acc[1] += ((a shr 16) and 255) - ((b shr 16) and 255)
                acc[2] += ((a shr 8) and 255) - ((b shr 8) and 255); acc[3] += (a and 255) - (b and 255)
            }
        }
        return out
    }

    /** Unsharp mask: the difference from a blurred copy, added back [amount] times. */
    fun sharpen(px: IntArray, w: Int, h: Int, radius: Double, amount: Double): IntArray {
        val soft = blur(px, w, h, radius)
        return IntArray(px.size) { i ->
            val c = px[i]; val s = soft[i]
            val a = c ushr 24
            if (a == 0) 0 else {
                fun ch(sh: Int) = (((c shr sh) and 255) + (((c shr sh) and 255) - ((s shr sh) and 255)) * amount).roundToInt().coerceIn(0, a)
                (a shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
            }
        }
    }

    /** Each pixel's straight colour through [fn] (r, g, b in 0..1, in place), its alpha kept. */
    inline fun map(px: IntArray, fn: (DoubleArray) -> Unit): IntArray {
        val c = DoubleArray(3)
        for (i in px.indices) {
            val p = px[i]
            val a = p ushr 24
            if (a == 0) continue
            c[0] = unpremul((p shr 16) and 255, a) / 255.0; c[1] = unpremul((p shr 8) and 255, a) / 255.0; c[2] = unpremul(p and 255, a) / 255.0
            fn(c)
            px[i] = argb((c[0] * 255 + 0.5).toInt().coerceIn(0, 255), (c[1] * 255 + 0.5).toInt().coerceIn(0, 255), (c[2] * 255 + 0.5).toInt().coerceIn(0, 255), a)
        }
        return px
    }

    /** Hue turned by [hue] degrees; saturation and brightness moved by -1..1. */
    fun hsb(px: IntArray, hue: Double, sat: Double, bright: Double): IntArray = map(px) { c ->
        val hsv = Colors.toHsv(c[0], c[1], c[2])
        hsv[0] = ((hsv[0] + hue) % 360 + 360) % 360
        hsv[1] = if (sat >= 0) hsv[1] + (1 - hsv[1]) * sat else hsv[1] * (1 + sat)
        hsv[2] = if (bright >= 0) hsv[2] + (1 - hsv[2]) * bright else hsv[2] * (1 + bright)
        val rgb = Colors.fromHsv(hsv[0], hsv[1].coerceIn(0.0, 1.0), hsv[2].coerceIn(0.0, 1.0))
        c[0] = rgb[0]; c[1] = rgb[1]; c[2] = rgb[2]
    }

    /** A curve through [points] (x, y pairs in 0..1, x increasing) as a table of 256 values. */
    fun curveTable(points: List<DoubleArray>): IntArray {
        val pts = (listOf(doubleArrayOf(0.0, points.firstOrNull()?.get(1) ?: 0.0).takeIf { (points.firstOrNull()?.get(0) ?: 1.0) > 0 })
            .filterNotNull() + points.sortedBy { it[0] } +
            listOfNotNull(doubleArrayOf(1.0, points.lastOrNull()?.get(1) ?: 1.0).takeIf { (points.lastOrNull()?.get(0) ?: 0.0) < 1 }))
        val n = pts.size
        // A monotone cubic (Fritsch–Carlson): no overshoot between the points.
        val xs = DoubleArray(n) { pts[it][0] }; val ys = DoubleArray(n) { pts[it][1] }
        val d = DoubleArray(n - 1) { (ys[it + 1] - ys[it]) / max(1e-9, xs[it + 1] - xs[it]) }
        val m = DoubleArray(n) { i -> if (i == 0) d[0] else if (i == n - 1) d[n - 2] else if (d[i - 1] * d[i] <= 0) 0.0 else (d[i - 1] + d[i]) / 2 }
        for (i in 0 until n - 1) {
            if (d[i] == 0.0) { m[i] = 0.0; m[i + 1] = 0.0; continue }
            val a = m[i] / d[i]; val b = m[i + 1] / d[i]
            val s = a * a + b * b
            if (s > 9) { val t = 3 / Math.sqrt(s); m[i] = t * a * d[i]; m[i + 1] = t * b * d[i] }
        }
        return IntArray(256) { v ->
            val x = v / 255.0
            var k = 0
            while (k < n - 2 && x > xs[k + 1]) k++
            val hh = max(1e-9, xs[k + 1] - xs[k])
            val t = ((x - xs[k]) / hh).coerceIn(0.0, 1.0)
            val t2 = t * t; val t3 = t2 * t
            val y = (2 * t3 - 3 * t2 + 1) * ys[k] + (t3 - 2 * t2 + t) * hh * m[k] + (-2 * t3 + 3 * t2) * ys[k + 1] + (t3 - t2) * hh * m[k + 1]
            (y * 255 + 0.5).toInt().coerceIn(0, 255)
        }
    }

    /** Curves: [all] for every channel, then [r], [g], [b] for each (null: straight). */
    fun curves(px: IntArray, all: IntArray?, r: IntArray? = null, g: IntArray? = null, b: IntArray? = null): IntArray = map(px) { c ->
        for ((i, t) in listOf(r, g, b).withIndex()) {
            var v = (c[i] * 255 + 0.5).toInt().coerceIn(0, 255)
            if (all != null) v = all[v]
            if (t != null) v = t[v]
            c[i] = v / 255.0
        }
    }

    /** Colour balance: shifts toward red, green and blue (-1..1 each) in the shadows, midtones and highlights. */
    fun balance(px: IntArray, shadows: DoubleArray, mids: DoubleArray, highs: DoubleArray): IntArray = map(px) { c ->
        val l = (max(c[0], max(c[1], c[2])) + min(c[0], min(c[1], c[2]))) / 2
        val ws = ((0.5 - l) * 2).coerceIn(0.0, 1.0)
        val wh = ((l - 0.5) * 2).coerceIn(0.0, 1.0)
        val wm = 1 - ws - wh
        for (i in 0..2) c[i] = (c[i] + 0.3 * (shadows[i] * ws + mids[i] * wm + highs[i] * wh)).coerceIn(0.0, 1.0)
    }

    fun invert(px: IntArray): IntArray = map(px) { c -> c[0] = 1 - c[0]; c[1] = 1 - c[1]; c[2] = 1 - c[2] }

    fun gray(px: IntArray): IntArray = map(px) { c -> val y = 0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2]; c[0] = y; c[1] = y; c[2] = y }

    fun noise(px: IntArray, w: Int, amount: Double): IntArray {
        var i = 0
        return map(px) { c ->
            val n = (Noise.value((i % w) * 0.9 + 0.31, (i / w) * 0.9 + 0.17) - 0.5) * amount
            i++
            c[0] += n; c[1] += n; c[2] += n
        }
    }
}

/** Colour conversions for the palette. Hue in degrees, the rest 0..1. */
object Colors {
    fun toHsv(r: Double, g: Double, b: Double): DoubleArray {
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
        val d = mx - mn
        val hue = when {
            d < 1e-9 -> 0.0
            mx == r -> 60 * (((g - b) / d) % 6)
            mx == g -> 60 * ((b - r) / d + 2)
            else -> 60 * ((r - g) / d + 4)
        }
        return doubleArrayOf((hue + 360) % 360, if (mx <= 0) 0.0 else d / mx, mx)
    }

    fun fromHsv(h: Double, s: Double, v: Double): DoubleArray {
        val c = v * s
        val hp = ((h % 360 + 360) % 360) / 60
        val x = c * (1 - kotlin.math.abs(hp % 2 - 1))
        val (r, g, b) = when (hp.toInt()) {
            0 -> Triple(c, x, 0.0); 1 -> Triple(x, c, 0.0); 2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c); 4 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x)
        }
        val m = v - c
        return doubleArrayOf(r + m, g + m, b + m)
    }

    fun hex(c: DoubleArray): String = "#%02X%02X%02X".format((c[0] * 255 + 0.5).toInt(), (c[1] * 255 + 0.5).toInt(), (c[2] * 255 + 0.5).toInt())

    fun parseHex(s: String): DoubleArray? {
        val t = s.trim().removePrefix("#")
        if (t.length != 6 || !t.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        val v = t.toInt(16)
        return doubleArrayOf(((v shr 16) and 255) / 255.0, ((v shr 8) and 255) / 255.0, (v and 255) / 255.0)
    }
}
