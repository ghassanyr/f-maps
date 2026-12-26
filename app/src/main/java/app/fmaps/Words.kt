package app.fmaps

import android.content.Context
import app.fmaps.core.Bus
import app.fmaps.core.Coming
import app.fmaps.core.Mode
import app.fmaps.core.Network
import app.fmaps.core.Walk
import java.time.LocalDateTime
import java.time.ZoneId

val ISTANBUL: ZoneId = ZoneId.of("Europe/Istanbul")

/** Times, distances and steps in words, the same on the screens and in notifications. */
class Words(private val context: Context, private val net: Network) {
    private fun string(id: Int, vararg values: Any?) = context.getString(id, *values)

    fun clock(seconds: Int): String = "%02d:%02d".format(seconds / 3600 % 24, seconds / 60 % 60)

    fun minutes(seconds: Int): String {
        val m = (seconds + 30) / 60
        return if (m == 0) string(R.string.under_a_minute) else if (m < 60) string(R.string.minutes, m) else string(R.string.hours, m / 60, m % 60)
    }

    /** Minutes between two times as they are shown, so that they fit the clock times beside them. */
    fun gap(start: Int, end: Int) = end / 60 - start / 60
    fun between(start: Int, end: Int) = minutes(gap(start, end) * 60)

    fun distance(metres: Int) = if (metres < 1000) string(R.string.metres, (metres + 5) / 10 * 10) else string(R.string.km, metres / 1000.0)

    /** Rounded down, so that nobody leaves too late. */
    fun leaveIn(wait: Int) = if (wait < 60) string(R.string.leave_now) else string(R.string.leave_in, minutes(wait / 60 * 60))

    fun ago(b: Bus, now: LocalDateTime): String {
        val s = b.age(now)
        return if (s < 60) string(R.string.seconds_ago, s) else string(R.string.minutes_ago, s / 60)
    }

    /** What the sign of a stop says: for a bus stop, where its buses go. "Son Durak" is not a place, but the last stop. */
    fun signOf(stop: Int): String {
        val note = net.stopNote[stop]
        val place = net.stopMode[stop] == Mode.BUS && note != "" && !note.replace(" ", "").startsWith("SonDurak", ignoreCase = true)
        return if (place) string(R.string.to_place, note) else note
    }

    /** Where a walk leads. Two stops on both sides of a road often share one name; the direction on their signs differs. */
    fun walkTitle(leg: Walk, change: Boolean, goal: String): String {
        val a = leg.from
        val b = leg.to
        if (!change || a == null || b == null) return string(R.string.walk_to, b?.let { net.stopName[it] } ?: goal)
        val twins = net.stopName[a] == net.stopName[b] && net.stopMode[a] == Mode.BUS && net.stopMode[b] == Mode.BUS
        return if (twins && net.stopNote[b] != "" && net.stopNote[a] != net.stopNote[b]) string(R.string.change_same_name, net.stopNote[b])
        else string(R.string.change_walk, net.stopName[b])
    }

    /** Where [mine] is, the first bus that the traveller can catch, and when the one before it passes. */
    fun approach(line: String, mine: Coming?, missed: Coming?, now: LocalDateTime): String {
        val text = if (mine == null) string(R.string.live_none) else {
            val seen = ago(mine.bus, now)
            val left = minutes(mine.seconds)
            val soon = mine.seconds < 60
            fun plural(id: Int, vararg values: Any?) = context.resources.getQuantityString(id, mine.stops, *values)
            when {
                mine.stops == 0 && mine.waiting && !soon -> string(R.string.live_leaves, line, left, seen)
                mine.stops == 0 -> string(R.string.live_here, line, seen)
                soon -> plural(R.plurals.live_now, mine.stops, line, seen)
                else -> plural(R.plurals.live_away, mine.stops, line, left, seen)
            }
        }
        return when {
            missed == null -> text
            missed.seconds < 60 -> text + "\n" + string(R.string.live_earlier_now)
            else -> text + "\n" + string(R.string.live_earlier, minutes(missed.seconds))
        }
    }
}
