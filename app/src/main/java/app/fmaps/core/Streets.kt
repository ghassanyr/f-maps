package app.fmaps.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val UNIT = 1e-5 // degrees, about a metre
private const val SIDE = 200 // of a cell in the grid, in UNIT
private const val SNAP = 200.0 // a place further than this from every street has no way along them
private const val NEVER = Int.MAX_VALUE

/**
 * The streets for walking, written by tools/streets.py: junctions, and pieces of street between two of
 * them. Positions are in 1/100,000 degree and lengths in decimetres, all in flat arrays.
 */
class Streets(data: ByteArray) {
    private val lat: IntArray
    private val lon: IntArray
    private val from: IntArray
    private val to: IntArray
    private val length: IntArray

    /** The points of a piece between its two junctions. */
    private val betweenFrom: IntArray
    private val betweenLat: IntArray
    private val betweenLon: IntArray

    /** The pieces that meet at each junction. */
    private val meetFrom: IntArray
    private val meet: IntArray

    /** The pieces that pass through each cell of a grid. */
    private val south: Int
    private val west: Int
    private val rows: Int
    private val columns: Int
    private val cellFrom: IntArray
    private val cell: IntArray

    init {
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        require(b.int == 0x52545346) { "not a file of streets" }
        require(b.int == 1) { "file of streets has another version" }
        b.int // date of the file
        val junctions = b.int
        val pieces = b.int
        val points = b.int
        var at = b.position()
        fun number(): Int {
            var v = 0
            var shift = 0
            while (true) {
                val part = data[at++].toInt()
                v = v or ((part and 127) shl shift)
                if (part >= 0) return v
                shift += 7
            }
        }
        fun step(): Int = number().let { (it ushr 1) xor -(it and 1) }

        lat = IntArray(junctions)
        lon = IntArray(junctions)
        var y = 0
        var x = 0
        for (i in 0 until junctions) {
            y += step()
            x += step()
            lat[i] = y
            lon[i] = x
        }
        from = IntArray(pieces)
        to = IntArray(pieces)
        length = IntArray(pieces)
        betweenFrom = IntArray(pieces + 1)
        betweenLat = IntArray(points)
        betweenLon = IntArray(points)
        var first = 0
        var next = 0
        for (i in 0 until pieces) {
            first += number()
            from[i] = first
            to[i] = first + step()
            y = lat[first]
            x = lon[first]
            repeat(number()) {
                y += step()
                x += step()
                betweenLat[next] = y
                betweenLon[next++] = x
            }
            betweenFrom[i + 1] = next
        }
        require(at == data.size) { "file of streets has extra data" }

        south = (lat.minOrNull() ?: 0) / SIDE - 10
        west = (lon.minOrNull() ?: 0) / SIDE - 10
        rows = (lat.maxOrNull() ?: 0) / SIDE + 10 - south
        columns = (lon.maxOrNull() ?: 0) / SIDE + 10 - west
        val inCell = IntArray(rows * columns + 1)
        for (i in 0 until pieces) {
            var metres = 0.0
            var last = -1
            stretches(i) { y0, x0, y1, x1 ->
                metres += gap(y0, x0, y1, x1)
                last = cellsOf(y0, x0, y1, x1, last) { inCell[it + 1]++ }
            }
            length[i] = (metres * 10).roundToInt()
        }
        for (i in 0 until rows * columns) inCell[i + 1] += inCell[i]
        cellFrom = inCell
        cell = IntArray(cellFrom.last())
        val free = cellFrom.copyOf()
        for (i in 0 until pieces) {
            var last = -1
            stretches(i) { y0, x0, y1, x1 -> last = cellsOf(y0, x0, y1, x1, last) { cell[free[it]++] = i } }
        }

        meetFrom = IntArray(junctions + 1)
        for (i in 0 until pieces) {
            meetFrom[from[i] + 1]++
            meetFrom[to[i] + 1]++
        }
        for (i in 0 until junctions) meetFrom[i + 1] += meetFrom[i]
        meet = IntArray(2 * pieces)
        val slot = meetFrom.copyOf()
        for (i in 0 until pieces) {
            meet[slot[from[i]]++] = i
            meet[slot[to[i]]++] = i
        }
    }

