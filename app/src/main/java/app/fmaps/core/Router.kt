package app.fmaps.core

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.MonthDay

/** Times are seconds after midnight of the day that was asked for. */
sealed interface Leg {
    val start: Int
    val end: Int
}

/** [from] or [to] is null at the ends of a journey, where the user's own points are. [path] is the way along the streets. */
data class Walk(
    val from: Int?, val to: Int?, val metres: Int, override val start: Int, override val end: Int,
    val path: List<Point> = emptyList(),
) : Leg

/** [board] and [alight] are indexes into [Network.patternStops]. */
data class Ride(
    val pattern: Int, val trip: Int, val board: Int, val alight: Int,
    override val start: Int, override val end: Int,
) : Leg

data class Journey(val legs: List<Leg>) {
    val start get() = legs.first().start
    val end get() = legs.last().end
    val rides get() = legs.filterIsInstance<Ride>()
    val walkMetres get() = legs.filterIsInstance<Walk>().sumOf { it.metres }
    val walkTime get() = legs.filterIsInstance<Walk>().sumOf { it.end - it.start }
}

private const val NEVER = Int.MAX_VALUE

/** The same for searches that go back in time. */
private const val TOO_LATE = Int.MIN_VALUE
private const val DAY = 86_400

/**
 * Finds the earliest arrival for each number of vehicles, round by round (the RAPTOR method):
 * round k extends every stop reached with k - 1 vehicles by one more ride and one walk.
 * For someone who wants to be somewhere in time, the same goes backwards from there, and finds the latest departure.
 * Without [streets], every walk is a straight line with something added.
 */
class Router(private val net: Network, private val streets: Streets? = null) {
    private val board = Board(net)
    companion object {
        const val MAX_RIDES = 5
        const val CHANGE_SECONDS = 60

        /** The longest walk to or from a stop: in a straight line, and along the streets. */
        const val ACCESS_STRAIGHT = 1000.0
        const val ACCESS_METRES = 1500.0

        /** Up to this far along the streets, walking all the way is always offered. */
        const val WALK_ONLY_METRES = 1950.0

        /** Up to this far, it is offered if it arrives at most [WALK_LATER] seconds after the fastest ride. */
        const val WALK_FAR_METRES = 5200.0
        const val WALK_LATER = 600

        /** A longer walk all the way is what people want least, so it comes after every ride. */
        const val WALK_LAST = 1200

        /** A change is worth this many seconds to people, on top of the time that it takes: it is a bother, and it can go wrong. */
        const val CHANGE_COSTS = 900

        /** Walking beyond this many seconds counts three times and not twice. Otherwise a long walk would be the price of a change less. */
        const val WALK_ENOUGH = 600

        /** Journeys with lines that run rarely: how much later or earlier than the best, how many, up to how many cards, and after how many searches. */
        const val RARE_LATER = 5400
        private const val RARE_MOST = 2
        private const val RARE_CARDS = 5
        private const val RARE_SEARCHES = 3

        /** Stops this near are always worth a search of their own, and those hardly further than the nearest one. */
        private const val CLOSE_METRES = 400
        private const val CLOSE_MORE = 150

        /** Someone this near to a stop is there already. */
        private const val AT_STOP = 32
        const val WALK_DETOUR = 1.3
        const val WALK_SPEED = 1.15

        /** How long a walk takes whose straight line is known. */
        fun walkSeconds(straightMetres: Double) = secondsFor(straightMetres * WALK_DETOUR)
        private fun secondsFor(metres: Double) = (metres / WALK_SPEED).toInt()

        /** Holidays with a fixed date run the Sunday timetable. Religious ones move and are not known here. */
        private val HOLIDAYS = setOf(
            MonthDay.of(1, 1), MonthDay.of(4, 23), MonthDay.of(5, 1), MonthDay.of(5, 19),
            MonthDay.of(7, 15), MonthDay.of(8, 30), MonthDay.of(10, 29),
        )

        fun dayBit(date: LocalDate): Int {
            val day = if (MonthDay.from(date) in HOLIDAYS) DayOfWeek.SUNDAY else date.dayOfWeek
            return 1 shl (day.value - 1)
        }
    }

