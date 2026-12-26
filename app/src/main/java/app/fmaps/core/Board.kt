package app.fmaps.core

import java.time.LocalDate

/** Questions about a single line: its directions and its departures from a stop. */
class Board(private val net: Network) {
    /** One way along a line: the usual pattern, and all patterns that go the same way. */
    class Direction(val main: Int, val patterns: List<Int>, val towards: String)

    fun directions(line: Int): List<Direction> = (0 until net.patternCount).filter { net.patternLine[it] == line }
        .groupBy { Live.direction(net.patternCode[it]).ifEmpty { net.patternHeadsign[it] } }
        .map { (_, patterns) ->
            val main = patterns.maxBy { net.tripsFrom[it + 1] - net.tripsFrom[it] }
            Direction(main, patterns, net.stopName[net.patternStops[net.stopsFrom[main + 1] - 1]])
        }.sortedByDescending { it.patterns.sumOf { p -> net.tripsFrom[p + 1] - net.tripsFrom[p] } }

    /** All times a pattern leaves position [at], from the day before [date] on, in seconds after midnight of [date]. */
    private inline fun departures(pattern: Int, at: Int, date: LocalDate, lastDay: Int, found: (Int) -> Unit) {
        for (d in -1..lastDay) {
            val day = Router.dayBit(date.plusDays(d.toLong()))
            for (t in net.tripsFrom[pattern] until net.tripsFrom[pattern + 1]) {
                if (net.tripDays[t].toInt() and day != 0) found(net.time(t, at) + d * 86_400)
            }
        }
    }

    /** The next departures from a stop, in seconds after midnight of [date]. */
    fun next(patterns: List<Int>, stop: Int, date: LocalDate, time: Int, count: Int): List<Int> {
        val found = sortedSetOf<Int>()
        for (p in patterns) for (at in net.stopsFrom[p] until net.stopsFrom[p + 1] - 1) {
            if (net.patternStops[at] == stop) departures(p, at, date, 1) { if (it >= time) found += it }
        }
        return found.take(count)
    }

    /** A departure from a stop: [at] is its place in [Network.patternStops], [time] in seconds after midnight. */
    class Call(val pattern: Int, val trip: Int, val at: Int, val time: Int)

    /** Everything that leaves a stop between two times of [date], soonest first. What ends there does not count. */
    fun calls(stop: Int, date: LocalDate, from: Int, until: Int): List<Call> {
        val found = ArrayList<Call>()
        for (c in net.callsFrom[stop] until net.callsFrom[stop + 1]) {
            val p = net.callPattern[c]
            val at = net.calls[c]
            if (at == net.stopsFrom[p + 1] - 1) continue
            for (d in -1..1) {
                val day = Router.dayBit(date.plusDays(d.toLong()))
                for (t in net.tripsFrom[p] until net.tripsFrom[p + 1]) {
                    if (net.tripDays[t].toInt() and day == 0) continue
                    val time = net.time(t, at) + d * 86_400
                    if (time in from..until) found += Call(p, t, at, time)
                }
            }
        }
        return found.sortedBy { it.time }
    }

    class Departure(val line: Line, val time: Int)

    /**
     * What to take after missing a ride: the next departure, by any line, that goes from its first stop
     * to its last one. Null if there is none up to two days after [date], the day the ride is counted from.
     */
    fun after(ride: Ride, date: LocalDate): Departure? {
        var line = -1
        var best = Int.MAX_VALUE
        for (c in net.callsBetween(net.patternStops[ride.board], net.patternStops[ride.alight])) {
            val p = net.callPattern[c]
            departures(p, net.calls[c], date, 2) {
                // Another line in the same minute is no help to someone who is late.
                if (it / 60 > ride.start / 60 && it < best) {
                    best = it
                    line = net.patternLine[p]
                }
            }
        }
        return if (line < 0) null else Departure(net.lines[line], best)
    }

    /** Days that share one timetable: 0 is Monday. [times] are seconds after midnight and may pass 24 hours. */
    class DayGroup(val first: Int, val last: Int, val times: List<Int>)

    /** All departures from a stop for the whole week, with neighbouring days that are the same joined. */
    fun week(patterns: List<Int>, stop: Int): List<DayGroup> {
        val days = List(7) { sortedSetOf<Int>() }
        for (p in patterns) for (at in net.stopsFrom[p] until net.stopsFrom[p + 1] - 1) {
            if (net.patternStops[at] != stop) continue
            for (t in net.tripsFrom[p] until net.tripsFrom[p + 1]) {
                val leaves = net.time(t, at) / 60 * 60
                for (d in 0..6) if (net.tripDays[t].toInt() shr d and 1 == 1) days[d] += leaves
            }
        }
        val groups = ArrayList<DayGroup>()
        days.forEachIndexed { d, times ->
            val before = groups.lastOrNull()
            if (before != null && before.times == times.toList()) groups[groups.size - 1] = DayGroup(before.first, d, before.times)
            else groups += DayGroup(d, d, times.toList())
        }
        return groups
    }

    /** Other lines that also go from the first stop of a ride to its last one. */
    fun alternatives(ride: Ride): List<String> =
        net.linesBetween(net.patternStops[ride.board], net.patternStops[ride.alight])
            .map { net.lines[it].name }.distinct() - net.line(ride.pattern).name

    /**
     * Those of them that do as well for the ride at [leg], so that people can take whichever comes first. They can be
     * reached after what comes before the ride, and they are in time for what comes after it.
     */
    fun asGood(j: Journey, leg: Int, date: LocalDate): List<String> {
        val ride = j.legs[leg] as Ride
        val before = j.legs.subList(0, leg)
        val after = j.legs.subList(leg + 1, j.legs.size)
        val ready = if (before.none { it is Ride }) ride.start - AS_GOOD else before.last().end
        val next = after.firstOrNull { it is Ride }
        val deadline = if (next == null) ride.end + AS_GOOD else next.start - after.takeWhile { it is Walk }.sumOf { it.end - it.start }
        val goal = net.patternStops[ride.alight]
        val found = LinkedHashSet<String>()
        for (c in net.callsBetween(net.patternStops[ride.board], goal)) {
            val p = net.callPattern[c]
            val at = net.calls[c]
            val off = (at + 1 until net.stopsFrom[p + 1]).first { net.patternStops[it] == goal }
            for (d in -1..1) {
                val day = Router.dayBit(date.plusDays(d.toLong()))
                val shift = d * 86_400
                for (t in net.tripsFrom[p] until net.tripsFrom[p + 1]) {
                    if (net.tripDays[t].toInt() and day != 0 && net.time(t, at) + shift in ready..ride.start + AS_GOOD && net.time(t, off) + shift <= deadline) found += net.line(p).name
                }
            }
        }
        return found.toList() - net.line(ride.pattern).name
    }

    private companion object {
        /** So many seconds more or less do not matter to someone who can take one of several lines. */
        const val AS_GOOD = 600
    }
}
