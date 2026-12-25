package app.fmaps

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.fmaps.core.Bus
import app.fmaps.core.Live
import app.fmaps.core.Turns
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Where the buses are, as far as IETT has told. One for the whole app, because IETT counts the
 * questions of all screens together. For the main thread only.
 */
object LiveBuses {
    private val main = Handler(Looper.getMainLooper())
    private val online = Executors.newFixedThreadPool(3)
    private val turns = Turns()
    private val known = HashMap<String, List<Bus>>()
    private val failed = HashSet<String>()

    /** The last answer about a line, or null if there was none yet. The buses in it know their own age. */
    fun of(line: String): List<Bus>? = known[line]

    /** Whether the last question about a line had no answer. */
    fun failed(line: String) = line in failed

    /** Asks for those of [lines] that may be asked again, the first ones first. [then] is called after each answer. */
    fun ask(lines: List<String>, then: () -> Unit) {
        for (line in turns.take(lines, SystemClock.elapsedRealtime())) online.execute {
            val result = runCatching { fetch(line) }
            main.post {
                result.onSuccess { known[line] = it; failed -= line }.onFailure { failed += line }
                then()
            }
        }
    }

    private fun fetch(line: String): List<Bus> {
        val c = URL(Live.URL).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.setRequestProperty("Content-Type", "text/xml; charset=utf-8")
            c.setRequestProperty("SOAPAction", Live.ACTION)
            c.outputStream.use { it.write(Live.request(line).toByteArray()) }
            check(c.responseCode == 200) { "HTTP ${c.responseCode}" }
            return Live.parse(c.inputStream.use { it.readBytes() }.decodeToString())
        } finally {
            c.disconnect()
        }
    }
}