    /** The ways on foot from one point, up to [limit] metres. */
    private inner class Feet(private val origin: Point, private val limit: Double) {
        private val reach = streets?.Reach(origin, limit)

        /** Null if there is no way: the other place may be near, but on the other side of the water. */
        fun metres(p: Point): Double? =
            if (reach != null && reach.knows(p)) reach.metres(p) else (origin.metresTo(p) * WALK_DETOUR).takeIf { it <= limit }

        fun path(p: Point): List<Point> =
            if (reach != null && reach.metres(p) != null) reach.path(p) else listOf(origin, p)
    }

    /** What one journey starts or ends with: the metres from its own point to each stop that can be walked to, or -1. */
    private fun walks(feet: Feet, point: Point) = IntArray(net.stopCount) { s ->
        val stop = net.stopPoint[s]
        if (stop.metresTo(point) > ACCESS_STRAIGHT) -1 else feet.metres(stop)?.takeIf { it <= ACCESS_METRES }?.toInt() ?: -1
    }

    /** The stops within [metres] on foot, as (stop, metres), nearest first. */
    fun stopsNear(point: Point, metres: Double): List<Pair<Int, Int>> {
        val feet = Feet(point, metres)
        return (0 until net.stopCount).filter { net.stopPoint[it].metresTo(point) <= metres }
            .mapNotNull { s -> feet.metres(net.stopPoint[s])?.let { s to it.toInt() } }.sortedBy { it.second }
    }

    /** The result of [firstTrip]: which trip, and the midnight it counts from. */
    private var foundTrip = -1
    private var foundShift = 0

    private val longest = IntArray(net.patternCount) { p ->
        (net.tripsFrom[p] until net.tripsFrom[p + 1]).maxOfOrNull { net.offset(it, net.stopsFrom[p + 1] - 1) } ?: 0
    }

