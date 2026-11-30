package io.github.inkpad.core.paint

import io.github.inkpad.core.tr
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream

/**
 * A painting as a Photoshop file, layers and all: names, opacity, blend modes, clipping and hidden
 * layers come across; the paper (unless the canvas is transparent) becomes a layer at the bottom.
 * Channels are packed with PackBits, as Photoshop writes them.
 */
object Psd {
    fun write(doc: PaintDocument, out: OutputStream) = write(doc.layers, doc.w, doc.h, if (doc.transparent) 0 else doc.paperPixel, doc.texture, out)

    fun write(layers: List<Layer>, w: Int, h: Int, paper: Int, texture: PaperTexture?, out: OutputStream) {
        val o = DataOutputStream(out.buffered(1 shl 16))
        o.writeBytes("8BPS"); o.writeShort(1); o.write(ByteArray(6))
        o.writeShort(3); o.writeInt(h); o.writeInt(w); o.writeShort(8); o.writeShort(3)
        o.writeInt(0)   // colour mode data
        o.writeInt(0)   // image resources

        class Rec(val name: String, val px: IntArray?, val opacity: Double, val blend: String, val clip: Boolean, val visible: Boolean,
                  val box: IntArray)
        val recs = ArrayList<Rec>()
        if (paper != 0) {
            val px = IntArray(w * h)
            if (texture == null) java.util.Arrays.fill(px, paper) else for (y in 0 until h) for (x in 0 until w) px[y * w + x] = texture.apply(paper, x, y)
            recs.add(Rec(tr("背景"), px, 1.0, "norm", false, true, intArrayOf(0, 0, w, h)))
        }
        for (l in layers) {
            val box = contentBox(l, w, h)
            recs.add(Rec(l.name, if (box == null) null else layerPixels(l.tiles, w, h), l.opacity, l.blend.psd, l.clip, l.visible,
                box ?: intArrayOf(0, 0, 0, 0)))
        }

        // Each layer's channels, packed: alpha (-1), then red, green, blue.
        val packed = recs.map { r ->
            val bw = r.box[2] - r.box[0]; val bh = r.box[3] - r.box[1]
            (0 until 4).map { c ->
                if (bw <= 0 || bh <= 0 || r.px == null) byteArrayOf(0, 0) else channel(r.px, w, r.box, c)
            }
        }

        val info = ByteArrayOutputStream()
        val d = DataOutputStream(info)
        d.writeShort(recs.size)
        for ((i, r) in recs.withIndex()) {
            d.writeInt(r.box[1]); d.writeInt(r.box[0]); d.writeInt(r.box[3]); d.writeInt(r.box[2])
            d.writeShort(4)
            for ((c, id) in intArrayOf(-1, 0, 1, 2).withIndex()) {
                d.writeShort(id)
                d.writeInt(packed[i][c].size)
            }
            d.writeBytes("8BIM"); d.writeBytes(r.blend)
            d.writeByte((r.opacity.coerceIn(0.0, 1.0) * 255 + 0.5).toInt())
            d.writeByte(if (r.clip) 1 else 0)
            d.writeByte(if (r.visible) 0 else 2)
            d.writeByte(0)
            val extra = ByteArrayOutputStream()
            val e = DataOutputStream(extra)
            e.writeInt(0)   // no layer mask
            e.writeInt(0)   // no blending ranges
            // The name: a Pascal string padded to 4, then the same in Unicode ('luni').
            val ascii = r.name.map { if (it.code in 32..126) it else '_' }.joinToString("").take(255).toByteArray(Charsets.ISO_8859_1)
            e.writeByte(ascii.size); e.write(ascii)
            var n = 1 + ascii.size
            while (n % 4 != 0) { e.writeByte(0); n++ }
            val uni = r.name.toByteArray(Charsets.UTF_16BE)
            var ulen = 4 + uni.size
            val pad = ulen % 2
            ulen += pad
            e.writeBytes("8BIM"); e.writeBytes("luni"); e.writeInt(ulen)
            e.writeInt(r.name.length); e.write(uni)
            if (pad == 1) e.writeByte(0)
            d.writeInt(extra.size()); d.write(extra.toByteArray())
        }
        for (ch in packed) for (b in ch) d.write(b)
        if (info.size() % 2 != 0) d.writeByte(0)

        o.writeInt(4 + info.size() + 4)   // the layer and mask section
        o.writeInt(info.size())
        info.writeTo(o)
        o.writeInt(0)                      // no global layer mask

        // The flattened picture, for readers that do not read layers.
        val flat = flatten(layers, w, h, if (paper == 0) argb(255, 255, 255) else paper, texture)
        val rows = ArrayList<ByteArray>()
        for (c in 1..3) for (y in 0 until h) {
            val row = ByteArray(w)
            val sh = 24 - 8 * c
            for (x in 0 until w) {
                val p = flat[y * w + x]
                val a = p ushr 24
                row[x] = (if (a == 0) 255 else unpremul((p shr sh) and 255, a)).toByte()
            }
            rows.add(packBits(row))
        }
        o.writeShort(1)
        for (r in rows) o.writeShort(r.size)
        for (r in rows) o.write(r)
        o.flush()
    }

