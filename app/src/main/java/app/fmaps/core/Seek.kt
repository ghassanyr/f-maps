package app.fmaps.core

/** How far a place can be trusted: it is from some time ago, it is only about right, or it is where the phone is. */
enum class Trust { OLD, ROUGH, SURE }

/** A place of the phone, right to some [metres], and when the phone was there, in milliseconds of any clock. */
class Found(val point: Point, val metres: Float, val at: Long, val trust: Trust) {
    /**
     * Where the phone is now, if it was here and a new position came, or null if that one says nothing. [rough] says
     * that the app may only know the rough position. A less exact one that fits does not move the phone, so that the
     * dot is still while the phone is.
     */
    fun next(point: Point, metres: Float, at: Long, rough: Boolean): Found? = when {
        at < this.at || !rough && metres > Seek.EXACT -> null
        metres > this.metres && this.point.metresTo(point) <= metres -> Found(this.point, this.metres, at, Trust.SURE)
        else -> Found(point, metres, at, Trust.SURE)
    }

    /** Whether a rough position shows that the phone is no longer here. One time in three, it is a little outside of the circle. */
    fun refutedBy(point: Point, metres: Float, at: Long) = at >= this.at && metres > Seek.EXACT && this.point.metresTo(point) > 2 * metres
}

/**
 * One search for the phone, with the positions that all its sources send. People get something at once: the [last]
 * place, then a rough one from Wi-Fi or phone masts, and an exact one in the end. Times are in milliseconds.
 * [rough] says that the app may only know the rough position, so waiting is no use. With [doubt], something has
 * shown that the last place is wrong, however new it is.
 */
class Seek(private val began: Long, private val rough: Boolean, last: Found? = null, doubt: Boolean = false) {
    private var best: Found? = null

    /** What is used until something better comes. */
    var told: Found? = null
        private set

    /** The search has ended, with an exact place. Until then it goes on, because a cold start of GPS can take minutes. */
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
            val now = !doubt && age <= NOW && (rough || last.metres <= EXACT)
            val trust = if (now) Trust.SURE else if (age <= FRESH && !doubt) last.trust else Trust.OLD
            if (age <= OLDEST) told = Found(last.point, last.metres, last.at, trust)
            if (now) {
                over = true
                exactAfter = 0
            }
        }
    }

    /**
     * Takes a position that is right to some [metres]. The phone was there [at] a time that can be a while ago.
     * Returns what is to be used from now on, if that is new.
     */
    fun hear(point: Point, metres: Float, at: Long, now: Long): Found? {
        if (over || now - at > NOW) return null
        if (best.let { it == null || metres <= it.metres || at - it.at >= HOLD }) best = Found(point, metres, at, Trust.ROUGH)
        if (roughAfter == null) roughAfter = now - began
        return look(now)
    }

    /** The same without a new position, because time has passed. */
    fun look(now: Long): Found? {
        if (over) return null
        if (best.let { it != null && now - it.at > NOW }) best = null
        val new = best
        if (new != null && (rough || new.metres <= EXACT)) {
            over = true
            exactAfter = now - began
            return tell(Found(new.point, new.metres, new.at, Trust.SURE))
        }
        if (new != null && (new.metres <= QUICK || now - began >= PATIENCE)) weigh(new)?.let { return tell(it) }
        val old = told ?: return null
        return if (old.trust != Trust.OLD && now - old.at > FRESH) tell(Found(old.point, old.metres, old.at, Trust.OLD)) else null
    }

    /** What a rough position means together with the place that is used now, or null if it says nothing about that. */
    private fun weigh(new: Found): Found? {
        val old = told ?: return new
        val apart = old.point.metresTo(new.point)
        return when {
            // Something that was more exact and fits is better than the middle of a wide circle.
            old.trust == Trust.OLD && apart <= new.metres -> if (new.metres <= CONFIRMS) Found(old.point, new.metres, new.at, Trust.SURE) else null
            old.trust == Trust.ROUGH && apart <= new.metres && new.metres > old.metres -> Found(old.point, old.metres, new.at, Trust.ROUGH)
            old.trust == Trust.SURE && !new.refutes(old) -> if (new.metres <= CONFIRMS) Found(old.point, old.metres, maxOf(old.at, new.at), Trust.SURE) else null
            else -> new
        }
    }

    private fun Found.refutes(old: Found) = old.refutedBy(point, metres, at)

    /** Returns [spot] if it is something new, and not only the same place at a later time. */
    private fun tell(spot: Found): Found? {
        val same = told.let { it != null && it.point == spot.point && it.trust == spot.trust && it.metres == spot.metres }
        told = spot
        return if (same) null else spot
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

        /** After this time, a position gives way to a newer one that is less exact. */
        const val HOLD = 30_000L

        /** The best of some [places] from before to begin a search with. */
        fun newest(places: List<Found>, now: Long): Found? =
            places.filter { now - it.at <= NOW && it.metres <= EXACT }.maxByOrNull { it.at }
                // A mast that was heard a moment ago says less than an exact place from before.
                ?: places.filter { it.metres <= QUICK }.ifEmpty { places }.maxByOrNull { it.at }
    }
}

/**
 * How one search went, to see later why some take long: when it began in milliseconds of the calendar, after how many
 * milliseconds the [first] and the [exact] place came, what found it, and whether Wi-Fi could help. It holds no place.
 */
class Tried(val began: Long, val first: Long?, val exact: Long?, val source: String, val wifi: Boolean) {
    override fun toString() = "$began ${first ?: "-"} ${exact ?: "-"} ${source.ifEmpty { "-" }} $wifi"

    companion object {
        private const val MOST = 10

        /** Reads what [add] has written, the newest first. */
        fun read(text: String) = text.lines().mapNotNull { line ->
            val w = line.split(" ")
            if (w.size != 5) null else w[0].toLongOrNull()?.let { Tried(it, w[1].toLongOrNull(), w[2].toLongOrNull(), w[3].removePrefix("-"), w[4] == "true") }
        }

        fun add(text: String, new: Tried) = (listOf(new) + read(text)).take(MOST).joinToString("\n")
    }
}
