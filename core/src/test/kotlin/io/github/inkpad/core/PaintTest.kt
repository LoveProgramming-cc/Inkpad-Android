package io.github.inkpad.core

import io.github.inkpad.core.paint.Blend
import io.github.inkpad.core.paint.Brush
import io.github.inkpad.core.paint.Fill
import io.github.inkpad.core.paint.Filters
import io.github.inkpad.core.paint.Homography
import io.github.inkpad.core.paint.Layer
import io.github.inkpad.core.paint.Lifted
import io.github.inkpad.core.paint.PaintDocument
import io.github.inkpad.core.paint.Painter
import io.github.inkpad.core.paint.Png
import io.github.inkpad.core.paint.Psd
import io.github.inkpad.core.paint.QuickShape
import io.github.inkpad.core.paint.Sample
import io.github.inkpad.core.paint.Selection
import io.github.inkpad.core.paint.Surface
import io.github.inkpad.core.paint.Symmetry
import io.github.inkpad.core.paint.TILE
import io.github.inkpad.core.paint.argb
import io.github.inkpad.core.paint.blendPixel
import io.github.inkpad.core.paint.flatten
import io.github.inkpad.core.paint.layerPixels
import io.github.inkpad.core.paint.merge
import io.github.inkpad.core.paint.tileKey
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Paintings: their own format, merging, and what the brushes and the bucket do. */
class PaintTest {
    private val black = doubleArrayOf(0.0, 0.0, 0.0)
    private val red = doubleArrayOf(1.0, 0.0, 0.0)

    private fun paint(doc: PaintDocument, layer: Int, brush: Brush, color: DoubleArray, pts: List<Sample>, sym: Symmetry? = null): Layer {
        val l = doc.layers[layer]
        val s = Surface(doc.w, doc.h, l.tiles)
        val p = Painter(s, l.tiles, brush, color, sym, null, l.alphaLock)
        for (q in pts) p.add(q)
        p.finish()
        val next = l.with(tiles = s.commit())
        doc.setLayers(doc.layers.map { if (it === l) next else it }, s.touched())
        return next
    }

    private fun line(x0: Double, y0: Double, x1: Double, y1: Double, n: Int = 40) =
        (0..n).map { Sample(x0 + (x1 - x0) * it / n, y0 + (y1 - y0) * it / n, 1.0) }

    private fun tmp(): File = Files.createTempDirectory("paint").toFile()

    @Test
    fun deletedLayerSurvivesLargeHistory() {
        val file = File(tmp(), "Layers.inkpad")
        val painting = PaintDocument.create(32, 32)
        val kept = painting.layers.first()
        val removed = Layer(name = "Removed", z = 2.0, id = "01")
        val history = (0 until 20_000).map { "f$it" }.toSet()
        painting.setLayers(listOf(kept, removed))
        painting.gone.addAll(history)
        painting.save(file)
        val peer = PaintDocument.load(file)
        painting.setLayers(listOf(kept))
        painting.save()
        val reopened = PaintDocument.load(file)
        merge(reopened, peer)
        merge(peer, reopened)
        for (copy in listOf(reopened, peer)) {
            assertEquals(listOf(kept.id), copy.layers.map { it.id })
            assertTrue(copy.gone == history + removed.id)
        }
    }

    @Test
    fun pngKeepsEveryPixel() {
        val px = IntArray(37 * 23) { i -> argb((i * 7) and 255, (i * 13) and 255, (i * 3) and 255, if (i % 5 == 0) 0 else (i * 11) and 255) }
        val back = Png.decode(Png.encode(px, 37, 23))
        assertEquals(37, back.w)
        for (i in px.indices) {
            val a = px[i] ushr 24
            assertEquals(a, back.px[i] ushr 24)
            // Premultiplied values come back within rounding.
            for (s in intArrayOf(16, 8, 0)) assertTrue(abs(((px[i] shr s) and 255) - ((back.px[i] shr s) and 255)) <= 1)
        }
    }

