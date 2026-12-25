package app.fmaps.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class Mode(val label: String) { BUS("Bus"), METRO("Metro"), RAIL("Train"), FERRY("Ferry") }

data class Point(val lat: Double, val lon: Double) {
    /** Metres to another point; flat-earth is exact enough for one city. */
    fun metresTo(o: Point): Double {
        val dy = (lat - o.lat) * 111_195
        val dx = (lon - o.lon) * 111_195 * cos((lat + o.lat) / 2 * PI / 180)
        return hypot(dx, dy)
    }
}

class Line(
    val name: String, val title: String, val operator: String,
    val mode: Mode, val approximate: Boolean, val validUntil: Int,
)

/**
 * The timetable written by tools/model.py, held in flat arrays. A pattern is one ordered list of
 * stops; its trips differ only in start, duration and days. Positions in [patternStops] run from
 * stopsFrom[p] until stopsFrom[p + 1], trips from tripsFrom[p] until tripsFrom[p + 1].
 */
class Network(data: ByteArray) {
    val built: Int
    val lines: List<Line>
    val stopCode: Array<String>
    val stopName: Array<String>
    val stopNote: Array<String>
    val stopMode: Array<Mode>
    val stopPoint: Array<Point>

    val patternLine: IntArray
    val patternCode: Array<String>
    val patternHeadsign: Array<String>
    val stopsFrom: IntArray
    val patternStops: IntArray
    private val fraction: IntArray
    val tripsFrom: IntArray
    val tripStart: IntArray
    private val tripMinutes: IntArray
    val tripDays: ByteArray

    val walksFrom: IntArray
    val walkTo: IntArray
    val walkSeconds: IntArray

    /** The way between two neighbouring stops, where it is known: which part of [shapeLat] and [shapeLon], in millionths of a degree. */
    private val shapeOf = HashMap<Int, IntRange>()
    private val shapeLat: IntArray
    private val shapeLon: IntArray

    /** Where each stop occurs in [patternStops]. */
    val callsFrom: IntArray
    val calls: IntArray
    val callPattern: IntArray

    val stopCount get() = stopName.size
    val patternCount get() = patternLine.size

    init {
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun u16() = b.short.toInt() and 0xFFFF
        require(b.int == 0x50414D46) { "not a timetable file" }
        require(b.int == 2) { "timetable file has another version" }
        built = b.int
        val strings = Array(b.int) {
            val size = u16()
            String(data, b.position(), size, Charsets.UTF_8).also { b.position(b.position() + size) }
        }

        val n = b.int
        stopCode = Array(n) { "" }
        stopName = Array(n) { "" }
        stopNote = Array(n) { "" }
        stopMode = Array(n) { Mode.BUS }
        stopPoint = Array(n) {
            stopCode[it] = strings[b.int]
            stopName[it] = strings[b.int]
            stopNote[it] = strings[b.int]
            val point = Point(b.int / 1e6, b.int / 1e6)
            stopMode[it] = Mode.entries[b.get().toInt()]
            point
        }
        lines = List(b.int) {
            val name = strings[b.int]
            val title = strings[b.int]
            val operator = strings[b.int]
            Line(name, title, operator, Mode.entries[b.get().toInt()], b.get().toInt() != 0, b.int)
        }

        val p = b.int
        patternLine = IntArray(p)
        patternCode = Array(p) { "" }
        patternHeadsign = Array(p) { "" }
        stopsFrom = IntArray(p + 1)
        tripsFrom = IntArray(p + 1)
        val stops = Ints()
        val parts = Ints()
        val starts = Ints()
        val lengths = Ints()
        var days = ByteArray(1 shl 16)
        for (i in 0 until p) {
            patternLine[i] = u16()
            patternCode[i] = strings[b.int]
            patternHeadsign[i] = strings[b.int]
            val stopCount = u16()
            val tripCount = u16()
            repeat(stopCount) { stops.add(u16()) }
            repeat(stopCount) { parts.add(u16()) }
            repeat(tripCount) { starts.add(u16()) }
            repeat(tripCount) { lengths.add(u16()) }
            while (starts.size > days.size) days = days.copyOf(days.size * 2)
            b.get(days, tripsFrom[i], tripCount)
            stopsFrom[i + 1] = stops.size
            tripsFrom[i + 1] = starts.size
        }
        patternStops = stops.toArray()
        fraction = parts.toArray()
        tripStart = starts.toArray()
        tripMinutes = lengths.toArray()
        tripDays = days.copyOf(tripStart.size)

        val w = b.int
        walksFrom = IntArray(n + 1) { b.int }
        walkTo = IntArray(w) { u16() }
        walkSeconds = IntArray(w) { u16() }

        val lats = Ints()
        val lons = Ints()
        repeat(b.int) {
            val from = u16()
            val to = u16()
            val first = lats.size
            var lat = (stopPoint[from].lat * 1e6).roundToInt()
            var lon = (stopPoint[from].lon * 1e6).roundToInt()
            repeat(u16()) {
                lat += b.short * 10
                lon += b.short * 10
                lats.add(lat)
                lons.add(lon)
            }
            shapeOf[hop(from, to)] = first until lats.size
        }
        shapeLat = lats.toArray()
        shapeLon = lons.toArray()
        require(!b.hasRemaining()) { "timetable file has extra data" }

        callsFrom = IntArray(n + 1)
        for (s in patternStops) callsFrom[s + 1]++
        for (i in 0 until n) callsFrom[i + 1] += callsFrom[i]
        val next = callsFrom.copyOf()
        calls = IntArray(patternStops.size)
        callPattern = IntArray(patternStops.size)
        for (i in 0 until p) for (at in stopsFrom[i] until stopsFrom[i + 1]) {
            val slot = next[patternStops[at]]++
            calls[slot] = at
            callPattern[slot] = i
        }
    }

