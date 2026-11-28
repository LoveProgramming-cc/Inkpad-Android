package io.github.inkpad.core

import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * Which parts of a whiteboard are written on, for its navigator: the occupied cells of a grid
 * in page points (B:board_performance.py BoardOverview). Strokes added at the end of the board
 * are marked one by one; anything else (erasing, undo, a sync) counts the board again. Looking
 * at every point of every stroke after each one written held up the pen on a big board.
 */
class BoardOverview {
    private var page: Page? = null
    private var rev = 0
    private var count = 0
    private var appends = 0
    private var added = 0
    private var bounds: Box? = null

    /** The board's content, padded (see boardBox). */
    var box: Box? = null
        private set
    /** Where cell (0, 0) begins, and the side of a cell, in page points. */
    var originX = 0.0
        private set
    var originY = 0.0
        private set
    var cell = 1.0
        private set
    /** Occupied cells, as x shl 32 | y (see [cellX], [cellY]). */
    val cells = HashSet<Long>()
    /** Changes whenever the cells do. */
    var version = 0
        private set

    /** Pass on every event of the document. */
    fun changed(e: Event) {
        when (e) {
            is Event.Added -> if (e.page === page) {
                appends += 1
                added += e.items.size
            }
            is Event.Dirty -> if (e.page === page) page = null
            is Event.Pages -> page = null
            else -> {}
        }
    }

    /** Bring the cells up to date with the page. */
    fun refresh(p: Page) {
        // Only appends since last time (each one a change of the page's rev) are taken in as such.
        val incremental = page === p && p.rev == rev + appends && p.items.size == count + added
        val items: List<Item> = if (incremental) p.items.subList(count, p.items.size) else p.items
        appends = 0
        added = 0
        if (!incremental) {
            bounds = null
            cells.clear()
        } else if (items.isEmpty()) {
            return
        }
        for (it in items) bounds = Geom.union(bounds, it.bbox)
        val b = boardBox(p, bounds)
        box = b
        val target = max(max((b[2] - b[0]) / 64, (b[3] - b[1]) / 44), 1e-6)
        if (!incremental) {
            originX = b[0]
            originY = b[1]
            cell = target
        } else if (target >= cell * 2) {
            // The board has grown: coarser cells, each the union of a square of the old ones.
            val factor = 2.0.pow(floor(ln(target / cell) / ln(2.0))).toLong()
            val merged = cells.map { key(Math.floorDiv(cellX(it).toLong(), factor).toInt(), Math.floorDiv(cellY(it).toLong(), factor).toInt()) }
            cells.clear()
            cells.addAll(merged)
            cell *= factor
        }
        for (it in items) mark(it)
        page = p
        rev = p.rev
        count = p.items.size
        version += 1
    }

    private fun at(v: Double, o: Double) = floor((v - o) / cell).toInt()

    private fun mark(it: Item) {
        val (bx0, by0, bx1, by1) = it.bbox
        val left = at(bx0, originX)
        val right = at(bx1, originX)
        val top = at(by0, originY)
        val bottom = at(by1, originY)
        if (left == right && top == bottom) {
            cells.add(key(left, top))
        } else if (it is Image || it is Text) {
            for (x in left..right) for (y in top..bottom) cells.add(key(x, y))
        } else {
            val line = it.polyline() ?: return
            if (line.isEmpty()) return
            for (pt in if (line.size > 1) Geom.densify(line, cell * 0.45) else line) cells.add(key(at(pt[0], originX), at(pt[1], originY)))
        }
    }

    companion object {
        fun key(x: Int, y: Int): Long = (x.toLong() shl 32) or (y.toLong() and 0xffffffffL)
        fun cellX(key: Long): Int = (key shr 32).toInt()
        fun cellY(key: Long): Int = key.toInt()
    }
}