    @Test
    fun aPaintingIsSavedAndReadBackAndNotebooksRefuseIt() {
        val dir = tmp()
        val doc = PaintDocument.create(600, 400)
        paint(doc, 0, Brush.preset("gpen"), red, line(20.0, 20.0, 500.0, 300.0))
        doc.setLayers(doc.layers + Layer(name = "线稿", z = 2.0, blend = Blend.MULTIPLY, opacity = 0.5, clip = true))
        val f = File(dir, "a.inkpad")
        doc.save(f)
        val back = PaintDocument.load(f)
        assertEquals(600, back.w)
        assertEquals(2, back.layers.size)
        assertEquals(Blend.MULTIPLY, back.layers[1].blend)
        assertTrue(back.layers[1].clip)
        assertEquals(doc.layers[0].tiles.keys, back.layers[0].tiles.keys)
        for (k in doc.layers[0].tiles.keys) assertTrue(doc.layers[0].tiles[k]!!.px.contentEquals(back.layers[0].tiles[k]!!.px))
        assertTrue(PaintDocument.isPaint(f))
        // A notebook reader will not take it, so it can never write it back without its layers.
        assertTrue(runCatching { Document.load(f) }.isFailure)
        // ...and a notebook is not a painting.
        val nb = File(dir, "n.inkpad")
        Document().save(nb)
        assertFalse(PaintDocument.isPaint(nb))
    }

    @Test
    fun aStrokeNeverDarkensPastItsOpacityWhereItCrossesItself() {
        val doc = PaintDocument.create(200, 200)
        val marker = Brush.preset("marker").copy(size = 20.0, hardness = 1.0, sizePressure = 0.0)
        // Back and forth over the same place in one stroke.
        val pts = line(20.0, 100.0, 180.0, 100.0) + line(180.0, 100.0, 20.0, 100.0)
        val l = paint(doc, 0, marker, black, pts)
        val a = l.pixel(100, 100) ushr 24
        assertTrue(abs(a - (marker.opacity * 255).toInt()) <= 2, "alpha $a")
        // A second stroke does darken it.
        val l2 = paint(doc, 0, marker, black, line(100.0, 20.0, 100.0, 180.0))
        assertTrue((l2.pixel(100, 100) ushr 24) > a + 40)
    }

    @Test
    fun undoPutsBackTheLayerAsItWas() {
        val doc = PaintDocument.create(300, 300)
        paint(doc, 0, Brush.preset("pen"), black, line(10.0, 10.0, 290.0, 290.0))
        val after = doc.layers[0]
        paint(doc, 0, Brush.preset("eraser"), black, line(10.0, 290.0, 290.0, 10.0))
        assertTrue(doc.layers[0].pixel(150, 150) ushr 24 < 10)
        doc.undo()
        assertTrue(doc.layers[0] === after)
        doc.redo()
        assertTrue(doc.layers[0].pixel(150, 150) ushr 24 < 10)
    }

    @Test
    fun symmetryPaintsTheMirrorImageToo() {
        val doc = PaintDocument.create(400, 300)
        val l = paint(doc, 0, Brush.preset("pen").copy(size = 6.0), black, line(50.0, 100.0, 120.0, 200.0), Symmetry("vertical", 200.0, 150.0))
        assertTrue(l.pixel(85, 150) ushr 24 > 200)
        assertTrue(l.pixel(400 - 85 - 1, 150) ushr 24 > 200)
        val r = paint(doc, 0, Brush.preset("pen").copy(size = 6.0), red, line(200.0, 40.0, 200.0, 60.0), Symmetry("radial", 200.0, 150.0, count = 4))
        // Turned a quarter: the stroke above the centre appears to its right.
        assertTrue(r.pixel(200 + 100, 150) ushr 24 > 200)
    }

