package app.fmaps.core

import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.math.abs

/**
 * One line in one direction at a stop. [calls] are its departures from a little while ago on, soonest
 * first; [positions] says where the stop is in each of its patterns.
 */
class Service(val stop: Int, val line: Int, val direction: String, val towards: String, val calls: List<Board.Call>, val positions: Map<Int, Int>)

/** The next vehicle at a stop, in [seconds] from now. [bus] is null if only the timetable speaks for it. */
class Next(val seconds: Int, val bus: Bus?)

/** What comes to a stop, from the timetable and from live buses. */
class Stops(private val net: Network, private val board: Board) {
    /** Which lines leave a stop until an hour after [second] of [date], soonest first. */
    fun services(stop: Int, date: LocalDate, second: Int): List<Service> =
        board.calls(stop, date, second - LATE, second + AHEAD)
            .groupBy { net.patternLine[it.pattern] to directionOf(it.pattern) }
            .map { (key, calls) ->
                val (line, direction) = key
                val positions = (net.callsFrom[stop] until net.callsFrom[stop + 1])
                    .filter { net.patternLine[net.callPattern[it]] == line && directionOf(net.callPattern[it]) == direction }
                    .associate { net.callPattern[it] to net.calls[it] }
                val next = calls.firstOrNull { it.time >= second } ?: calls.last()
                Service(stop, line, direction, net.patternHeadsign[next.pattern], calls, positions)
            }
            .sortedBy { s -> s.calls.firstOrNull { it.time >= second }?.time ?: Int.MAX_VALUE }

    private fun directionOf(pattern: Int) = Live.direction(net.patternCode[pattern]).ifEmpty { net.patternHeadsign[pattern] }

    /**
     * The stops worth showing to someone who can walk to all of [walks], (stop, metres), nearest first. A
     * stop whose lines all leave from a nearer one too is left out. The two nearest stations and piers
     * always have a place: they matter more than one more bus stop around the corner.
     */
    fun worthwhile(walks: List<Pair<Int, Int>>, date: LocalDate, second: Int, most: Int): List<Near> {
        val seen = HashSet<Pair<Int, String>>()
        val out = ArrayList<Near>()
        for ((stop, metres) in walks) {
            val services = services(stop, date, second).filter { s -> s.calls.any { it.time >= second } }
            // The order matters: every line must be noted, not only the first new one.
            val new = services.filter { seen.add(it.line to it.direction) }
            if (new.isNotEmpty()) out += Near(stop, metres, services)
        }
        val (bus, stations) = out.partition { net.stopMode[it.stop] == Mode.BUS }
        val first = stations.take(minOf(2, most))
        return (first + bus.take(most - first.size)).sortedBy { it.metres }
    }

    class Near(val stop: Int, val metres: Int, val services: List<Service>)

    /**
     * When the next vehicles of a service come. A live bus takes the place of the departure in the
     * timetable that is closest to it. A departure that should be on its way by now, before a live bus,
     * but of which nothing is seen is left out. [buses] is null as long as nothing is known about them.
     */
    fun next(service: Service, buses: List<Bus>?, date: LocalDate, now: LocalDateTime): List<Next> {
        val second = secondOf(date, now)
        val live = if (buses == null) emptyList() else live(service, buses, date, now, second)
        val left = ArrayList(service.calls)
        for (c in live) left.minByOrNull { abs(it.time - second - c.seconds) }
            ?.takeIf { abs(it.time - second - c.seconds) <= LATE }?.let(left::remove)
        val last = live.lastOrNull()?.seconds ?: -1
        val planned = left.filter { c ->
            val started = c.time - net.offset(c.trip, c.at) < second - Live.CURRENT
            c.time >= second && (c.time - second > last || !started)
        }
        return (live.map { Next(it.seconds, it.bus) } + planned.map { Next(it.time - second, null) }).sortedBy { it.seconds }
    }

    private fun live(service: Service, buses: List<Bus>, date: LocalDate, now: LocalDateTime, second: Int): List<Coming> =
        buses.filter { Live.direction(it.route) == service.direction }
            .groupBy { net.patternWithCode(it.route) ?: service.calls.first().pattern }
            .flatMap { (pattern, own) ->
                // A bus on a way that does not pass this stop is no use here.
                val at = service.positions[pattern] ?: return@flatMap emptyList()
                val trip = (net.tripsFrom[pattern] until net.tripsFrom[pattern + 1]).minBy { abs(net.time(it, at) - second) }
                val first = net.stopsFrom[pattern]
                val starts = board.next(listOf(pattern), net.patternStops[first], date, second - 120, 5).map { it - second }
                Live.coming(net, pattern, trip, at, own, now, starts)
            }.sortedBy { it.seconds }

    /** The live buses that are still on their way to a ride, soonest first. */
    private fun coming(ride: Ride, buses: List<Bus>, date: LocalDate, now: LocalDateTime): List<Coming> {
        val second = secondOf(date, now)
        // A bus may be up to two minutes late to leave its first stop.
        val starts = board.next(listOf(ride.pattern), net.patternStops[net.stopsFrom[ride.pattern]], date, second - 120, 5).map { it - second }
        return Live.coming(net, ride, buses, now, starts)
    }

    /** The first bus that someone can catch, and the last one before it, which they cannot. */
    class Catch(val mine: Coming?, val missed: Coming?)

    /** For someone who can be at the stop in [ready] seconds. In a hurry it takes them a little less. */
    fun catch(ride: Ride, buses: List<Bus>, date: LocalDate, now: LocalDateTime, ready: Int): Catch {
        val (missed, mine) = coming(ride, buses, date, now).partition { it.seconds < ready - HURRY }
        return Catch(mine.firstOrNull(), missed.lastOrNull())
    }

    /** The live bus that is most likely the one of a planned ride: the closest in time, if it is close enough. */
    fun due(ride: Ride, buses: List<Bus>, date: LocalDate, now: LocalDateTime): Coming? {
        val left = ride.start - secondOf(date, now)
        return coming(ride, buses, date, now).minByOrNull { abs(it.seconds - left) }?.takeIf { abs(it.seconds - left) <= LATE / 2 }
    }

    companion object {
        private const val HURRY = 60

        /** A bus may be this many seconds late and still belong to its departure. */
        const val LATE = 1200
        const val AHEAD = 3600

        fun secondOf(date: LocalDate, now: LocalDateTime) = java.time.Duration.between(date.atStartOfDay(), now).seconds.toInt()
    }
}