    fun line(pattern: Int) = lines[patternLine[pattern]]

    private val byCode by lazy { stopCode.indices.associateBy { stopCode[it] } }

    private val byRoute by lazy { patternCode.indices.filter { patternCode[it] != "" }.associateBy { patternCode[it] } }

    /** The pattern with this route code, such as 500T_D_D0. */
    fun patternWithCode(code: String): Int? = byRoute[code]

    /** The stop with this number on its sign. */
    fun stopWithCode(code: String): Int? = byCode[code]

    private fun hop(from: Int, to: Int) = (from shl 16) or to

    /**
     * What to draw for a ride between two positions in [patternStops], from stop to stop. It follows
     * the track where that is known and is straight elsewhere. A station can lie a little beside its
     * track, so only the two ends are drawn to the stop itself.
     */
    fun path(board: Int, alight: Int): List<Point> {
        val out = arrayListOf(stopPoint[patternStops[board]])
        for (at in board until alight) {
            val shape = shapeOf[hop(patternStops[at], patternStops[at + 1])]
            if (shape != null) shape.mapTo(out) { Point(shapeLat[it] / 1e6, shapeLon[it] / 1e6) }
            else {
                out += stopPoint[patternStops[at]]
                out += stopPoint[patternStops[at + 1]]
            }
        }
        out += stopPoint[patternStops[alight]]
        return out.filterIndexed { i, p -> i == 0 || p != out[i - 1] }
    }

    /** Seconds from the start of a trip until it reaches a position in [patternStops]. */
    fun offset(trip: Int, at: Int): Int =
        ((tripMinutes[trip] * 60L * fraction[at] + 32767) / 65535).toInt()

    /** Seconds after midnight of the service day; may pass 24 hours. */
    fun time(trip: Int, at: Int) = tripStart[trip] * 60 + offset(trip, at)

    /** The [calls] at one stop from which the vehicle goes on to the other one. */
    fun callsBetween(from: Int, to: Int): List<Int> = (callsFrom[from] until callsFrom[from + 1]).filter { c ->
        (calls[c] + 1 until stopsFrom[callPattern[c] + 1]).any { patternStops[it] == to }
    }

    /** Indexes of all lines that go from one stop to another without a change. */
    fun linesBetween(from: Int, to: Int): Set<Int> = callsBetween(from, to).mapTo(LinkedHashSet()) { patternLine[callPattern[it]] }

    fun stopsOf(pattern: Int) = patternStops.copyOfRange(stopsFrom[pattern], stopsFrom[pattern + 1])
}

/** A growing IntArray. */
internal class Ints {
    private var a = IntArray(1024)
    var size = 0
        private set

    fun add(v: Int) {
        if (size == a.size) a = a.copyOf(size * 2)
        a[size++] = v
    }

    operator fun get(i: Int) = a[i]

    fun clear() {
        size = 0
    }

    fun toArray() = a.copyOf(size)
}