    /** First trip of a pattern that leaves position [at] at or after [time]. Returns its departure. */
    private fun firstTrip(pattern: Int, at: Int, time: Int, days: IntArray): Int {
        var best = NEVER
        for (d in 0..2) {
            val shift = (d - 1) * DAY
            val end = net.tripsFrom[pattern + 1]
            // Trips are sorted by start; none that starts before this can still be on its way here.
            var lo = net.tripsFrom[pattern]
            var hi = end
            val earliest = time - shift - longest[pattern]
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (net.tripStart[mid] * 60 < earliest) lo = mid + 1 else hi = mid
            }
            while (lo < end && net.tripStart[lo] * 60 + shift < best) {
                if (net.tripDays[lo].toInt() and days[d] != 0) {
                    val leaves = net.time(lo, at) + shift
                    if (leaves >= time && leaves < best) {
                        best = leaves
                        foundTrip = lo
                        foundShift = shift
                    }
                }
                lo++
            }
        }
        return best
    }

    /** Last trip of a pattern that is at position [at] at or before [time]. Returns when that is. */
    private fun lastTrip(pattern: Int, at: Int, time: Int, days: IntArray): Int {
        var best = TOO_LATE
        for (d in 0..2) {
            val shift = (d - 1) * DAY
            val begin = net.tripsFrom[pattern]
            // Trips are sorted by start; none that starts after this can be here in time.
            var lo = begin
            var hi = net.tripsFrom[pattern + 1]
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (net.tripStart[mid] * 60 + shift <= time) lo = mid + 1 else hi = mid
            }
            var t = lo - 1
            while (t >= begin && net.tripStart[t] * 60 + shift + longest[pattern] > best) {
                if (net.tripDays[t].toInt() and days[d] != 0) {
                    val here = net.time(t, at) + shift
                    if (here <= time && here > best) {
                        best = here
                        foundTrip = t
                        foundShift = shift
                    }
                }
                t--
            }
        }
        return best
    }

    /** How each stop was reached with a given number of vehicles: by riding, by walking on, or both. */
    private class Round(n: Int) {
        val ride = IntArray(n) { NEVER }
        val walk = IntArray(n) { NEVER }
        val pattern = IntArray(n)
        val trip = IntArray(n)
        val shift = IntArray(n)
        val board = IntArray(n)
        val alight = IntArray(n)
        val walkedFrom = IntArray(n)
        fun arrival(s: Int) = minOf(ride[s], walk[s])
    }

    /** One search without the [banned] lines. One journey for each number of vehicles that pays off. */
    private fun search(access: IntArray, egress: IntArray, days: IntArray, time: Int, banned: Set<Int>): List<Journey> {
        val n = net.stopCount
        val best = IntArray(n) { NEVER }
        val rounds = ArrayList<Round>()
        var round = Round(n)
        rounds += round
        var marked = Ints()
        for (s in 0 until n) if (access[s] >= 0) {
            round.walk[s] = time + secondsFor(access[s].toDouble())
            best[s] = round.walk[s]
            marked.add(s)
        }

        var bestEnd = NEVER
        val journeys = ArrayList<Journey>()
        val first = IntArray(net.patternCount) { NEVER }
        val queue = Ints()
        for (k in 1..MAX_RIDES) {
            if (marked.size == 0) break
            queue.clear()
            for (m in 0 until marked.size) {
                val s = marked[m]
                for (c in net.callsFrom[s] until net.callsFrom[s + 1]) {
                    val p = net.callPattern[c]
                    if (first[p] == NEVER) queue.add(p)
                    if (net.calls[c] < first[p]) first[p] = net.calls[c]
                }
            }
            val before = round
            round = Round(n)
            rounds += round
            val slack = if (k == 1) 0 else CHANGE_SECONDS
            val reached = Ints()
            for (q in 0 until queue.size) {
                val p = queue[q]
                val begin = first[p]
                first[p] = NEVER
                if (net.patternLine[p] in banned) continue
                var trip = -1
                var shift = 0
                var board = 0
                val last = net.stopsFrom[p + 1] - 1
                for (at in begin..last) {
                    val s = net.patternStops[at]
                    var now = NEVER
                    if (trip >= 0) {
                        now = net.time(trip, at) + shift
                        if (now < best[s] && now < bestEnd) {
                            if (round.ride[s] == NEVER) reached.add(s)
                            round.ride[s] = now
                            round.pattern[s] = p
                            round.trip[s] = trip
                            round.shift[s] = shift
                            round.board[s] = board
                            round.alight[s] = at
                            best[s] = now
                        }
                    }
                    val ready = before.arrival(s)
                    if (at < last && ready != NEVER && ready + slack < now &&
                        firstTrip(p, at, ready + slack, days) < now
                    ) {
                        trip = foundTrip
                        shift = foundShift
                        board = at
                    }
                }
            }

            var endStop = -1
            for (r in 0 until reached.size) {
                val s = reached[r]
                if (egress[s] < 0) continue
                val end = round.ride[s] + secondsFor(egress[s].toDouble())
                if (end < bestEnd) {
                    bestEnd = end
                    endStop = s
                }
            }
            if (endStop >= 0) journeys += rebuild(rounds, k, endStop, access, egress, time, days)

            marked = Ints()
            for (r in 0 until reached.size) marked.add(reached[r])
            for (r in 0 until reached.size) {
                val s = reached[r]
                for (w in net.walksFrom[s] until net.walksFrom[s + 1]) {
                    val t = net.walkTo[w]
                    val there = round.ride[s] + net.walkSeconds[w]
                    if (there < best[t] && there < bestEnd) {
                        if (round.arrival(t) == NEVER) marked.add(t)
                        round.walk[t] = there
                        round.walkedFrom[t] = s
                        best[t] = there
                    }
                }
            }
        }
        return journeys
    }

    private fun rebuild(
        rounds: List<Round>, last: Int, endStop: Int, access: IntArray, egress: IntArray, time: Int, days: IntArray,
    ): Journey {
        val rides = ArrayList<Ride>()
        val changes = ArrayList<Int>() // walking seconds between rides, in reverse
        var s = endStop
        for (k in last downTo 1) {
            val r = rounds[k]
            val trip = r.trip[s]
            rides += Ride(
                r.pattern[s], trip, r.board[s], r.alight[s],
                net.time(trip, r.board[s]) + r.shift[s], net.time(trip, r.alight[s]) + r.shift[s],
            )
            s = net.patternStops[r.board[s]]
            if (k > 1) {
                val prior = rounds[k - 1]
                if (prior.walk[s] < prior.ride[s]) {
                    changes += prior.walk[s] - prior.ride[prior.walkedFrom[s]]
                    s = prior.walkedFrom[s]
                } else {
                    changes += 0
                }
            }
        }
        rides.reverse()
        changes.reverse()

        for (i in changes.indices) changes[i] = change(rides, i, changes[i])

        // Leave as late as possible while still making every connection.
        for (i in rides.size - 2 downTo 0) {
            rides[i] = latest(rides[i], rides[i + 1].start - changes[i] - CHANGE_SECONDS, days)
        }
        return journeyOf(rides, changes, access, egress, time, NEVER)
    }

    /** Puts the walks around the rides of a journey that starts at [time] or later and ends at [deadline] or before. */
    private fun journeyOf(rides: MutableList<Ride>, changes: List<Int>, access: IntArray, egress: IntArray, time: Int, deadline: Int): Journey {
        rides[0] = nearestBoard(rides[0], access, time)
        rides[rides.size - 1] = nearestAlight(rides.last(), egress, deadline)

        val legs = ArrayList<Leg>()
        val firstStop = net.patternStops[rides[0].board]
        val walk = access[firstStop]
        if (walk > AT_STOP) {
            val seconds = secondsFor(walk.toDouble())
            val start = maxOf(time, rides[0].start - seconds)
            legs += Walk(null, firstStop, walk, start, start + seconds)
        }
        rides.forEachIndexed { i, ride ->
            legs += ride
            val off = net.patternStops[ride.alight]
            if (i < rides.size - 1) {
                val on = net.patternStops[rides[i + 1].board]
                if (off != on) legs += Walk(off, on, (changes[i] * WALK_SPEED).toInt(), ride.end, ride.end + changes[i])
            } else {
                val rest = egress[off]
                if (rest > AT_STOP) legs += Walk(off, null, rest, ride.end, ride.end + secondsFor(rest.toDouble()))
            }
        }
        return Journey(legs)
    }

    /** How each stop can be left with a given number of vehicles still to come: by riding, by walking on, or both. */
    private class Back(n: Int) {
        val ride = IntArray(n) { TOO_LATE }
        val walk = IntArray(n) { TOO_LATE }
        val pattern = IntArray(n)
        val trip = IntArray(n)
        val shift = IntArray(n)
        val board = IntArray(n)
        val alight = IntArray(n)
        val walkTo = IntArray(n)
        fun departure(s: Int) = maxOf(ride[s], walk[s])
    }

    /**
     * [search] the other way round: from the stops where one can get off, back to those where one can get on. One
     * journey for each number of vehicles that pays off, which is one that leaves later. None starts before [time].
     */
    private fun searchBack(access: IntArray, egress: IntArray, days: IntArray, time: Int, deadline: Int, banned: Set<Int>): List<Journey> {
        val n = net.stopCount
        val best = IntArray(n) { TOO_LATE }
        val rounds = ArrayList<Back>()
        var round = Back(n)
        rounds += round
        var marked = Ints()
        for (s in 0 until n) if (egress[s] >= 0) {
            round.walk[s] = deadline - secondsFor(egress[s].toDouble())
            best[s] = round.walk[s]
            marked.add(s)
        }

        var bestStart = time - 1
        val journeys = ArrayList<Journey>()
        val end = IntArray(net.patternCount) { -1 }
        val queue = Ints()
        for (k in 1..MAX_RIDES) {
            if (marked.size == 0) break
            queue.clear()
            for (m in 0 until marked.size) {
                val s = marked[m]
                for (c in net.callsFrom[s] until net.callsFrom[s + 1]) {
                    val p = net.callPattern[c]
                    if (end[p] < 0) queue.add(p)
                    if (net.calls[c] > end[p]) end[p] = net.calls[c]
                }
            }
            val before = round
            round = Back(n)
            rounds += round
            val slack = if (k == 1) 0 else CHANGE_SECONDS
            val reached = Ints()
            for (q in 0 until queue.size) {
                val p = queue[q]
                val last = end[p]
                end[p] = -1
                if (net.patternLine[p] in banned) continue
                var trip = -1
                var shift = 0
                var alight = 0
                val begin = net.stopsFrom[p]
                for (at in last downTo begin) {
                    val s = net.patternStops[at]
                    var now = TOO_LATE
                    if (trip >= 0) {
                        now = net.time(trip, at) + shift
                        if (now > best[s] && now > bestStart) {
                            if (round.ride[s] == TOO_LATE) reached.add(s)
                            round.ride[s] = now
                            round.pattern[s] = p
                            round.trip[s] = trip
                            round.shift[s] = shift
                            round.board[s] = at
                            round.alight[s] = alight
                            best[s] = now
                        }
                    }
                    val ready = before.departure(s)
                    if (at > begin && ready != TOO_LATE && ready - slack > now && lastTrip(p, at, ready - slack, days) > now) {
                        trip = foundTrip
                        shift = foundShift
                        alight = at
                    }
                }
            }

            var startStop = -1
            for (r in 0 until reached.size) {
                val s = reached[r]
                if (access[s] < 0) continue
                val start = round.ride[s] - secondsFor(access[s].toDouble())
                if (start > bestStart) {
                    bestStart = start
                    startStop = s
                }
            }
            if (startStop >= 0) journeys += rebuildBack(rounds, k, startStop, access, egress, time, deadline, days)

            marked = Ints()
            for (r in 0 until reached.size) marked.add(reached[r])
            for (r in 0 until reached.size) {
                val s = reached[r]
                for (w in net.walksFrom[s] until net.walksFrom[s + 1]) { // every walk is there for both directions
                    val t = net.walkTo[w]
                    val there = round.ride[s] - net.walkSeconds[w]
                    if (there > best[t] && there > bestStart) {
                        if (round.departure(t) == TOO_LATE) marked.add(t)
                        round.walk[t] = there
                        round.walkTo[t] = s
                        best[t] = there
                    }
                }
            }
        }
        return journeys
    }

    private fun rebuildBack(
        rounds: List<Back>, first: Int, startStop: Int, access: IntArray, egress: IntArray, time: Int, deadline: Int, days: IntArray,
    ): Journey {
        val rides = ArrayList<Ride>()
        val changes = ArrayList<Int>() // walking seconds between rides
        var s = startStop
        for (k in first downTo 1) {
            val r = rounds[k]
            val trip = r.trip[s]
            rides += Ride(
                r.pattern[s], trip, r.board[s], r.alight[s],
                net.time(trip, r.board[s]) + r.shift[s], net.time(trip, r.alight[s]) + r.shift[s],
            )
            s = net.patternStops[r.alight[s]]
            if (k > 1) {
                val next = rounds[k - 1]
                if (next.walk[s] > next.ride[s]) {
                    changes += next.ride[next.walkTo[s]] - next.walk[s]
                    s = next.walkTo[s]
                } else {
                    changes += 0
                }
            }
        }
        for (i in changes.indices) changes[i] = change(rides, i, changes[i])

        // Leave as late as possible, also with a bus that overtakes the one that was found.
        val walk = secondsFor(egress[net.patternStops[rides.last().alight]].toDouble())
        rides[rides.size - 1] = latest(rides.last(), deadline - walk, days)
        for (i in rides.size - 2 downTo 0) rides[i] = latest(rides[i], rides[i + 1].start - changes[i] - CHANGE_SECONDS, days)

        // From then on, wait as little as possible.
        for (i in changes.indices) rides[i + 1] = soonest(rides[i + 1], rides[i].end + changes[i] + CHANGE_SECONDS, days)
        return journeyOf(rides, changes, access, egress, time, deadline)
    }

    /** What to add to the times of a trip, which count from its own midnight. */
    private fun shiftOf(ride: Ride) = ride.start - net.time(ride.trip, ride.board)

    // The search gets on a vehicle at the first stop where that is possible, and off where it arrives first. The same
    // vehicle may stop closer. In the three choices below, a minute on foot counts as much as two on the way.

    /** Gets on the same vehicle where that saves the most. */
    private fun nearestBoard(ride: Ride, access: IntArray, time: Int): Ride {
        val shift = shiftOf(ride)
        fun leaves(at: Int) = net.time(ride.trip, at) + shift
        fun walk(at: Int) = access[net.patternStops[at]].let { if (it < 0) NEVER else secondsFor(it.toDouble()) }
        var best = ride.board
        for (at in net.stopsFrom[ride.pattern] until ride.alight) {
            val walk = walk(at)
            if (walk == NEVER || time + walk > leaves(at)) continue
            if (2 * walk - leaves(at) < 2 * walk(best) - leaves(best)) best = at
        }
        return ride.copy(board = best, start = leaves(best))
    }

    /** Gets off the same vehicle where that saves the most, but not where it would be too late. */
    private fun nearestAlight(ride: Ride, egress: IntArray, deadline: Int): Ride {
        val shift = shiftOf(ride)
        fun arrives(at: Int) = net.time(ride.trip, at) + shift
        fun walk(at: Int) = egress[net.patternStops[at]].let { if (it < 0) NEVER else secondsFor(it.toDouble()) }
        var best = ride.alight
        for (at in ride.board + 1 until net.stopsFrom[ride.pattern + 1]) {
            val walk = walk(at)
            if (walk == NEVER || arrives(at) > deadline - walk) continue
            if (2 * walk + arrives(at) < 2 * walk(best) + arrives(best)) best = at
        }
        return ride.copy(alight = best, end = arrives(best))
    }

    /** Changes between two vehicles where the walk is shortest. It takes [walk] seconds so far. Returns what it takes then. */
    private fun change(rides: MutableList<Ride>, i: Int, walk: Int): Int {
        if (walk == 0) return 0
        val a = rides[i]
        val b = rides[i + 1]
        val shiftA = shiftOf(a)
        val shiftB = shiftOf(b)
        val boards = HashMap<Int, Int>() // the last time that the second vehicle is at a stop
        for (at in net.stopsFrom[b.pattern] until b.alight) boards[net.patternStops[at]] = at
        var best = walk
        var off = a.alight
        var on = b.board
        for (at in a.board + 1 until net.stopsFrom[a.pattern + 1]) {
            val ready = net.time(a.trip, at) + shiftA + CHANGE_SECONDS
            fun offer(stop: Int, seconds: Int) {
                val board = boards[stop] ?: return
                if (seconds >= best || ready + seconds > net.time(b.trip, board) + shiftB) return
                best = seconds
                off = at
                on = board
            }
            val stop = net.patternStops[at]
            offer(stop, 0)
            for (w in net.walksFrom[stop] until net.walksFrom[stop + 1]) offer(net.walkTo[w], net.walkSeconds[w])
        }
        rides[i] = a.copy(alight = off, end = net.time(a.trip, off) + shiftA)
        rides[i + 1] = b.copy(board = on, start = net.time(b.trip, on) + shiftB)
        return best
    }

    private fun latest(ride: Ride, deadline: Int, days: IntArray): Ride {
        var best = ride
        for (d in 0..2) {
            val shift = (d - 1) * DAY
            for (t in net.tripsFrom[ride.pattern] until net.tripsFrom[ride.pattern + 1]) {
                if (net.tripDays[t].toInt() and days[d] == 0) continue
                val start = net.time(t, ride.board) + shift
                val end = net.time(t, ride.alight) + shift
                if (start > best.start && end <= deadline) best = ride.copy(trip = t, start = start, end = end)
            }
        }
        return best
    }

    /** The first trip of the same way that leaves when someone is [ready] there, and arrives no later than this one. */
    private fun soonest(ride: Ride, ready: Int, days: IntArray): Ride {
        var best = ride
        for (d in 0..2) {
            val shift = (d - 1) * DAY
            for (t in net.tripsFrom[ride.pattern] until net.tripsFrom[ride.pattern + 1]) {
                if (net.tripDays[t].toInt() and days[d] == 0) continue
                val start = net.time(t, ride.board) + shift
                val end = net.time(t, ride.alight) + shift
                if (start in ready until best.start && end <= best.end) best = ride.copy(trip = t, start = start, end = end)
            }
        }
        return best
    }

    /** Only the stops that are close, or null if there are no others. */
    private fun closeOf(walks: IntArray): IntArray? {
        val most = maxOf(CLOSE_METRES, (walks.filter { it >= 0 }.minOrNull() ?: return null) + CLOSE_MORE)
        return if (walks.none { it > most }) null else IntArray(walks.size) { if (walks[it] > most) -1 else walks[it] }
    }

    /** Several sensible journeys. Those that arrive early with few changes and little walking come first, and a long walk comes last. */
    fun plan(from: Point, to: Point, date: LocalDate, time: Int, limit: Int = 6, rare: Boolean = true): List<Journey> {
        val days = daysAround(date)
        return choose(from, to, date, limit, rare, time, { it.end }, { time to time + it }) { access, egress, banned -> search(access, egress, days, time, banned) }
    }

    /** The same for someone who wants to be there by [deadline]: those that leave late come first. None starts before [time]. */
    fun planBy(from: Point, to: Point, date: LocalDate, deadline: Int, time: Int, limit: Int = 6, rare: Boolean = true): List<Journey> {
        val days = daysAround(date)
        // Looking back finds when to leave at the latest, but not whether that takes longer than it has to.
        val onward = { access: IntArray, egress: IntArray, banned: Set<Int>, start: Int -> search(access, egress, days, maxOf(time, start - 60), banned).filter { it.end <= deadline } }
        return choose(from, to, date, limit, rare, -deadline, { -it.start }, { deadline - it to deadline }, onward) { access, egress, banned -> searchBack(access, egress, days, time, deadline, banned) }
            .filter { it.start >= time }
    }

    private fun daysAround(date: LocalDate) = intArrayOf(dayBit(date.minusDays(1)), dayBit(date), dayBit(date.plusDays(1)))

    /**
     * Searches several times and keeps what is sensible. [late] says how late a journey is for someone who wants to
     * arrive early, or how early for someone who wants to leave late, on a scale that begins at [zero]. [walking]
     * gives the start and the end of a walk all the way that takes some seconds. [rare] adds lines that run rarely, which
     * takes longer and is of no use to someone who only wants the first journey. [onward] finds the soonest arrival for
     * those who leave at some time, where [search] does not do that itself.
     */
    @Synchronized private fun choose(
        from: Point, to: Point, date: LocalDate, limit: Int, rare: Boolean, zero: Int, late: (Journey) -> Int, walking: (Int) -> Pair<Int, Int>,
        onward: ((IntArray, IntArray, Set<Int>, Int) -> List<Journey>)? = null,
        search: (IntArray, IntArray, Set<Int>) -> List<Journey>,
    ): List<Journey> {
        val found = LinkedHashMap<List<Any>, Journey>()
        fun keep(j: Journey) {
            // The same stops with another line is the same journey; the app names the other lines.
            val key = j.rides.map { net.patternStops[it.board] to net.patternStops[it.alight] }
            val old = found[key]
            if (old == null || late(j) < late(old)) found[key] = j
        }

        val straight = from.metresTo(to)
        val feet = Feet(from, if (straight <= WALK_FAR_METRES) WALK_FAR_METRES else ACCESS_METRES)
        val last = Feet(to, ACCESS_METRES)
        val access = walks(feet, from)
        val egress = walks(last, to)
        val main = search(access, egress, emptySet())
        main.forEach(::keep)
        // Alternatives: what if one ride of the best journeys were not possible? Every line between
        // its two stops is left out, or the next bus from the same stop would be the only answer.
        val rides = main.reversed().flatMap { j -> j.rides.map { net.patternStops[it.board] to net.patternStops[it.alight] } }
        for (lines in rides.distinct().map { (a, b) -> net.linesBetween(a, b) }.distinct().take(4)) {
            search(access, egress, lines).forEach(::keep)
        }

        // The fastest journeys may hide one that is a little slower and has much less walking.
        val near = closeOf(access)
        val nearEnd = closeOf(egress)
        if (near != null || nearEnd != null) search(near ?: access, nearEnd ?: egress, emptySet()).forEach(::keep)

        val metres = if (straight <= WALK_FAR_METRES) feet.metres(to) else null
        val walk = metres?.let { walking(secondsFor(it)).let { (start, end) -> Journey(listOf(Walk(null, null, it.toInt(), start, end))) } }
        val far = walk != null && walk.walkTime > WALK_LAST
        val journeys = ArrayList(found.values)
        if (walk != null && !far) journeys += walk
        val best = journeys.minOfOrNull(late)
        // A long walk stands behind the rides and has no say in which of them are too late.
        val also = listOfNotNull(walk.takeIf { far && (best == null || metres!! <= WALK_ONLY_METRES || late(it!!) <= best + WALK_LATER) })
        val tolerable = if (best == null) 0 else best + maxOf(1200, (best - zero) / 2)
        val sensible = journeys.filter { j -> late(j) <= tolerable && (journeys + also).none { it !== j && beats(it, j) } }
            .sortedWith(compareBy({ late(it) + burden(it) }, late, { it.rides.size }, { -it.start }))
        val shown = sensible.take(limit - also.size)
        val more = if (!rare) emptyList() else rarely(shown, found.values, date, late) { banned, most ->
            val ways = listOf(access to egress, (near ?: access) to (nearEnd ?: egress)).take(if (near == null && nearEnd == null) 1 else 2)
            ways.flatMap { (a, b) ->
                val all = search(a, b, banned)
                val last = all.lastOrNull { it.rides.size <= most }
                all + if (onward == null || last == null) emptyList() else onward(a, b, banned, last.start)
            }
        }
        return (shown + more + also)
            .map { j -> if (streets == null) j else withPaths(j, feet, last, to) }
    }

    /**
     * Journeys with lines that run rarely. They leave or arrive long before or after the best one, so a search for the best
     * hides them, and still they can be the ones that people like. They come after those that are [shown] and are not
     * much worse: no more changes, little walking, and something else than what is there already. [found] is what earlier
     * searches brought, and [search] leaves out some lines and looks for journeys with at most so many vehicles. Nobody
     * takes them for the time at which they leave, so the quick ones are best.
     */
    private fun rarely(shown: List<Journey>, found: Collection<Journey>, date: LocalDate, late: (Journey) -> Int, search: (banned: Set<Int>, most: Int) -> List<Journey>): List<Journey> {
        val first = shown.firstOrNull()?.takeIf { it.rides.isNotEmpty() } ?: return emptyList()
        val room = minOf(RARE_MOST, RARE_CARDS - shown.size)
        if (room <= 0) return emptyList()
        fun line(j: Journey) = net.patternLine[j.rides[0].pattern]
        fun fits(j: Journey) = j.rides.size in 1..first.rides.size
        val all = ArrayList(found.filter(::fits))
        // Only the line itself is left out, and not all that go the same way: one of those may be what is looked for.
        val known = shown.filter { it.rides.isNotEmpty() }.mapTo(HashSet(), ::line)
        for (i in 1..RARE_SEARCHES) {
            val next = search(known, first.rides.size).filter(::fits)
            all += next
            if (!known.addAll(next.map(::line))) break
        }
        val most = shown.minOf(late) + RARE_LATER
        val out = ArrayList<Journey>()
        for (j in all.filter { late(it) <= most && it.walkTime <= maxOf(WALK_LAST, first.walkTime) }.sortedBy { it.end - it.start + burden(it) }) {
            if (out.size < room && (shown + out).none { beats(it, j) || says(it, j, date) }) out += j
        }
        return out
    }

    /** Whether someone who reads the lines of [card] knows about [j] already. A card names all lines that do as well as its own. */
    private fun says(card: Journey, j: Journey, date: LocalDate): Boolean {
        if (card.rides.size != j.rides.size) return false
        val names = j.rides.map { net.line(it.pattern).name }
        return card.legs.indices.filter { card.legs[it] is Ride }.withIndex().all { (i, leg) ->
            names[i] == net.line(card.rides[i].pattern).name || names[i] in board.asGood(card, leg, date)
        }
    }

    /** A journey whose walks have no path yet, with the ways along the streets. */
    fun withPaths(j: Journey, from: Point, to: Point): Journey {
        return if (streets == null) j else withPaths(j, Feet(from, WALK_FAR_METRES), Feet(to, ACCESS_METRES), to)
    }

    private fun withPaths(j: Journey, first: Feet, last: Feet, to: Point) =
        Journey(j.legs.map { if (it is Walk) it.copy(path = way(it, first, last, to)) else it })

    /** Where a walk goes, along the streets. */
    private fun way(walk: Walk, first: Feet, last: Feet, to: Point): List<Point> {
        val a = walk.from
        val b = walk.to
        if (a == null) return first.path(if (b == null) to else net.stopPoint[b])
        if (b == null) return last.path(net.stopPoint[a]).asReversed()
        // Stations are often joined below the ground, which the streets do not show.
        val below = listOf(a, b).all { net.stopMode[it] == Mode.METRO || net.stopMode[it] == Mode.RAIL }
        return if (below) listOf(net.stopPoint[a], net.stopPoint[b]) else Feet(net.stopPoint[a], ACCESS_METRES).path(net.stopPoint[b])
    }

    /** What a journey asks of people besides its time: walking, which counts twice and more, and changes. */
    private fun burden(j: Journey) = j.walkTime + maxOf(0, j.walkTime - WALK_ENOUGH) + CHANGE_COSTS * maxOf(0, j.rides.size - 1)

    /** No worse in any way that matters, and clearly better in one. */
    private fun beats(a: Journey, b: Journey): Boolean {
        val noWorse = a.end <= b.end && a.start >= b.start &&
            a.rides.size <= b.rides.size && a.walkMetres <= b.walkMetres + 100
        return noWorse && (a.rides.size < b.rides.size || b.end - a.end >= 300 || a.start - b.start >= 300)
    }
}