    @Test
    fun theBucketFillsInsideLinesWithAGapWithoutRunningOut() {
        val w = 120; val h = 120
        val px = IntArray(w * h) { argb(255, 255, 255) }
        // A square outline 3 pixels thick, with a 4 pixel gap in its right side.
        for (y in 20 until 100) for (x in 20 until 100) {
            val edge = x < 23 || x >= 97 || y < 23 || y >= 97
            val gap = x >= 97 && y in 58 until 62
            if (edge && !gap) px[y * w + x] = argb(0, 0, 0)
        }
        val sample = { x: Int, y: Int -> px[y * w + x] }
        val leaky = Fill.region(w, h, sample, 60, 60, 0.1, 0)
        assertTrue(leaky[5 * w + 5], "without closing, the colour runs out")
        val closed = Fill.region(w, h, sample, 60, 60, 0.1, 3)
        assertFalse(closed[5 * w + 5], "closed, it stays in")
        assertTrue(closed[60 * w + 60] && closed[24 * w + 24], "and reaches the lines")
        val cover = Fill.coverage(closed, w, h, 2)
        // Grown under the line, but not through it.
        assertTrue(cover[60 * w + 22] != 0.toByte())
        assertTrue(cover[60 * w + 10] == 0.toByte())
    }

    @Test
    fun aLayerPaintedOnTwoDevicesIsKeptTwiceAndTheOrderHolds() {
        val base = PaintDocument.create(256, 256)
        base.setLayers(base.layers + Layer(name = "上", z = 5.0))
        val dir = tmp()
        val f = File(dir, "p.inkpad")
        base.save(f)
        val a = PaintDocument.load(f)
        val b = PaintDocument.load(f)
        paint(a, 0, Brush.preset("pen"), red, line(10.0, 10.0, 200.0, 10.0))
        paint(b, 0, Brush.preset("pen"), black, line(10.0, 200.0, 200.0, 200.0))
        // One side also paints the top layer; the other leaves it.
        paint(a, 1, Brush.preset("pen"), black, line(10.0, 100.0, 200.0, 100.0))
        merge(b, a)
        assertEquals(3, b.layers.size)
        assertEquals("上", b.layers.last().name)
        assertTrue(b.layers.last().pixel(100, 100) ushr 24 > 200)
        // Both versions of the bottom layer are there, under the top one.
        val bottoms = b.layers.dropLast(1)
        assertTrue(bottoms.any { it.pixel(100, 10) ushr 24 > 200 } && bottoms.any { it.pixel(100, 200) ushr 24 > 200 })
        // Merging again changes nothing.
        assertEquals(0, merge(b, a))
    }

    @Test
    fun selectionKeepsPaintInside() {
        val doc = PaintDocument.create(200, 200)
        val l = doc.layers[0]
        val sel = Selection.polygon(200, 200, listOf(doubleArrayOf(0.0, 0.0), doubleArrayOf(100.0, 0.0), doubleArrayOf(100.0, 200.0), doubleArrayOf(0.0, 200.0)))
        val s = Surface(200, 200, l.tiles)
        val p = Painter(s, l.tiles, Brush.preset("pen").copy(size = 10.0), black, null, sel, false)
        for (q in line(20.0, 100.0, 180.0, 100.0)) p.add(q)
        p.finish()
        val t = s.commit()
        val nl = l.with(tiles = t)
        assertTrue(nl.pixel(50, 100) ushr 24 > 200)
        assertEquals(0, nl.pixel(150, 100) ushr 24)
    }

