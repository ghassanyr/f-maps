package app.fmaps.core

import java.time.LocalDate
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot

/** Where the phone was at [second], and how many metres that may be wrong. */
class Fix(val point: Point, val second: Int, val accuracy: Float = 0f)

/**
 * Accompanies someone on a [journey]: says which step they are in, and when it is time to leave, to get
 * off or to change. On a ride, the place counts and not the clock, so a late bus does no harm. Without
 * a position, as in the metro, only the timetable is left. All times are seconds after midnight of [date].
 */
class Follow(private val net: Network, private val board: Board, val journey: Journey, private val date: LocalDate, private val goal: Point) {
    enum class Step { BEFORE, WALK, WAIT, RIDE, ARRIVED }
    enum class Alert { LEAVE, GET_OFF, CHANGE }

    /**
     * [leg] is the current one, or the next one before leaving. [seconds] are left until the step ends and
     * [stops] until getting off. [next] is what to get on, which is a later one if the planned one is
     * missed. [known] is false if only the timetable speaks. An [alert] is given once.
     */
    class State(val step: Step, val leg: Int, val seconds: Int, val stops: Int, val next: Board.Departure?, val known: Boolean, val alert: Alert?)

    private val legs = journey.legs
    private val ways = HashMap<Int, Way>()
    private var step = Step.BEFORE
    private var leg = 0
    private var begun = false

    /** When the current step began. */
    private var since = 0

    /** While waiting: when the next one leaves. */
    private var expected = 0

    /** On a ride: how far along, in the time of the timetable; how much later it really is; and whether that comes from a position. */
    private var planned = 0.0
    private var late = 0.0
    private var known = false
    private var metresLeft = Double.MAX_VALUE
    private var told = false

    /** The last places along the way of the next ride, as (second, metres). */
    private val trail = ArrayDeque<Pair<Int, Double>>()

    /** [leave] is when to leave for the live bus, if there is one. */
    fun at(second: Int, fix: Fix?, leave: Int? = null): State {
        val seen = fix?.takeIf { second - it.second <= FRESH && it.accuracy <= ROUGH }
        val leaving = (leave ?: journey.start).coerceIn(journey.start - MOVED, journey.start + MOVED)
        val alert = if (begun) advance(second, seen, leaving) else begin(second, seen, leaving).let { null }
        begun = true
        if (second > journey.end + maxOf(0.0, late) + OVER) step = Step.ARRIVED
        return state(second, seen, leaving, alert)
    }

    /** Someone may begin in the middle of a journey, and Android may have closed the app on the way. */
    private fun begin(second: Int, seen: Fix?, leaving: Int) {
        if (second < leaving - SOON) return
        if (seen != null) legs.forEachIndexed { i, l ->
            if (l !is Ride || second < l.start - 120) return@forEachIndexed
            val spot = way(i).find(seen.point, null)
            if (spot != null && spot.along > ABOARD && spot.along < way(i).length - THERE) {
                enter(i, second)
                getOn(spot, second)
                return
            }
        }
        val i = legs.indexOfFirst { it.end > second }.let { if (it < 0) legs.size - 1 else it }
        enter(i, second)
        val l = legs[i]
        val waiting = l is Ride && seen != null && seen.point.metresTo(net.stopPoint[net.patternStops[l.board]]) < NEAR_STATION
        if (l is Ride && second >= l.start && !waiting) ride(l.start)
    }

    private fun enter(i: Int, second: Int) {
        leg = i
        since = second
        trail.clear()
        told = false
        known = false
        metresLeft = Double.MAX_VALUE
        val l = legs.getOrNull(i)
        step = if (l == null) Step.ARRIVED else if (l is Walk) Step.WALK else Step.WAIT
        if (l is Ride) {
            expected = departure(l, second)?.time ?: l.start
            planned = l.start.toDouble()
        }
    }

    /** The planned departure of a ride, or the next one that goes to the same stop for someone who is there at [second]. */
    private fun departure(ride: Ride, second: Int): Board.Departure? =
        if (second <= ride.start + 59) Board.Departure(net.line(ride.pattern), ride.start) else board.after(ride.copy(start = second - 60), date)

    /** Gets on at a known place along the way. */
    private fun getOn(spot: Spot, second: Int) {
        val way = way(leg)
        step = Step.RIDE
        known = true
        metresLeft = way.length - spot.along
        planned = way.time(spot.along)
        late = second - planned
    }

