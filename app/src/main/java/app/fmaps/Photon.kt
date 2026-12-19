package app.fmaps

import app.fmaps.core.Point
import app.fmaps.core.Spot
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Place search at photon.komoot.io, used only when the user asks for it. */
object Photon {
    fun search(query: String): List<Spot> {
        val text = URLEncoder.encode(query.trim(), "UTF-8")
        // Results near the centre come first; the box is the same as in tools/places.py.
        val c = URL("https://photon.komoot.io/api/?q=$text&limit=20&lat=41.02&lon=29.0&bbox=27.9,40.7,30.0,41.7")
            .openConnection() as HttpURLConnection
        try {
            c.setRequestProperty("User-Agent", OfflineMap.USER_AGENT)
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            check(c.responseCode == 200) { "HTTP ${c.responseCode}" }
            return read(c.inputStream.use { it.readBytes() }.decodeToString())
        } finally {
            c.disconnect()
        }
    }

    private fun read(reply: String): List<Spot> {
        val features = JSONObject(reply).getJSONArray("features")
        return (0 until features.length()).mapNotNull { i ->
            val feature = features.getJSONObject(i)
            val about = feature.getJSONObject("properties")
            val at = feature.getJSONObject("geometry").getJSONArray("coordinates")
            val address = listOf(about.optString("street"), about.optString("housenumber")).filter { it != "" }.joinToString(" ")
            val name = about.optString("name").ifEmpty { address }
            if (name.isEmpty()) return@mapNotNull null
            val kind = if (address != "" && address != name) address
                else about.optString("osm_value").replace('_', ' ').replaceFirstChar { it.uppercase() }
            val area = listOf(about.optString("district"), about.optString("city")).filter { it != "" }.distinct().joinToString(", ")
            Spot(name, kind, area, Point(at.getDouble(1), at.getDouble(0)))
        }.distinctBy { Triple(it.name, it.kind, it.district) }
    }
}
