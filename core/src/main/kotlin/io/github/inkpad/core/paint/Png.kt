package io.github.inkpad.core.paint

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater

// PNG written and read without the platform, so that tiles are the same bytes on every device and
// the core can be tested on a plain JVM. Pixels in memory are premultiplied ARGB ints; a PNG holds
// straight (not premultiplied) RGBA, 8 bits a channel.

object Png {
    private val SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    /** [w] × [h] premultiplied ARGB pixels as an RGBA PNG. */
    fun encode(px: IntArray, w: Int, h: Int, level: Int = 6): ByteArray {
        val raw = ByteArray((w * 4 + 1) * h)
        var o = 0
        val row = ByteArray(w * 4)
        val prev = ByteArray(w * 4)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = px[y * w + x]
                val a = c ushr 24
                val i = x * 4
                if (a == 0) {
                    row[i] = 0; row[i + 1] = 0; row[i + 2] = 0; row[i + 3] = 0
                } else {
                    row[i] = unpremul((c shr 16) and 255, a).toByte()
                    row[i + 1] = unpremul((c shr 8) and 255, a).toByte()
                    row[i + 2] = unpremul(c and 255, a).toByte()
                    row[i + 3] = a.toByte()
                }
            }
            // Filter "up": painted tiles are smooth from row to row, and it costs nothing to undo.
            raw[o++] = 2
            for (i in row.indices) raw[o++] = (row[i] - prev[i]).toByte()
            System.arraycopy(row, 0, prev, 0, row.size)
        }
        val out = ByteArrayOutputStream(raw.size / 4 + 64)
        out.write(SIGNATURE)
        val ihdr = ByteArray(13)
        put32(ihdr, 0, w)
        put32(ihdr, 4, h)
        ihdr[8] = 8; ihdr[9] = 6; ihdr[10] = 0; ihdr[11] = 0; ihdr[12] = 0
        chunk(out, "IHDR", ihdr)
        val d = Deflater(level)
        d.setInput(raw)
        d.finish()
        val z = ByteArrayOutputStream(raw.size / 4 + 64)
        val buf = ByteArray(1 shl 16)
        while (!d.finished()) {
            val n = d.deflate(buf)
            z.write(buf, 0, n)
        }
        d.end()
        chunk(out, "IDAT", z.toByteArray())
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    class Decoded(val w: Int, val h: Int, val px: IntArray)

    /** Any 8-bit, non-interlaced PNG (grey, RGB, palette, with or without alpha) as premultiplied ARGB. */
    fun decode(bytes: ByteArray): Decoded {
        require(bytes.size > 8 && (0 until 8).all { bytes[it] == SIGNATURE[it] }) { "not a PNG" }
        var at = 8
        var w = 0; var h = 0; var depth = 0; var type = 0; var interlace = 0
        val idat = ByteArrayOutputStream()
        var palette: ByteArray? = null
        var trns: ByteArray? = null
        while (at + 8 <= bytes.size) {
            val len = get32(bytes, at)
            val name = String(bytes, at + 4, 4, Charsets.ISO_8859_1)
            val data = at + 8
            when (name) {
                "IHDR" -> {
                    w = get32(bytes, data); h = get32(bytes, data + 4)
                    depth = bytes[data + 8].toInt() and 255; type = bytes[data + 9].toInt() and 255
                    interlace = bytes[data + 12].toInt() and 255
                }
                "PLTE" -> palette = bytes.copyOfRange(data, data + len)
                "tRNS" -> trns = bytes.copyOfRange(data, data + len)
                "IDAT" -> idat.write(bytes, data, len)
                "IEND" -> break
            }
            at = data + len + 4
        }
        require(depth == 8 && interlace == 0) { "unsupported PNG ($depth bits, interlace $interlace)" }
        val channels = when (type) { 0 -> 1; 2 -> 3; 3 -> 1; 4 -> 2; 6 -> 4; else -> error("PNG colour type $type") }
        val stride = w * channels
        val raw = ByteArray((stride + 1) * h)
        val inf = Inflater()
        inf.setInput(idat.toByteArray())
        var got = 0
        while (got < raw.size && !inf.finished()) {
            val n = inf.inflate(raw, got, raw.size - got)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            got += n
        }
        inf.end()
        val cur = ByteArray(stride)
        val prev = ByteArray(stride)
        val px = IntArray(w * h)
        for (y in 0 until h) {
            val base = y * (stride + 1)
            val filter = raw[base].toInt()
            for (i in 0 until stride) {
                val x = raw[base + 1 + i].toInt() and 255
                val a = if (i >= channels) cur[i - channels].toInt() and 255 else 0
                val b = prev[i].toInt() and 255
                val c = if (i >= channels) prev[i - channels].toInt() and 255 else 0
                val v = when (filter) {
                    0 -> x
                    1 -> x + a
                    2 -> x + b
                    3 -> x + ((a + b) shr 1)
                    4 -> x + paeth(a, b, c)
                    else -> x
                }
                cur[i] = v.toByte()
            }
            for (x in 0 until w) {
                var r: Int; var g: Int; var bl: Int; var al: Int
                val i = x * channels
                when (type) {
                    0 -> { r = cur[i].toInt() and 255; g = r; bl = r; al = 255
                        if (trns != null && trns.size >= 2 && ((trns[1].toInt() and 255) == r)) al = 0 }
                    2 -> { r = cur[i].toInt() and 255; g = cur[i + 1].toInt() and 255; bl = cur[i + 2].toInt() and 255; al = 255 }
                    3 -> { val k = cur[i].toInt() and 255; val p = palette!!
                        r = p[k * 3].toInt() and 255; g = p[k * 3 + 1].toInt() and 255; bl = p[k * 3 + 2].toInt() and 255
                        al = if (trns != null && k < trns.size) trns[k].toInt() and 255 else 255 }
                    4 -> { r = cur[i].toInt() and 255; g = r; bl = r; al = cur[i + 1].toInt() and 255 }
                    else -> { r = cur[i].toInt() and 255; g = cur[i + 1].toInt() and 255; bl = cur[i + 2].toInt() and 255; al = cur[i + 3].toInt() and 255 }
                }
                px[y * w + x] = if (al == 0) 0 else (al shl 24) or (premul(r, al) shl 16) or (premul(g, al) shl 8) or premul(bl, al)
            }
            System.arraycopy(cur, 0, prev, 0, stride)
        }
        return Decoded(w, h, px)
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = kotlin.math.abs(p - a); val pb = kotlin.math.abs(p - b); val pc = kotlin.math.abs(p - c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }

    private fun chunk(out: ByteArrayOutputStream, name: String, data: ByteArray) {
        val head = ByteArray(8)
        put32(head, 0, data.size)
        val n = name.toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(n, 0, head, 4, 4)
        out.write(head)
        out.write(data)
        val crc = CRC32()
        crc.update(n)
        crc.update(data)
        val tail = ByteArray(4)
        put32(tail, 0, crc.value.toInt())
        out.write(tail)
    }

    private fun put32(b: ByteArray, at: Int, v: Int) {
        b[at] = (v ushr 24).toByte(); b[at + 1] = (v ushr 16).toByte(); b[at + 2] = (v ushr 8).toByte(); b[at + 3] = v.toByte()
    }

    private fun get32(b: ByteArray, at: Int) =
        ((b[at].toInt() and 255) shl 24) or ((b[at + 1].toInt() and 255) shl 16) or ((b[at + 2].toInt() and 255) shl 8) or (b[at + 3].toInt() and 255)
}

/** v × a / 255, rounded. */
fun premul(v: Int, a: Int): Int {
    val t = v * a + 128
    return (t + (t shr 8)) shr 8
}

/** The straight value of a premultiplied channel [v] at alpha [a] (a > 0). */
fun unpremul(v: Int, a: Int): Int = minOf(255, (v * 255 + a / 2) / a)
