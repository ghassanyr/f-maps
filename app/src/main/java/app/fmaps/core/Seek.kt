package app.fmaps.core

/** How far a place can be trusted: it is from some time ago, it is only about right, or it is where the phone is. */
enum class Trust { OLD, ROUGH, SURE }

/** A place of the phone, right to some [metres], and when the phone was there, in milliseconds of any clock. */
class Found(val point: Point, val metres: Float, val at: Long, val trust: Trust)

/**
 * One search for the phone, with the positions that all its sources send. People get something at once: the [last]
 * place, then a rough one from Wi-Fi or phone masts, and an exact one in the end. Times are in milliseconds.
 * [rough] says that the app may only know the rough position, so waiting is no use.
 */
class Seek(private val began: Long, private val rough: Boolean, last: Found? = null) {
    private var best: Found? = null

    /** What is used until something better comes. */
    var told: Found? = null
        private set

    /** The search has ended. Without any position it goes on, because a cold start of GPS can take minutes. */
    var over = false
        private set

    /** After how many milliseconds something came, or null as long as nothing has. */
    var roughAfter: Long? = null
        private set
    var exactAfter: Long? = null
        private set

    init {
        if (last != null) {
            val age = began - last.at
            val now = age <= NOW && (rough || last.metres <= EXACT)
            val trust = if (now) Trust.SURE else if (age <= FRESH) last.trust else Trust.OLD
            if (age <= OLDEST) told = Found(last.point, last.metres, last.at, trust)
            if (now) {
                over = true
                exactAfter = 0
            }
        }
    }

    /** Takes a position that is right to some [metres]. Returns what is to be used from now on, if that is new. */
    fun hear(point: Point, metres: Float, now: Long): Found? {
        if (over) return null
        if (best.let { it == null || metres <= it.metres }) best = Found(point, metres, now, Trust.ROUGH)
        if (roughAfter == null) roughAfter = now - began
        return look(now)
    }

    /** The same without a new position, because time has passed. */
    fun look(now: Long): Found? {
        val new = best ?: return null
        if (over) return null
        if (rough || new.metres <= EXACT) {
            over = true
            exactAfter = new.at - began
            return tell(Found(new.point, new.metres, new.at, Trust.SURE))
        }
        over = now - began >= LIMIT
        if (new.metres > QUICK && now - began < PATIENCE) return null
        val old = told ?: return tell(new)
        val apart = old.point.metresTo(new.point)
        return when {
            // Something that was more exact and fits is better than the middle of a wide circle.
            old.trust == Trust.OLD && apart <= new.metres -> if (new.metres <= CONFIRMS) tell(Found(old.point, new.metres, new.at, Trust.SURE)) else null
            old.trust == Trust.ROUGH && apart <= new.metres && new.metres > old.metres -> null
            // One time in three, the phone is a little outside of the circle.
            old.trust == Trust.SURE && apart <= 2 * new.metres -> null
            else -> tell(new)
        }
    }

    private fun tell(spot: Found): Found? {
        if (told.let { it != null && it.point == spot.point && it.trust == spot.trust && it.metres == spot.metres }) return null
        told = spot
        return spot
    }

    companion object {
        /** Good enough to choose a stop, in metres. */
        const val EXACT = 100f

        /** Good enough to be used at once, until something better comes. */
        const val QUICK = 500f

        /** Good enough to say that the phone is still where it was. */
        const val CONFIRMS = 300f

        /** A place of this age is where the phone is now. */
        const val NOW = 60_000L

        /** A place of this age is good enough while a new one is looked for. */
        const val FRESH = 180_000L

        /** Older ones are of no use. */
        const val OLDEST = 2 * 86_400_000L

        /** How long a very rough position waits for a better one. */
        const val PATIENCE = 5_000L

        /** How long a better position is looked for after a rough one. */
        const val LIMIT = 45_000L
    }
}
