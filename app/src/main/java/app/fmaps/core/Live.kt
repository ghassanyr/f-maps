package app.fmaps.core

import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** [door] is the number painted beside the door of a bus, which tells it from the others of its line. */
class Bus(
    val point: Point, val route: String, val towards: String,
    val nearStop: String, val seen: LocalDateTime, val door: String = "",
) {
    /** Seconds since the bus reported this position. */
    fun age(now: LocalDateTime) = Duration.between(seen, now).seconds.coerceAtLeast(0).toInt()
}

/**
 * A live bus on its way to the stop where a ride begins: how many stops and about how many seconds
 * are left. [waiting] means that it stands at the first stop of the line until its departure.
 */
class Coming(val bus: Bus, val stops: Int, val seconds: Int, val waiting: Boolean)

/**
 * Decides which lines may be asked about now. IBB refuses after about 100 questions in five minutes, so
 * each line gets one a minute at most, and all lines together [PER_MINUTE].
 */
class Turns {
    private val asked = LinkedHashMap<String, Long>()

    /** Those of [lines] whose turn it is at [now], in milliseconds. They count as asked from then on. */
    fun take(lines: List<String>, now: Long): List<String> {
        asked.values.removeAll { now - it >= AGAIN }
        return lines.distinct().filter { it !in asked }.take(PER_MINUTE - asked.size).onEach { asked[it] = now }
    }

    companion object {
        const val PER_MINUTE = 12
        const val AGAIN = 60_000L
    }
}

/** IETT's live position service: the request text and the reading of its reply. */
object Live {
    const val URL = "https://api.ibb.gov.tr/iett/FiloDurum/SeferGerceklesme.asmx"
    const val ACTION = "\"http://tempuri.org/GetHatOtoKonum_json\""

    /** Up to this many seconds old, a position tells where a bus is now; up to [USABLE], where it was. */
    const val CURRENT = 180
    const val USABLE = 600

    /** How near a bus is, in steps that are worth saying aloud: more than 10, 5 and 2 minutes, less than that, and now. */
    fun stage(seconds: Int) = when {
        seconds < 60 -> 0
        seconds < 150 -> 1
        seconds < 330 -> 2
        seconds < 630 -> 3
        else -> 4
    }

    private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val ENTRY = Regex("""\{[^{}]*\}""")
    private val FIELD = Regex("\"(\\w+)\"\\s*:\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^,}\\s]+))")
    private val ESCAPE = Regex("""\\u([0-9a-fA-F]{4})|\\(.)""")

    fun request(line: String): String {
        val safe = line.replace("&", "&amp;").replace("<", "&lt;")
        return """<?xml version="1.0" encoding="utf-8"?><soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/">""" +
            """<soap:Body><GetHatOtoKonum_json xmlns="http://tempuri.org/"><HatKodu>$safe</HatKodu></GetHatOtoKonum_json>""" +
            """</soap:Body></soap:Envelope>"""
    }

    /** The reply is a flat JSON list inside XML. Entries without a usable position are left out. */
    fun parse(reply: String): List<Bus> {
        val json = reply.substringAfter("<GetHatOtoKonum_jsonResult>", "").substringBefore("</GetHatOtoKonum_jsonResult>")
        require(json.trim().startsWith("[")) { "unexpected reply" }
        return ENTRY.findAll(json).mapNotNull { entry ->
            val f = FIELD.findAll(entry.value)
                .associate { it.groupValues[1] to unescape(it.groupValues[2] + it.groupValues[3]) }
            val lat = f["enlem"]?.toDoubleOrNull() ?: return@mapNotNull null
            val lon = f["boylam"]?.toDoubleOrNull() ?: return@mapNotNull null
            val seen = runCatching { LocalDateTime.parse(f["son_konum_zamani"], TIME) }.getOrNull()
                ?: return@mapNotNull null
            if (lat !in 40.5..41.8 || lon !in 27.8..30.2) return@mapNotNull null
            Bus(
                Point(lat, lon), f["guzergahkodu"].orEmpty(), f["yon"].orEmpty(),
                f["yakinDurakKodu"].orEmpty(), seen, f["kapino"].orEmpty(),
            )
        }.toList()
    }

    private fun unescape(s: String) = ESCAPE.replace(s) { m ->
        val code = m.groupValues[1]
        Regex.escapeReplacement(if (code != "") code.toInt(16).toChar().toString() else m.groupValues[2])
    }.replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    /** "500T_D_D0" -> "D": the direction in a route code, or "" if it has another form. */
    fun direction(route: String) = route.split("_").let { if (it.size >= 3) it[it.size - 2] else "" }

    fun sameDirection(a: String, b: String) = a == b || direction(a).let { it != "" && it == direction(b) }

    /** Which stop of a pattern a bus is at, counted from 0, or null if it is not on this pattern. */
    fun stopIndex(net: Network, pattern: Int, bus: Bus): Int? {
        if (!sameDirection(bus.route, net.patternCode[pattern])) return null
        val stops = net.stopsOf(pattern)
        val named = stops.indexOfFirst { net.stopCode[it] == bus.nearStop }
        if (named >= 0) return named
        val nearest = stops.indices.minByOrNull { net.stopPoint[stops[it]].metresTo(bus.point) } ?: return null
        return nearest.takeIf { net.stopPoint[stops[it]].metresTo(bus.point) < 600 }
    }

    /** Whether a bus goes from the first stop of a ride to its last one. Some end early or take another way. */
    private fun serves(net: Network, ride: Ride, bus: Bus): Boolean {
        val own = net.patternWithCode(bus.route)
        return own == null || net.callsBetween(net.patternStops[ride.board], net.patternStops[ride.alight]).any { net.callPattern[it] == own }
    }

    /**
     * The buses that are still on their way to a ride, soonest first. The time left comes from the
     * timetable and does not know about traffic. [starts] are the next departures from the line's first
     * stop, in seconds from [now]; buses that wait there leave one after the other.
     */
    fun coming(net: Network, ride: Ride, buses: List<Bus>, now: LocalDateTime, starts: List<Int>): List<Coming> =
        coming(net, ride.pattern, ride.trip, ride.board, buses.filter { serves(net, ride, it) }, now, starts)

    /** The same for the stop at [position] of a pattern, wherever the buses go from there. [trip] tells how long they take. */
    fun coming(net: Network, pattern: Int, trip: Int, position: Int, buses: List<Bus>, now: LocalDateTime, starts: List<Int>): List<Coming> {
        val first = net.stopsFrom[pattern]
        val at = position - first
        val known = buses.filter { it.age(now) <= USABLE }
            .mapNotNull { b -> stopIndex(net, pattern, b)?.takeIf { it <= at }?.let { it to b } }
        val (waiting, moving) = known.partition { it.first == 0 }
        val reach = net.offset(trip, position)
        val leaving = waiting.map { it.second }.zip(starts) { b, start -> Coming(b, at, start.coerceAtLeast(0) + reach, true) }
        val driving = moving.mapNotNull { (i, b) ->
            val left = reach - net.offset(trip, first + i) - b.age(now)
            // Long overdue: it has most likely passed since it was seen.
            if (left < -CURRENT) null else Coming(b, at - i, left.coerceAtLeast(0), false)
        }
        return (leaving + driving).sortedBy { it.seconds }
    }
}
