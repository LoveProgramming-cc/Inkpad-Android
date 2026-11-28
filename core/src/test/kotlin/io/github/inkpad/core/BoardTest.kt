package io.github.inkpad.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Big whiteboards: what is kept between saves must never change what is saved. */
class BoardTest {
    private fun board(n: Int): Document {
        val doc = Document()
        doc.pages[0].board = true
        val ink = (0 until n).map { k ->
            val x = (k % 80) * 24.0
            val y = (k / 80) * 18.0
            Stroke("fountain", rgb(0.2, 0.3, 0.4), 2.0, (0 until 18).map { i -> doubleArrayOf(x + i * 0.8, y + i % 4, 0.3 + (i % 7) * 0.07) })
        }
        doc.addItems(doc.pages[0], ink)
        return doc
    }

    /** The page as written without anything kept from before. */
    private fun fresh(page: Page): String {
        val ctx = SaveCtx()
        val items = page.items.map { it.toData(ctx).also { d -> d["id"] = it.itemId } }
        return JsonOut.write(linkedMapOf("items" to items, "gone" to page.gone.sorted()))
    }

    @Test
    fun savedStrokesAreWrittenAgainWhenTheyChange() {
        val doc = board(600)
        val page = doc.pages[0]
        doc.warmSaveCache()
        assertEquals(fresh(page), doc.snapshot().pages[page.id])
        // A tape lifted, a colour changed in place, points added: each is seen.
        val tape = Stroke("tape", rgb(0.9, 0.8, 0.1), 12.0, listOf(doubleArrayOf(0.0, 0.0, 0.5), doubleArrayOf(40.0, 0.0, 0.5)))
        doc.addItems(page, listOf(tape))
        doc.snapshot()
        tape.open = true
        page.rev += 1
        val s = page.items[3] as Stroke
        s.color = rgb(1.0, 0.0, 0.0)
        s.pts.add(doubleArrayOf(500.0, 500.0, 0.5))
        s.updateBbox()
        doc.removeItems(page, listOf(page.items[7]))
        assertEquals(fresh(page), doc.snapshot().pages[page.id])
    }

    @Test
    fun aBigBoardsCoverIsDrawnWhenTheFileIsWritten() {
        val doc = board(600)
        var drawn = 0
        Platform.covers = { drawn += 1; PNG }
        try {
            val snap = doc.snapshot()
            assertEquals(0, drawn)
            assertTrue(snap.cover.contentEquals(PNG))
            assertEquals(1, drawn)
            doc.snapshot().cover
            assertEquals(1, drawn)   // kept until the board changes
            doc.addItems(doc.pages[0], listOf(Stroke("ball", black, 2.0, listOf(doubleArrayOf(1.0, 1.0, 0.5)))))
            doc.snapshot().cover
            assertEquals(2, drawn)
        } finally {
            Platform.covers = null
        }
    }

    @Test
    fun theOverviewFollowsAppendsAndRecountsTheRest() {
        val doc = board(600)
        val page = doc.pages[0]
        val kept = BoardOverview()
        doc.listen { kept.changed(it) }
        kept.refresh(page)
        fun recount() = BoardOverview().also { it.refresh(page) }
        // Writing further and further out: the cells grow coarser, and cover the same places.
        for (k in 1..30) {
            val x = k * 300.0
            doc.addItems(page, listOf(Stroke("ball", black, 2.0, listOf(doubleArrayOf(x, x, 0.5), doubleArrayOf(x + 50, x + 9, 0.5)))))
            kept.refresh(page)
            val full = recount()
            assertTrue(kept.cell >= full.cell / 2 && kept.cell <= full.cell * 2, "cell ${kept.cell} vs ${full.cell}")
            for (it in page.items) {
                val (x0, y0) = it.bbox
                val key = BoardOverview.key(kotlin.math.floor((x0 + 1 - kept.originX) / kept.cell).toInt(), kotlin.math.floor((y0 + 1 - kept.originY) / kept.cell).toInt())
                assertTrue(key in kept.cells || it.polyline()!!.size > 1, "item at $x0,$y0 not marked")
            }
        }
        // Erasing is counted again from scratch.
        doc.removeItems(page, page.items.drop(600))
        kept.refresh(page)
        val full = recount()
        assertEquals(full.cells, kept.cells)
        assertEquals(full.cell, kept.cell)
    }
}
