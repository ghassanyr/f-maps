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

    /** Other lines that also go from the first stop of a ride to its last one. */
    fun alternatives(ride: Ride): List<String> =
        net.linesBetween(net.patternStops[ride.board], net.patternStops[ride.alight])
            .map { net.lines[it].name }.distinct() - net.line(ride.pattern).name
}