    /** Gets on without a position, at the time of the timetable. */
    private fun ride(departed: Int) {
        val l = legs[leg] as Ride
        step = Step.RIDE
        late = (departed - l.start).toDouble()
        planned = l.start.toDouble()
    }

    private fun advance(second: Int, seen: Fix?, leaving: Int): Alert? {
        when (step) {
            Step.BEFORE -> if (second >= leaving - SOON) {
                enter(0, second)
                return Alert.LEAVE
            }
            Step.WALK -> {
                val walk = legs[leg]
                val spot = if (leg + 1 < legs.size) boarded(leg + 1, second, seen, waiting = false) else null
                if (spot != null) {
                    enter(leg + 1, second)
                    getOn(spot, second)
                } else if (if (seen != null) seen.point.metresTo(target(leg)) <= NEAR_STOP else second >= since + walk.end - walk.start) enter(leg + 1, second)
            }
            Step.WAIT -> {
                val l = legs[leg] as Ride
                val spot = boarded(leg, second, seen, waiting = true)
                if (spot != null) getOn(spot, second)
                else if (seen == null) {
                    if (second >= expected) ride(expected)
                } else if (second > expected + PATIENCE) expected = departure(l, second)?.time ?: expected
            }
            Step.RIDE -> return riding(second, seen)
            Step.ARRIVED -> Unit
        }
        return null
    }

    private fun riding(second: Int, seen: Fix?): Alert? {
        val ride = legs[leg] as Ride
        val way = way(leg)
        val end = net.stopPoint[net.patternStops[ride.alight]]
        val spot = seen?.let { way.find(it.point, if (known) way.length - metresLeft else null) }
        if (spot != null) {
            // The clock said that it has left, but the traveller still stands there.
            if (!known && spot.along < ABOARD && seen.point.metresTo(net.stopPoint[net.patternStops[ride.board]]) < NEAR_STATION) {
                enter(leg, second)
                return null
            }
            getOn(spot, second)
        } else {
            planned = maxOf(planned, second - late)
        }
        val there = when {
            spot != null -> metresLeft <= THERE || metresLeft <= 4 * THERE && seen.point.metresTo(end) <= THERE
            // Off the way of the bus, near the last stop: on foot again.
            seen != null && metresLeft <= NEXT_STOP -> seen.point.metresTo(end) <= NEXT_STOP
            else -> planned >= ride.end + 30
        }
        if (spot == null) known = false
        if (!told && (there || stopsLeft(ride) <= 1 && (ride.end - planned <= NEXT_SECONDS || spot != null && metresLeft <= NEXT_STOP))) {
            told = true
            return Alert.GET_OFF
        }
        if (!there) return null
        enter(leg + 1, second)
        return if (legs.drop(leg).any { it is Ride }) Alert.CHANGE else null
    }

    private fun stopsLeft(ride: Ride) = way(leg).times.count { it > planned + 10 }.coerceAtLeast(1)

    /** The place along the way of a ride, if the traveller moves there faster than on foot. */
    private fun boarded(i: Int, second: Int, seen: Fix?, waiting: Boolean): Spot? {
        val spot = seen?.let { way(i).find(it.point, null) } ?: return null
        val along = spot.along
        if (trail.lastOrNull()?.first != seen.second) trail.addLast(seen.second to along)
        while (trail.first().first < second - 60) trail.removeFirst()
        val (then, before) = trail.first()
        val fast = seen.second - then >= 15 && (along - before) / (seen.second - then) >= 3.0
        return spot.takeIf { along >= ABOARD && (fast || waiting && along >= 3 * ABOARD) }
    }

    private fun target(i: Int) = (legs[i] as Walk).to?.let { net.stopPoint[it] } ?: goal

    private fun state(second: Int, seen: Fix?, leaving: Int, alert: Alert?): State {
        val following = (leg until legs.size).firstOrNull { legs[it] is Ride }?.let { legs[it] as Ride }
        return when (step) {
            Step.BEFORE -> State(step, 0, (leaving - second).coerceAtLeast(0), 0, following?.let { departure(it, 0) }, true, alert)
            Step.WALK -> {
                val walk = legs[leg]
                val left = if (seen != null) Router.walkSeconds(seen.point.metresTo(target(leg)))
                else (since + walk.end - walk.start - second).coerceAtLeast(0)
                State(step, leg, left, 0, following?.let { departure(it, second + left) }, seen != null, alert)
            }
            Step.WAIT -> State(step, leg, (expected - second).coerceAtLeast(0), 0, departure(legs[leg] as Ride, expected), seen != null, alert)
            Step.RIDE -> {
                val ride = legs[leg] as Ride
                State(step, leg, (ride.end - planned).toInt().coerceAtLeast(0), stopsLeft(ride), null, known, alert)
            }
            Step.ARRIVED -> State(step, legs.size, 0, 0, null, seen != null, alert)
        }
    }

