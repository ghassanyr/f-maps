package app.fmaps.core

/** Finding stops and lines by typed text, with or without Turkish letters. */
class Search(private val net: Network) {
    /** Stops with the same name that lie close together are one place to a person. */
    class Place(val name: String, val detail: String, val point: Point, val modes: Set<Mode>, val main: Line, val stops: List<Int>)

    private class Entry(val key: String, val place: Place)

    private val places: List<Entry> = (0 until net.stopCount)
        .filter { net.callsFrom[it + 1] > net.callsFrom[it] }
        .groupBy { plain(net.stopName[it]) }
        .flatMap { (key, stops) ->
            val groups = ArrayList<MutableList<Int>>()
            for (s in stops) {
                val near = groups.firstOrNull { net.stopPoint[it[0]].metresTo(net.stopPoint[s]) < 350 }
                if (near != null) near += s else groups += mutableListOf(s)
            }
            groups.map { Entry(key, place(it)) }
        }

    private val lineKeys = net.lines.map { plain(it.name) to plain(it.title) }

    private fun place(stops: List<Int>): Place {
        val modes = stops.map { net.stopMode[it] }.toSortedSet()
        val lines = stops.flatMap { s -> (net.callsFrom[s] until net.callsFrom[s + 1]).map { net.line(net.callPattern[it]) } }
            .groupingBy { it }.eachCount().entries
            .sortedWith(compareBy({ it.key.mode == Mode.BUS }, { -it.value })).map { it.key }
        val names = lines.map { it.name }.distinct()
        val shown = names.take(5).joinToString(", ") + if (names.size > 5) " +${names.size - 5}" else ""
        val centre = Point(stops.sumOf { net.stopPoint[it].lat } / stops.size, stops.sumOf { net.stopPoint[it].lon } / stops.size)
        return Place(net.stopName[stops[0]], modes.joinToString(", ") { it.label } + " · " + shown, centre, modes, lines[0], stops)
    }

    fun places(query: String, limit: Int = 40): List<Place> {
        val typed = plain(query)
        if (typed.isEmpty()) return emptyList()
        val words = typed.split(" ")
        return places.filter { e -> words.all { w -> e.key.startsWith(w) || " $w" in e.key } }
            .sortedWith(
                compareBy(
                    { match(it.key, typed) },
                    { e -> -e.place.modes.maxOf { it.ordinal } },
                    { it.key.length },
                ),
            ).take(limit).map { it.place }
    }

    /** Indexes of lines whose number starts with the text, or whose name contains every word. */
    fun lines(query: String, limit: Int = 60): List<Int> {
        val typed = plain(query)
        if (typed.isEmpty()) return emptyList()
        val words = typed.split(" ")
        val compact = typed.replace(" ", "")
        return net.lines.indices.mapNotNull { i ->
            val (name, title) = lineKeys[i]
            val rank = when {
                name == compact -> 0
                name.startsWith(compact) -> 1
                words.all { it in title } -> 2
                else -> return@mapNotNull null
            }
            Triple(rank, name.length, i)
        }.sortedWith(compareBy({ it.first }, { it.second }, { lineKeys[it.third].first })).take(limit).map { it.third }
    }

    companion object {
        private val TURKISH = java.util.Locale.forLanguageTag("tr")

        /**
         * What a vehicle has on its front, short enough for one line. Loops come with both ends in capitals:
         * "KİRAZLITEPE - ÜSKÜDAR CAMİİ ÖNÜ (Ring)" becomes "Kirazlıtepe, loop".
         */
        fun front(headsign: String): String {
            if (!headsign.endsWith("(Ring)")) return headsign
            val far = headsign.removeSuffix("(Ring)").split(" - ")[0].trim()
            return far.split(" ").joinToString(" ") { it.lowercase(TURKISH).replaceFirstChar { c -> c.titlecase(TURKISH) } } + ", loop"
        }

        private const val FROM = "ığüşöçâîû"
        private const val TO = "igusocaiu"

        /** 0 for the whole name, 1 for its beginning, 2 for anything else. Both must be [plain]. */
        fun match(key: String, typed: String) = if (key == typed) 0 else if (key.startsWith(typed)) 1 else 2

        fun plain(text: String): String {
            val out = StringBuilder(text.length)
            for (c in text) {
                val lower = if (c == 'İ' || c == 'I') 'i' else c.lowercaseChar()
                val at = FROM.indexOf(lower)
                val p = if (at >= 0) TO[at] else lower
                if (p.isLetterOrDigit()) out.append(p) else if (out.isNotEmpty() && out.last() != ' ') out.append(' ')
            }
            return out.trim().toString()
        }
    }
}