    @Test
    fun transformAndFiltersKeepWhatTheyShould() {
        val w = 64; val h = 64
        val px = IntArray(w * h)
        for (y in 10 until 20) for (x in 10 until 20) px[y * w + x] = argb(255, 0, 0)
        val tiles = io.github.inkpad.core.paint.tilesOf(px, w, h)
        val lifted = assertNotNull(Lifted.of(tiles, w, h, null))
        val moved = lifted.place(Homography.affine(15.0, 15.0, 30.0, 20.0, 1.0, 1.0, 0.0), w, h, smooth = false)
        assertEquals(0, moved[15 * w + 15] ushr 24)
        assertEquals(255, moved[35 * w + 45] ushr 24)
        val h2 = Homography.between(doubleArrayOf(0.0, 0.0, 10.0, 0.0, 10.0, 10.0, 0.0, 10.0), doubleArrayOf(5.0, 5.0, 25.0, 3.0, 30.0, 30.0, 2.0, 20.0))
        val inv = h2.inverse()
        assertTrue(abs(inv.x(h2.x(3.0, 7.0), h2.y(3.0, 7.0)) - 3.0) < 1e-6)
        // A straight curve changes nothing.
        val table = Filters.curveTable(listOf(doubleArrayOf(0.0, 0.0), doubleArrayOf(1.0, 1.0)))
        assertTrue((0..255).all { abs(table[it] - it) <= 1 })
        val blurred = Filters.blur(px.copyOf(), w, h, 4.0)
        assertTrue(blurred[15 * w + 21] ushr 24 > 0 && blurred[15 * w + 10] ushr 24 < 255)
        assertEquals(layerPixels(tiles, w, h).toList(), px.toList())
    }

    @Test
    fun quickShapeKnowsALineAndACircle() {
        val ln = QuickShape.fit((0..30).map { Sample(10.0 + it * 5 + (if (it % 2 == 0) 1.0 else -1.0), 50.0 + it * 0.3, 0.6) })
        assertEquals("line", ln?.kind)
        val circle = QuickShape.fit((0..60).map { val t = it / 60.0 * 2 * Math.PI; Sample(100 + 40 * Math.cos(t) + (it % 3) * 0.4, 100 + 40 * Math.sin(t), 0.5) })
        assertEquals("circle", circle?.kind)
    }

    @Test
    fun psdHasItsLayersAndPacksBits() {
        val raw = ByteArray(300) { (if (it < 120) 7 else it % 5).toByte() }
        assertTrue(Psd.unpackBits(Psd.packBits(raw), raw.size).contentEquals(raw))
        val doc = PaintDocument.create(300, 200)
        paint(doc, 0, Brush.preset("pen"), red, line(10.0, 10.0, 290.0, 190.0))
        doc.setLayers(doc.layers + Layer(name = "阴影", z = 2.0, blend = Blend.MULTIPLY))
        val out = ByteArrayOutputStream()
        Psd.write(doc, out)
        val b = out.toByteArray()
        assertEquals("8BPS", String(b, 0, 4, Charsets.ISO_8859_1))
        assertEquals(200, java.nio.ByteBuffer.wrap(b, 14, 4).int)
        assertEquals(300, java.nio.ByteBuffer.wrap(b, 18, 4).int)
        // Three layers: the paper and the two.
        val layerInfoAt = 26 + 4 + 4 + 4 + 4
        assertEquals(3, java.nio.ByteBuffer.wrap(b, layerInfoAt, 2).short.toInt())
    }

    @Test
    fun blendModesWorkOnPremultipliedPixels() {
        val white = argb(255, 255, 255)
        val half = argb(128, 128, 128)
        assertEquals(half and 0xffffff, blendPixel(white, half, 256, Blend.MULTIPLY) and 0xffffff)
        assertEquals(argb(255, 255, 255), blendPixel(half, white, 256, Blend.SCREEN))
        // A clipping layer shows only over its base.
        val base = Layer(name = "b", tiles = mapOf(tileKey(0, 0) to io.github.inkpad.core.paint.Tile(IntArray(TILE * TILE) { if (it < TILE * 10) argb(0, 0, 255) else 0 })))
        val clip = Layer(name = "c", clip = true, z = 1.0, tiles = mapOf(tileKey(0, 0) to io.github.inkpad.core.paint.Tile(IntArray(TILE * TILE) { argb(255, 0, 0) })))
        val flat = flatten(listOf(base, clip), 50, 50, 0)
        assertEquals(argb(255, 0, 0), flat[5 * 50 + 5])
        assertEquals(0, flat[30 * 50 + 5])
    }