    /** The box of the layer's tiles that hold paint, clipped to the canvas. */
    private fun contentBox(l: Layer, w: Int, h: Int): IntArray? {
        if (l.tiles.isEmpty()) return null
        var x0 = Int.MAX_VALUE; var y0 = Int.MAX_VALUE; var x1 = 0; var y1 = 0
        for (k in l.tiles.keys) {
            x0 = minOf(x0, tileX(k) * TILE); y0 = minOf(y0, tileY(k) * TILE)
            x1 = maxOf(x1, minOf(w, tileX(k) * TILE + TILE)); y1 = maxOf(y1, minOf(h, tileY(k) * TILE + TILE))
        }
        return if (x1 <= x0 || y1 <= y0) null else intArrayOf(x0, y0, x1, y1)
    }

    /** One channel of a layer's box (0 alpha, 1 red, 2 green, 3 blue), packed row by row. */
    private fun channel(px: IntArray, w: Int, box: IntArray, c: Int): ByteArray {
        val bw = box[2] - box[0]; val bh = box[3] - box[1]
        val rows = ArrayList<ByteArray>(bh)
        val row = ByteArray(bw)
        for (y in 0 until bh) {
            for (x in 0 until bw) {
                val p = px[(box[1] + y) * w + box[0] + x]
                val a = p ushr 24
                row[x] = when (c) {
                    0 -> a
                    else -> if (a == 0) 0 else unpremul((p shr (24 - 8 * c)) and 255, a)
                }.toByte()
            }
            rows.add(packBits(row))
        }
        val out = ByteArrayOutputStream()
        val d = DataOutputStream(out)
        d.writeShort(1)
        for (r in rows) d.writeShort(r.size)
        for (r in rows) d.write(r)
        return out.toByteArray()
    }

    /** PackBits: runs of a byte, and stretches of others, at most 128 at a time. */
    fun packBits(src: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(src.size / 4 + 16)
        var i = 0
        val n = src.size
        while (i < n) {
            var run = 1
            while (i + run < n && run < 128 && src[i + run] == src[i]) run++
            if (run >= 2) {
                out.write(257 - run)   // -(run - 1) as a byte
                out.write(src[i].toInt())
                i += run
                continue
            }
            var lit = 1
            while (i + lit < n && lit < 128) {
                if (i + lit + 1 < n && src[i + lit] == src[i + lit + 1]) break
                lit++
            }
            out.write(lit - 1)
            out.write(src, i, lit)
            i += lit
        }
        return out.toByteArray()
    }

    /** PackBits unpacked (for tests). */
    fun unpackBits(src: ByteArray, size: Int): ByteArray {
        val out = ByteArray(size)
        var i = 0; var o = 0
        while (i < src.size && o < size) {
            val n = src[i++].toInt()
            if (n >= 0) { System.arraycopy(src, i, out, o, n + 1); i += n + 1; o += n + 1 }
            else if (n != -128) { val v = src[i++]; repeat(1 - n) { out[o++] = v } }
        }
        return out
    }
}
