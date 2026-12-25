package app.fmaps.core

/** A start or a destination. [mine] is the place where the phone was found, which moves along with it. */
data class Place(val name: String, val point: Point, val mine: Boolean = false) {
    fun same(o: Place) = if (mine || o.mine) mine == o.mine else name == o.name && point.metresTo(o.point) < 50
}

/** A trip to make again. It has a [name] if someone saved it. */
data class Trip(val from: Place, val to: Place, val name: String = "") {
    val saved get() = name != ""
    fun same(o: Trip) = from.same(o.from) && to.same(o.to)
}

/** Saved trips in the order they were saved, and the last few others, newest first. They are kept as text. */
class Trips(text: String = "") {
    private val trips = text.split("\n").mapNotNullTo(ArrayList(), ::read)

    val saved: List<Trip> get() = trips.filter { it.saved }
    val recent: List<Trip> get() = trips.filter { !it.saved }

    fun find(trip: Trip): Trip? = trips.firstOrNull { it.same(trip) }

    /** Remembers a trip that was looked up. */
    fun used(trip: Trip) {
        if (find(trip)?.saved == true) return
        trips.removeAll { it.same(trip) }
        trips.add(0, trip.copy(name = ""))
        recent.drop(RECENT).forEach(trips::remove)
    }

    /** Saves a trip, or gives a saved one another name. */
    fun save(trip: Trip, name: String) {
        val new = trip.copy(name = name.trim().ifEmpty { trip.to.name })
        val at = trips.indexOfFirst { it.saved && it.same(trip) }
        if (at >= 0) trips[at] = new else {
            trips.removeAll { it.same(trip) }
            trips.add(new)
        }
    }

    fun remove(trip: Trip) {
        trips.removeAll { it.same(trip) }
    }

    fun forgetRecent() {
        trips.removeAll { !it.saved }
    }

    override fun toString() = trips.joinToString("\n") { t ->
        listOf(t.name, *parts(t.from), *parts(t.to)).joinToString("\t") { it.replace(Regex("\\s+"), " ") }
    }

    /** Where the phone was is nobody's business: a trip from "my location" begins wherever it is next time. */
    private fun parts(p: Place): Array<String> {
        val point = if (p.mine) Point(0.0, 0.0) else p.point
        return arrayOf(p.name, point.lat.toString(), point.lon.toString(), p.mine.toString())
    }

    private fun read(line: String): Trip? = runCatching {
        val f = line.split("\t")
        fun place(i: Int) = Place(f[i], Point(f[i + 1].toDouble(), f[i + 2].toDouble()), f[i + 3].toBooleanStrict())
        Trip(place(1), place(5), f[0])
    }.getOrNull()

    private companion object {
        const val RECENT = 3
    }
}