    /** The stroke eraser takes a stroke away by painting the later ones again: every brush must come out the same. */
    @Test
    fun aStrokePaintedAgainComesOutTheSame() {
        for (b in Brush.PRESETS.filter { it.id != Brush.STROKE_ERASER }) {
            val doc = PaintDocument.create(512, 512)
            paint(doc, 0, Brush.preset("pen"), red, line(60.0, 60.0, 400.0, 400.0))
            val base = doc.layers[0].tiles
            fun once(): IntArray {
                val s = Surface(doc.w, doc.h, base)
                val p = Painter(s, base, b, black, null, null, false)
                for (q in line(60.0, 400.0, 400.0, 60.0)) p.add(q)
                p.finish()
                return layerPixels(s.commit(), doc.w, doc.h)
            }
            assertTrue(once().contentEquals(once()), b.id)
        }
    }

    @Test
    fun everyToolHasItsBrushes() {
        for (t in listOf("paint", "smudge", "blur", "erase")) {
            assertTrue(Brush.PRESETS.count { it.kind == Brush.kindOf(t) } >= 3, t)
        }
        assertEquals(Brush.PRESETS.size, Brush.PRESETS.map { it.id }.toSet().size)
    }

    /** A thing picked with the wand or by a tap and taken away leaves no outline of its soft edge behind. */
    @Test
    fun whatIsPickedLeavesNoEdgeBehind() {
        val doc = PaintDocument.create(512, 512)
        paint(doc, 0, Brush.preset("pen").copy(size = 60.0), black, line(150.0, 150.0, 350.0, 320.0))
        val tiles = doc.layers[0].tiles
        val px = layerPixels(tiles, 512, 512)
        for (sel in listOf(
            Selection.wand(512, 512, { x, y -> px[y * 512 + x] }, 250, 235, 0.15),
            Selection.thing(512, 512, { x, y -> px[y * 512 + x] }, 250, 235),
        )) assertTrue(Lifted.of(tiles, 512, 512, sel)!!.rest.all { it == 0 })
        // A tap beside a line still finds it, and one far away finds nothing.
        assertFalse(Selection.thing(512, 512, { x, y -> px[y * 512 + x] }, 110, 140, 40).empty)
        assertTrue(Selection.thing(512, 512, { x, y -> px[y * 512 + x] }, 20, 500, 40).empty)
    }

    /** The wand takes a colour's own edge in, not the colour beside it. */
    @Test
    fun theWandStopsAtTheNextColour() {
        val doc = PaintDocument.create(512, 512)
        val pen = Brush.preset("pen").copy(size = 80.0, sizePressure = 0.0)
        paint(doc, 0, pen, black, line(100.0, 256.0, 400.0, 256.0))
        paint(doc, 0, pen, red, line(100.0, 300.0, 400.0, 300.0))
        val px = layerPixels(doc.layers[0].tiles, 512, 512)
        val sel = Selection.wand(512, 512, { x, y -> px[y * 512 + x] }, 250, 230, 0.15)
        assertEquals(255, sel.value(250, 250))
        assertEquals(0, sel.value(250, 300))
    }

    @Test
    fun aSelectionMovesWithWhatItSelected() {
        val s = Selection.polygon(400, 400, listOf(doubleArrayOf(50.0, 50.0), doubleArrayOf(100.0, 50.0), doubleArrayOf(100.0, 90.0), doubleArrayOf(50.0, 90.0)))
        val m = s.mapped(Homography.affine(0.0, 0.0, 120.0, 30.0, 1.0, 1.0, 0.0))
        assertEquals(listOf(170, 80, 219, 119), m.bounds()!!.toList())
    }
}
