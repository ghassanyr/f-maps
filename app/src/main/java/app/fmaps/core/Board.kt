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

    /** The next departures from a stop, in seconds after midnight of [date]. */
    fun next(patterns: List<Int>, stop: Int, date: LocalDate, time: Int, count: Int): List<Int> {
        val found = sortedSetOf<Int>()
        for (p in patterns) for (at in net.stopsFrom[p] until net.stopsFrom[p + 1] - 1) {
            if (net.patternStops[at] != stop) continue
            for (d in -1L..1L) {
                val day = Router.dayBit(date.plusDays(d))
                for (t in net.tripsFrom[p] until net.tripsFrom[p + 1]) {
                    val leaves = net.time(t, at) + d.toInt() * 86_400
                    if (leaves >= time && net.tripDays[t].toInt() and day != 0) found += leaves
                }
            }
        }
        return found.take(count)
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
}
