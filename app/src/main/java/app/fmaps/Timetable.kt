package app.fmaps

import android.content.Context
import app.fmaps.core.Board
import app.fmaps.core.Network
import app.fmaps.core.Places
import app.fmaps.core.Router
import app.fmaps.core.Search
import app.fmaps.core.Streets
import java.util.concurrent.CompletableFuture

/** What the files inside the app hold. They are read once and stay in memory when the screen is rebuilt. */
class Timetable private constructor(context: Context) {
    val net: Network
    val search: Search
    val places: Places
    val board: Board
    val router: Router

    init {
        fun file(name: String) = context.assets.open(name).use { it.readBytes() }
        val streets = CompletableFuture.supplyAsync { Streets(file("streets.bin")) }
        net = Network(file("network.bin"))
        search = Search(net)
        places = Places(file("places.bin"))
        board = Board(net)
        router = Router(net, streets.get())
    }

    companion object {
        /** Null until [load] has finished once. */
        @Volatile var ready: Timetable? = null
            private set

        /** Takes a moment the first time, so not for the main thread. */
        fun load(context: Context): Timetable =
            ready ?: synchronized(this) { ready ?: Timetable(context.applicationContext).also { ready = it } }
    }
}
