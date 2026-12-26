package app.fmaps.core

/**
 * One search for the phone, with the positions that all its sources send. An exact one is good at once. A rough one,
 * from phone masts for example, waits a moment for something better, and is still far better than nothing.
 * Times are in milliseconds. [rough] says that the app may only know the rough position, so waiting is no use.
 */
class Seek(private val began: Long, private val rough: Boolean) {
    private var best: Pair<Point, Float>? = null

    /** What is used until something better comes. */
    var told: Point? = null
        private set

    /** The search has ended. Without any position it goes on, because a cold start of GPS can take minutes. */
    var over = false
        private set

    /** Takes a position that is right to some [metres]. Returns what is to be used from now on, if that is new. */
    fun hear(point: Point, metres: Float, now: Long): Point? {
        if (over) return null
        if (best.let { it == null || metres <= it.second }) best = point to metres
        return look(now)
    }

    /** The same without a new position, because time has passed. */
    fun look(now: Long): Point? {
        val (point, metres) = best ?: return null
        val good = rough || metres <= EXACT
        if (over || !good && now - began < PATIENCE) return null
        over = good || now - began >= LIMIT
        if (point == told) return null
        told = point
        return point
    }

    companion object {
        /** Good enough to choose a stop, in metres. */
        const val EXACT = 100f

        /** How long a rough position waits for a better one. */
        const val PATIENCE = 5_000L

        /** How long a better position is looked for after a rough one. */
        const val LIMIT = 45_000L
    }
}