    private fun gap(y0: Int, x0: Int, y1: Int, x1: Int) =
        hypot((y1 - y0) * 1.11195, (x1 - x0) * 1.11195 * cos((y0 + y1) / 2 * UNIT * PI / 180))

    /** Goes along a piece of street, from one point to the next. */
    private inline fun stretches(piece: Int, each: (y0: Int, x0: Int, y1: Int, x1: Int) -> Unit) {
        var y = lat[from[piece]]
        var x = lon[from[piece]]
        for (i in betweenFrom[piece] until betweenFrom[piece + 1]) {
            each(y, x, betweenLat[i], betweenLon[i])
            y = betweenLat[i]
            x = betweenLon[i]
        }
        each(y, x, lat[to[piece]], lon[to[piece]])
    }

    /** The cells that a stretch may pass through, without [last], where the one before it ended. Returns its own last cell. */
    private inline fun cellsOf(y0: Int, x0: Int, y1: Int, x1: Int, last: Int, each: (Int) -> Unit): Int {
        for (y in minOf(y0, y1) / SIDE..maxOf(y0, y1) / SIDE) for (x in minOf(x0, x1) / SIDE..maxOf(x0, x1) / SIDE) {
            val c = (y - south) * columns + x - west
            if (c != last) each(c)
        }
        return (y1 / SIDE - south) * columns + x1 / SIDE - west
    }

    /** Where a place meets its nearest street: [along] a piece, and [off] to its side, in decimetres. */
    private class Door(val piece: Int, val along: Int, val off: Int, val point: Point)

    private fun door(p: Point): Door? {
        val py = p.lat / UNIT
        val px = p.lon / UNIT
        val east = cos(p.lat * PI / 180)
        var best = SNAP / 1.11195
        var piece = -1
        var along = 0.0
        var y = 0.0
        var x = 0.0
        val row = (py / SIDE).toInt() - south
        val column = (px / SIDE).toInt() - west
        // Cells are narrower from west to east.
        for (r in maxOf(0, row - 1)..minOf(rows - 1, row + 1)) for (c in maxOf(0, column - 2)..minOf(columns - 1, column + 2)) {
            for (k in cellFrom[r * columns + c] until cellFrom[r * columns + c + 1]) {
                var before = 0.0
                stretches(cell[k]) { y0, x0, y1, x1 ->
                    val dy = (y1 - y0).toDouble()
                    val dx = (x1 - x0) * east
                    val square = dy * dy + dx * dx
                    val t = if (square == 0.0) 0.0 else (((py - y0) * dy + (px - x0) * east * dx) / square).coerceIn(0.0, 1.0)
                    val off = hypot(py - y0 - t * dy, (px - x0) * east - t * dx)
                    val stretch = gap(y0, x0, y1, x1)
                    if (off < best) {
                        best = off
                        piece = cell[k]
                        along = before + t * stretch
                        y = y0 + t * dy
                        x = x0 + t * (x1 - x0)
                    }
                    before += stretch
                }
            }
        }
        if (piece < 0) return null
        return Door(piece, (along * 10).roundToInt().coerceAtMost(length[piece]), (best * 11.1195).roundToInt(), Point(y * UNIT, x * UNIT))
    }

