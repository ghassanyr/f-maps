package app.fmaps.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A place that is not a stop: a street, a hospital, a shop. */
class Spot(val name: String, val kind: String, val district: String, val point: Point)

/** The list of places written by tools/places.py. All names are kept in one text, which is quick to search. */
class Places(data: ByteArray) {
    val size: Int
    private val kinds: List<String>
    private val districts: List<String>
    private val names: String
    private val nameFrom: IntArray
    private val kind: ByteArray
    private val district: ByteArray
    private val lat: ShortArray
    private val lon: ShortArray

    /** The names as [Search.plain] text, one on each line. */
    private val keys: String
    private val keyFrom: IntArray
    private val districtKeys: List<String>

    init {
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        require(b.int == 0x434C5046) { "not a list of places" }
        require(b.int == 1) { "list of places has another version" }
        b.int // date of the list
        size = b.int
        fun block(): String {
            val n = b.int
            return String(data, b.position(), n, Charsets.UTF_8).also { b.position(b.position() + n) }
        }
        kinds = block().split("\n")
        districts = block().split("\n")
        names = block()
        kind = ByteArray(size).also { b.get(it) }
        district = ByteArray(size).also { b.get(it) }
        lat = ShortArray(size) { b.short }
        lon = ShortArray(size) { b.short }
        require(!b.hasRemaining()) { "list of places has extra data" }

        nameFrom = IntArray(size + 1)
        keyFrom = IntArray(size + 1)
        val all = StringBuilder(names.length)
        var at = 0
        for (i in 0 until size) {
            val end = names.indexOf('\n', at).let { if (it < 0) names.length else it }
            all.append(Search.plain(names.substring(at, end))).append('\n')
            at = end + 1
            nameFrom[i + 1] = at
            keyFrom[i + 1] = all.length
        }
        keys = all.toString()
        districtKeys = districts.map(Search::plain)
    }

    private fun key(i: Int) = keys.substring(keyFrom[i], keyFrom[i + 1] - 1)

    private fun spot(i: Int): Spot {
        fun part(v: Short) = (v.toInt() and 0xFFFF) / 65535.0
        val point = Point(SOUTH + part(lat[i]) * (NORTH - SOUTH), WEST + part(lon[i]) * (EAST - WEST))
        return Spot(names.substring(nameFrom[i], nameFrom[i + 1] - 1), kinds[kind[i].toInt()], districts[district[i].toInt() and 0xFF], point)
    }

    /** Places whose name contains the start of every word; words may also name the district. */
    fun find(query: String, limit: Int = 40): List<Spot> {
        val typed = Search.plain(query)
        if (typed.length < 2) return emptyList()
        val words = typed.split(" ")
        val ranks = HashMap<Int, Int>()
        scan(words, null, ranks)
        // "ataturk caddesi kadikoy": one word gives the district, the others the name.
        if (words.size > 1) for (w in words.filter { it.length > 2 }) {
            val within = districtKeys.indices.filter { districtKeys[it].startsWith(w) }.toSet()
            if (within.isNotEmpty()) scan(words - w, within, ranks)
        }
        return ranks.entries.sortedWith(compareBy({ it.value }, { it.key })).take(limit).map { spot(it.key) }
    }

    private fun scan(words: List<String>, within: Set<Int>?, ranks: HashMap<Int, Int>) {
        val rarest = words.maxBy { it.length }
        val typed = words.joinToString(" ")
        var at = keys.indexOf(rarest)
        while (at >= 0) {
            val i = keyFrom.binarySearch(at).let { if (it >= 0) it else -it - 2 }
            val key = key(i)
            val fits = words.all { w -> key.startsWith(w) || " $w" in key }
            if (fits && (within == null || (district[i].toInt() and 0xFF) in within)) {
                // The order of kinds in the file says which ones people look for most.
                val rank = Search.match(key, typed) * 1_000_000 + kind[i] * 1000 + key.length
                ranks[i] = minOf(rank, ranks[i] ?: rank)
            }
            at = keys.indexOf(rarest, keyFrom[i + 1])
        }
    }

    private companion object {
        // The same box as in tools/places.py.
        const val SOUTH = 40.7
        const val WEST = 27.9
        const val NORTH = 41.7
        const val EAST = 30.0
    }
}