    // ------------------------------------------------------------ the way of a ride

    private fun way(i: Int) = ways.getOrPut(i) { Way(legs[i] as Ride) }

    private class Spot(val along: Double, val off: Double)

    private inner class Way(ride: Ride) {
        private val points = ArrayList<Point>()
        private val along = ArrayList<Double>()

        /** When the vehicle is at each stop, from the first to the last, and how far that is along the way. */
        val times = (ride.board..ride.alight).map { ride.start + net.offset(ride.trip, it) - net.offset(ride.trip, ride.board) }
        private val stops = ArrayList<Double>()
        val length: Double

        init {
            var metres = 0.0
            for (at in ride.board until ride.alight) {
                stops += metres
                for (p in net.path(at, at + 1)) {
                    points.lastOrNull()?.let { metres += it.metresTo(p) }
                    points += p
                    along += metres
                }
            }
            stops += metres
            length = metres
        }

        /** The nearest place on the way, if there is one close by. After [last], in metres, only what lies near it counts, as some ways cross themselves. */
        fun find(p: Point, last: Double?): Spot? {
            val east = 111_195 * cos(p.lat * PI / 180)
            var best: Spot? = null
            for (i in 1 until points.size) {
                if (last != null && (along[i] < last - 300 || along[i - 1] > last + 3000)) continue
                val ay = (points[i - 1].lat - p.lat) * 111_195
                val ax = (points[i - 1].lon - p.lon) * east
                val dy = (points[i].lat - points[i - 1].lat) * 111_195
                val dx = (points[i].lon - points[i - 1].lon) * east
                val square = dy * dy + dx * dx
                val t = if (square == 0.0) 0.0 else (-(ay * dy + ax * dx) / square).coerceIn(0.0, 1.0)
                val off = hypot(ay + t * dy, ax + t * dx)
                if (off <= BESIDE && (best == null || off < best.off)) best = Spot(along[i - 1] + t * (along[i] - along[i - 1]), off)
            }
            return best
        }

        /** When the timetable has the vehicle at a place along the way. */
        fun time(metres: Double): Double {
            val i = (1 until stops.size).firstOrNull { stops[it] >= metres } ?: return times.last().toDouble()
            val span = stops[i] - stops[i - 1]
            return times[i - 1] + (times[i] - times[i - 1]) * if (span == 0.0) 1.0 else (metres - stops[i - 1]) / span
        }
    }

    companion object {
        /** A position older or rougher than this says nothing. */
        private const val FRESH = 45
        private const val ROUGH = 150f

        /** Metres from the way of a ride within which someone may be on it, and along it before that is likely. */
        private const val BESIDE = 120.0
        private const val ABOARD = 150.0

        private const val NEAR_STOP = 60.0
        private const val NEAR_STATION = 150.0
        private const val THERE = 100.0

        /** "Get off at the next stop" comes after the stop before it, and not earlier than this. */
        private const val NEXT_STOP = 700.0
        private const val NEXT_SECONDS = 120

        /** "Leave now" comes this many seconds early. A live bus moves it by [MOVED] at most. */
        private const val SOON = 60
        private const val MOVED = 600

        /** How long to wait for a late vehicle before naming the next one, and when to stop following. */
        private const val PATIENCE = 180
        private const val OVER = 1800
    }
}

/** A journey as numbers, to hand it to another part of the app. The ways on foot are left out. */
fun Journey.pack(): IntArray = legs.flatMap { l ->
    when (l) {
        is Walk -> listOf(0, l.from ?: -1, l.to ?: -1, l.metres, l.start, l.end)
        is Ride -> listOf(1, l.pattern, l.trip, l.board, l.alight, l.start, l.end)
    }
}.toIntArray()

fun unpackJourney(v: IntArray): Journey {
    val legs = ArrayList<Leg>()
    var i = 0
    while (i < v.size) {
        if (v[i] == 0) {
            legs += Walk(v[i + 1].takeIf { it >= 0 }, v[i + 2].takeIf { it >= 0 }, v[i + 3], v[i + 4], v[i + 5])
            i += 6
        } else {
            legs += Ride(v[i + 1], v[i + 2], v[i + 3], v[i + 4], v[i + 5], v[i + 6])
            i += 7
        }
    }
    return Journey(legs)
}