    /** The shortest ways on foot from [origin] to everything within [limit] metres. */
    inner class Reach(private val origin: Point, limit: Double) {
        private val most = (limit * 10).toInt()
        private val start = door(origin)
        private val far = IntArray(lat.size) { NEVER }

        /** The piece that leads to a junction. */
        private val via = IntArray(lat.size)

        init {
            if (start != null) spread(start)
        }

        private fun spread(start: Door) {
            val queue = Queue()
            fun reach(junction: Int, metres: Int, piece: Int) {
                if (metres >= far[junction] || metres > most) return
                far[junction] = metres
                via[junction] = piece
                queue.add(metres, junction)
            }
            reach(from[start.piece], start.off + start.along, start.piece)
            reach(to[start.piece], start.off + length[start.piece] - start.along, start.piece)
            while (queue.size > 0) {
                val top = queue.poll()
                val here = top.toInt()
                val metres = (top ushr 32).toInt()
                if (metres > far[here]) continue
                for (k in meetFrom[here] until meetFrom[here + 1]) {
                    val piece = meet[k]
                    reach(if (from[piece] == here) to[piece] else from[piece], metres + length[piece], piece)
                }
            }
        }

        /** Whether the streets can tell how to get to a place. If not, only the straight line is left. */
        fun knows(p: Point) = start != null && door(p) != null

        private fun Int.plus(more: Int, extra: Int) = if (this == NEVER) NEVER else this + more + extra

        /** Metres to another place, or null if there is no way within the limit. */
        fun metres(p: Point): Double? {
            val end = door(p) ?: return null
            return shortest(end).takeIf { it <= most }?.let { it / 10.0 }
        }

        private fun straightAlong(end: Door) =
            if (start != null && start.piece == end.piece) start.off + end.off + kotlin.math.abs(start.along - end.along) else NEVER

        private fun shortest(end: Door) = minOf(
            straightAlong(end),
            far[from[end.piece]].plus(end.along, end.off),
            far[to[end.piece]].plus(length[end.piece] - end.along, end.off),
        )

        /** The way to a place that [metres] knows, from [origin] on. */
        fun path(p: Point): List<Point> {
            val end = door(p)
            if (start == null || end == null) return listOf(origin, p)
            val best = shortest(end)
            val back = arrayListOf(p, end.point) // from the end to the start
            if (best == straightAlong(end)) {
                part(end.piece, end.along, start.along, back)
            } else {
                var here = from[end.piece]
                if (best == far[here].plus(end.along, end.off)) part(end.piece, end.along, 0, back) else {
                    here = to[end.piece]
                    part(end.piece, end.along, length[end.piece], back)
                }
                back += Point(lat[here] * UNIT, lon[here] * UNIT)
                while (true) {
                    val piece = via[here]
                    val first = from[piece] == here
                    val startsHere = piece == start.piece && far[here] == start.off + if (first) start.along else length[piece] - start.along
                    if (startsHere) {
                        part(piece, if (first) 0 else length[piece], start.along, back)
                        break
                    }
                    part(piece, if (first) 0 else length[piece], if (first) length[piece] else 0, back)
                    here = if (first) to[piece] else from[piece]
                    back += Point(lat[here] * UNIT, lon[here] * UNIT)
                }
            }
            back += start.point
            back += origin
            return back.asReversed().filterIndexed { i, q -> i == 0 || q != back[back.size - i] }
        }

        /** Adds the points of a piece that lie between two places along it. */
        private fun part(piece: Int, a: Int, b: Int, out: MutableList<Point>) {
            val found = ArrayList<Point>()
            var along = 0.0
            stretches(piece) { y0, x0, y1, x1 ->
                if (along * 10 > minOf(a, b) && along * 10 < maxOf(a, b)) found += Point(y0 * UNIT, x0 * UNIT)
                along += gap(y0, x0, y1, x1)
            }
            out += if (a <= b) found else found.asReversed()
        }
    }

    /** Junctions by their distance, nearest first: a heap of numbers with the distance in the upper half. */
    private class Queue {
        private var a = LongArray(256)
        var size = 0
            private set

        fun add(far: Int, junction: Int) {
            if (size == a.size) a = a.copyOf(size * 2)
            val v = (far.toLong() shl 32) or junction.toLong()
            var i = size++
            while (i > 0) {
                val up = (i - 1) / 2
                if (a[up] <= v) break
                a[i] = a[up]
                i = up
            }
            a[i] = v
        }

        fun poll(): Long {
            val top = a[0]
            val v = a[--size]
            var i = 0
            while (true) {
                var down = 2 * i + 1
                if (down >= size) break
                if (down + 1 < size && a[down + 1] < a[down]) down++
                if (a[down] >= v) break
                a[i] = a[down]
                i = down
            }
            a[i] = v
            return top
        }
    }
}
