package app.fmaps.core

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class Bus(
    val door: String, val point: Point, val route: String, val towards: String,
    val nearStop: String, val seen: LocalDateTime,
)

/** IETT's live position service: the request text and the reading of its reply. */
object Live {
    const val URL = "https://api.ibb.gov.tr/iett/FiloDurum/SeferGerceklesme.asmx"
    const val ACTION = "\"http://tempuri.org/GetHatOtoKonum_json\""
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
                f["kapino"].orEmpty(), Point(lat, lon), f["guzergahkodu"].orEmpty(), f["yon"].orEmpty(),
                f["yakinDurakKodu"].orEmpty(), seen,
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
}
