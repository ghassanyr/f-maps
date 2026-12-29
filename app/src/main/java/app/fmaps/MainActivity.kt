package app.fmaps

import android.Manifest
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.TimePicker
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import app.fmaps.core.Board
import app.fmaps.core.Bus
import app.fmaps.core.Found
import app.fmaps.core.Journey
import app.fmaps.core.Line
import app.fmaps.core.Live
import app.fmaps.core.Mode
import app.fmaps.core.Network
import app.fmaps.core.Next
import app.fmaps.core.Place
import app.fmaps.core.Places
import app.fmaps.core.Point
import app.fmaps.core.Ride
import app.fmaps.core.Router
import app.fmaps.core.Search
import app.fmaps.core.Seek
import app.fmaps.core.Service
import app.fmaps.core.Spot
import app.fmaps.core.Stops
import app.fmaps.core.Tried
import app.fmaps.core.Trip
import app.fmaps.core.Trips
import app.fmaps.core.Trust
import app.fmaps.core.Walk
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors
import kotlin.math.roundToInt

private const val REFRESH_MS = 60_000L
private const val UPDATE_MS = 15_000L

/** While the app is open, the place of the phone is renewed this often. */
private const val TRACK_MS = 5_000L

/** Android tells an app that may only know the rough position nothing new for ten minutes. */
private const val ROUGH_MS = 660_000L

/** The lists and routes are for another place once the phone is so many metres away. They change at most this often. */
private const val MOVED = 50
private const val MOVED_MS = 20_000L

/** So many metres from the place that the first screen shows, its map moves to the phone again. */
private const val AWAY = 300

/** A search that was left sooner than this says nothing about how long searches take. So does a short one while the app is open. */
private const val TRIED_MS = 5_000L

/** Most bus times are estimates, so whoever wants to be somewhere in time is there this many seconds before. */
private const val EARLY = 300

/** Until this hour, a journey belongs to the evening before. */
private const val NIGHT_ENDS = 6

/** Up to so many seconds before leaving, it is said how long that is, and after that at what time it is. */
private const val SOON = 12 * 3600

/** So many metres from where a route begins, it is of no use any more. */
private const val ELSEWHERE = 150

/** After this time without a position, the app says so. It still goes on looking. */
private const val LOCATE_MS = 30_000L

/** The first screen shows this many stops within ten minutes on foot, with this many lines each. */
private const val NEAR_METRES = 690.0
private const val NEAR_STOPS = 5
private const val CARD_LINES = 3

/** An empty search shows this many places from earlier trips. */
private const val PLACES_BEFORE = 6

/** Seconds before a journey begins from which on its live buses are of use. */
private const val LIVE_AHEAD = 1800

class MainActivity : Activity() {
    private enum class End { FROM, TO }
    private enum class MapTheme(val label: Int) { SYSTEM(R.string.theme_system), LIGHT(R.string.theme_light), DARK(R.string.theme_dark) }

    /** What the box at the top is for: to search, to say where one is, or to show both ends of a route. */
    private enum class Head { SEARCH, TITLE, ENDS }

    private val ui by lazy { Ui(this) }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val online = Executors.newSingleThreadExecutor()

    private lateinit var net: Network
    private lateinit var search: Search
    private lateinit var router: Router
    private lateinit var places: Places
    private lateinit var board: Board
    private lateinit var stops: Stops
    private lateinit var words: Words

    private val trips by lazy { Trips(getPreferences(MODE_PRIVATE).getString(TRIPS, "").orEmpty()) }

    /** Where the phone was last found, and how sure that is. */
    private var spot: Found? = null
        set(v) {
            field = v
            map.place(v?.point, old = v?.trust == Trust.OLD, metres = if (v?.trust == Trust.ROUGH) v.metres else 0f)
            if (v != null && visible) compass.start(v.point)
        }
    private val here get() = spot?.point
    private val compass by lazy { Compass(this) { map.heading = it } }

    // From the back to the front: the map fills the screen, and the others lie over it.
    private lateinit var root: FrameLayout
    private lateinit var map: MapView
    private lateinit var locator: View

    /** Says how sure the place of the phone is, as long as it is not certain. It lies on the map, so nothing moves when it comes and goes. */
    private lateinit var doubt: TextView
    private lateinit var doubtRoom: FrameLayout
    private lateinit var sheet: Sheet
    private lateinit var box: TopBox
    private val offline by lazy { OfflineMap.get(this) }

    /** The open screens, with the first one at the bottom. */
    private val screens = ArrayList<Screen>()
    private var current: Screen? = null

    private var from: Place? = null
    private var to: Place? = null

    /** When someone wants to leave, or to [arrive]. Null is as soon as possible. */
    private class Wish(val time: LocalDateTime, val arrive: Boolean)
    private var wish: Wish? = null
    private var journeys: List<Journey>? = null

    /** The earliest time to leave for which [journeys] were found, and the day whose midnight their seconds count from. */
    private var plannedFor: LocalDateTime = LocalDateTime.now(ISTANBUL)
    private var journeysDay: LocalDate = plannedFor.toLocalDate()

    /** Nothing is there at the time that was wished for, so [journeys] are the soonest ones. */
    private var tooLate = false

    /** The route that was opened last: its card is marked, and it stays on the map. */
    private var chosen: Any? = null
    private var planning = 0

    /** The stops that the first screen shows, which stay on the map when one of them is opened. */
    private var nearby = emptyList<Stops.Near>()

    /** What an earlier run of the app left behind, until the timetable is loaded. */
    private var pending: Bundle? = null

    /** Counts searches, so that the answer to an older one is dropped. */
    @Volatile private var typing = 0

    private var refreshed = -REFRESH_MS
    private var visible = false
    private val ticker = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            val screen = current ?: return
            if (!visible) return
            if (SystemClock.elapsedRealtime() - refreshed >= REFRESH_MS) {
                refreshed = SystemClock.elapsedRealtime()
                screen.refresh()
            }
            screen.update()
            keepUp()
            sayDoubt()
            main.postDelayed(this, UPDATE_MS)
        }
    }

    /**
     * One thing that the app shows: a list in the panel, something in the box at the top, and something on the map.
     * It stays as it is while others are open on top of it, so that "back" leads to the same place.
     */
    private inner class Screen(val head: Head, val title: String, private val lowest: Int, private val half: Double, var at: Sheet.At = Sheet.At.HALF) {
        val list = ui.column()
        val view = ui.scroll(list).apply { accessibilityPaneTitle = title }

        /** Tells how to open it again after Android has closed the app. */
        var key = ""

        /** The last thing that can be seen when the panel is low. */
        var least: View? = null

        /** What someone typed to get here. */
        var typed: String? = null
        var journey: Journey? = null

        /** Asks for new data, now and once a minute while the screen is open. */
        var refresh: () -> Unit = {}

        /** Brings the times and distances on the screen up to date, which needs no new data. */
        var update: () -> Unit = {}

        /** Writes the list again after something in it has changed. */
        var fill: () -> Unit = {}

        /** Says how the download of the offline map is doing. */
        var download: () -> Unit = {}

        private var scene = MapView.Scene()
        private var points = emptyList<Point>()
        private var closest = CLOSE_TRIP
        var buses = emptyList<Shown>()
        val open get() = this === current

        init {
            pad()
            list.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom -> if (bottom - top != oldBottom - oldTop && open) main.post(::arrange) }
        }

        /** The last row must not end up below the system's buttons. */
        fun pad() = list.setPadding(0, 0, 0, ui.dp(20) + below)

        fun heights(): Triple<Int, Int, Int> {
            val full = root.height - box.edge - ui.dp(FREE)
            val half = minOf((root.height * half).toInt(), full)
            val seen = least?.takeIf { it.isLaidOut && it.isAttachedToWindow }?.let { v ->
                val area = Rect(0, 0, 0, v.height)
                list.offsetDescendantRectToMyCoords(v, area)
                area.bottom + ui.dp(Sheet.HANDLE) + below + ui.dp(4)
            } ?: 0
            val low = if (lowest == 0) root.height / 4 else ui.dp(lowest) + below
            return Triple(maxOf(low, seen).coerceAtMost(half), half, full)
        }

        /**
         * Says what belongs on the map, and moves the map to show all of [points], unless they are null. News that
         * nobody asked for comes [gently]: it does not take away the part of the map that someone is looking at.
         */
        fun map(scene: MapView.Scene, points: List<Point>? = null, closest: Double = CLOSE_TRIP, gently: Boolean = false) {
            this.scene = scene
            if (points != null) {
                this.points = points
                this.closest = closest
            }
            if (!open) return
            map.show(scene)
            if (points != null && !(gently && map.byHand)) frame()
        }

        /** Shows the map as this screen left it. */
        fun map() {
            map.show(scene)
            frame()
        }

        /** Moves the map so that everything that matters here is in its free part. */
        fun frame() = look(points, closest)

        fun look(points: List<Point>, closest: Double) =
            map.fit(points, over = box.edge + ui.dp(FREE), under = sheet.heightOf(sheet.at), most = sheet.heightOf(Sheet.At.HALF), closest = closest)
    }

    // ------------------------------------------------------------ life

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        pending = state?.getBundle(TRIP)
        window.setDecorFitsSystemWindows(false) // newer versions of Android do this anyway
        map = MapView(this).apply { dark = darkMap() }
        locator = ui.mapButton(R.drawable.locate, getString(R.string.show_me), ::showMe)
        doubt = ui.mapNote()
        doubtRoom = FrameLayout(this).apply {
            clipToPadding = false
            setPadding(ui.dp(12), ui.dp(8), ui.dp(12), 0)
            addView(doubt)
        }
        sheet = Sheet(this, ui)
        box = TopBox(this, ui)
        root = FrameLayout(this).apply {
            addView(map, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(locator, FrameLayout.LayoutParams(ui.dp(48), ui.dp(48), Gravity.BOTTOM or Gravity.END).apply { rightMargin = ui.dp(12) })
            addView(doubtRoom, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply { rightMargin = ui.dp(60) })
            addView(sheet, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(box, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            below = bars.bottom
            box.insets(bars.top, maxOf(bars.bottom, insets.getInsets(WindowInsets.Type.ime()).bottom))
            (screens + listOfNotNull(current)).forEach { it.pad() }
            showBars()
            moveIn()
            insets
        }
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom -> if (bottom - top != oldBottom - oldTop) moveIn() }
        setContentView(root)

        sheet.onMove = { shown, resting ->
            map.cover(shown, resting)
            // The button rides on the edge of the panel, and goes when there is hardly any map left.
            locator.translationY = -(shown + ui.dp(14)).toFloat()
            locator.alpha = ((root.height * 0.66f - shown) / ui.dp(40)).coerceIn(0f, 1f)
            locator.visibility = if (locator.alpha == 0f) View.INVISIBLE else View.VISIBLE
            doubtRoom.translationY = locator.translationY
            doubtRoom.alpha = locator.alpha
            doubtRoom.visibility = locator.visibility
        }
        map.onDrag = {
            following = false
            val moves = sheet.at != Sheet.At.LOW
            if (moves) sheet.settle(Sheet.At.LOW)
            moves
        }
        map.onLongPress = { p -> if (ready) choosePoint(p) }
        offline.onChange = { mapChanged ->
            if (mapChanged) map.reload()
            for (s in screens) s.download()
            current?.takeIf { it.key == SETTINGS }?.fill?.invoke()
        }

        enter(loadingScreen(), 0)
        worker.execute {
            val result = runCatching { Timetable.load(this) }
            main.post {
                if (isDestroyed) return@post
                result.onSuccess {
                    net = it.net
                    search = it.search
                    router = it.router
                    board = it.board
                    stops = Stops(net, board)
                    words = Words(this, net)
                    places = it.places
                    val trip = pending
                    pending = null
                    screens += homeScreen()
                    val outing = Outing.of(intent.extras)?.takeIf { trip == null && intent.action == Outing.OPEN && !it.over }
                    if (outing != null) openOuting(outing) else if (trip == null) enter(screens[0], 0) else restore(trip)
                    offerMap()
                    showStops()
                }.onFailure { e -> enter(messageScreen(getString(R.string.load_failed, e.message)), 0) }
            }
        }
    }

    /** Whether the timetable is loaded. */
    private val ready get() = ::router.isInitialized && screens.isNotEmpty()

    /** How much the system's buttons cover at the bottom. */
    private var below = 0

    /** A tap on a notification while the app is open. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (ready && intent.action == Outing.OPEN) Outing.of(intent.extras)?.let(::openOuting)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        registerReceiver(switched, IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION).apply { addAction(LocationManager.MODE_CHANGED_ACTION) })
        here?.let(compass::start)
        timed = null
        seek() // it can take long, so it does not wait for the timetable
        if (!locationChanged()) ticker.run()
    }

    override fun onStop() {
        visible = false
        compass.stop()
        unregisterReceiver(switched)
        // onStart begins anew. What a search has heard until now is of no use after a while.
        certain?.let(::keep)
        stopLooking()
        main.removeCallbacks(ticker)
        super.onStop()
    }

    override fun onDestroy() {
        offline.onChange = null
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        online.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------ keeping the trip

    /** Android may close the app at any time, and starts it anew when the phone turns dark or light. */
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBundle(TRIP, pending ?: if (!ready) null else Bundle().apply {
            putStringArray(KEYS, screens.map { it.key }.toTypedArray())
            putInt(BUILT, net.built)
            putInt(AT, sheet.at.ordinal)
            putBundle(FROM, from?.let(Outing::pack))
            putBundle(TO, to?.let(Outing::pack))
            putString(WISH, wish?.time?.toString())
            putBoolean(ARRIVE, wish?.arrive == true)
            if (journeys != null) putString(PLANNED_FOR, plannedFor.toString())
            putIntArray(OPEN, screens.last().journey?.let(::ridesOf))
        })
    }

    /** Tells one journey from another. */
    private fun ridesOf(j: Journey) = j.rides.flatMap { listOf(it.pattern, it.trip, it.board, it.alight) }.toIntArray()

    /** Opens the same screens again. Planning again for the same time finds the same journeys, so the one that was open can be opened too. */
    private fun restore(trip: Bundle) {
        from = trip.getBundle(FROM)?.let(Outing::unpack)
        to = trip.getBundle(TO)?.let(Outing::unpack)
        wish = trip.getString(WISH)?.let { Wish(LocalDateTime.parse(it), trip.getBoolean(ARRIVE)) }
        // The numbers of lines and stops mean something else in another timetable.
        val same = trip.getInt(BUILT) == net.built
        for (key in trip.getStringArray(KEYS).orEmpty().drop(1)) {
            if (key == RESULTS || key == SETTINGS || same) runCatching { screenFor(key) }.getOrNull()?.let(screens::add)
        }
        val at = Sheet.At.entries[trip.getInt(AT)]
        screens.last().at = at
        enter(screens.last(), 0)
        val a = from
        val b = to
        if (a == null || b == null || results == null) return
        val time = trip.getString(PLANNED_FOR)?.let(LocalDateTime::parse) ?: earliest()
        calculate(a, b, time, quiet = false) {
            if (results?.open != true) return@calculate
            val rides = trip.getIntArray(OPEN)
            val before = journeys?.firstOrNull { rides != null && ridesOf(it).contentEquals(rides) }
            if (before != null) go(tripScreen(before).also { it.at = at }) else replan()
        }
    }

    /** The screen that a [Screen.key] stands for, or null if it needs more than that. */
    private fun screenFor(key: String): Screen? {
        val words = key.split(" ")
        fun number(i: Int) = words[i].toInt()
        return when (words[0]) {
            RESULTS -> resultsScreen()
            SETTINGS -> settingsScreen()
            STOP -> stopScreen(number(1))
            STOPS -> stopsScreen(words.drop(1).map { it.toInt() })
            LINE -> lineScreen(number(1), number(2))
            TIMETABLE -> timetableScreen(number(1), number(2), number(3), number(4))
            else -> null
        }
    }

    /** Shows the steps of a journey from a notification. Behind it are the routes for the same trip, which renew themselves. */
    private fun openOuting(outing: Outing) {
        val turn = ++planning
        worker.execute {
            val j = router.withPaths(outing.journey, outing.from.point, outing.to.point)
            main.post {
                if (isDestroyed || turn != planning) {
                    if (!isDestroyed && current !in screens) enter(screens.last(), 0)
                    return@post
                }
                from = outing.from
                to = outing.to
                wish = null
                tooLate = false
                loose = false
                journeys = listOf(j)
                plannedFor = outing.day.atStartOfDay()
                journeysDay = outing.day
                chosen = routeOf(j)
                while (screens.size > 1) screens.removeAt(screens.lastIndex)
                screens += resultsScreen()
                go(tripScreen(j))
            }
        }
    }

    // ------------------------------------------------------------ from screen to screen

    /** Opens a screen on top of the others. */
    private fun go(screen: Screen) {
        screens += screen
        enter(screen, 1)
    }

    /** Puts a changed screen in the place of the one that is open. Its list stays where it was. */
    private fun swap(screen: Screen) {
        val y = current?.view?.scrollY ?: 0
        screen.at = sheet.at
        screen.typed = screens.last().typed
        screens[screens.lastIndex] = screen
        enter(screen, 0)
        screen.view.post { screen.view.scrollTo(0, y) }
    }

    /** Shows an open screen. [way] is 1 when it is new, -1 when someone came back to it, and 0 when neither. */
    private fun enter(screen: Screen, way: Int, typed: String? = null) {
        current?.let { if (it !== screen) it.at = sheet.at }
        if (way < 0 && screen.at == Sheet.At.LOW && screens.size > 1) screen.at = Sheet.At.HALF
        current = screen
        typing++
        refreshed = -REFRESH_MS
        main.removeCallbacks(ticker)
        if (typed == null) showBox() else openSearch(null, typed, keyboard = false)
        sheet.show(screen.view, way)
        arrange()
        sheet.settle(screen.at)
        screen.map()
        putBuses(screen.buses)
        updateBack()
        ticker.run()
    }

    private fun back(): Boolean {
        if (query != null) {
            showBox()
            updateBack()
            return true
        }
        if (screens.size < 2) return false
        val gone = screens.removeAt(screens.lastIndex)
        if (gone.key == RESULTS) forgetRoute()
        enter(screens.last(), -1, gone.typed)
        return true
    }

    /** Someone left the routes. */
    private fun forgetRoute() {
        from = null
        to = null
        wish = null
        journeys = null
        chosen = null
        loose = false
        planning++
    }

    /** Tells the panel its three heights, which depend on what is in it. */
    private fun arrange() {
        val screen = current ?: return
        if (root.height == 0) return
        val (low, half, full) = screen.heights()
        sheet.heights(low, half, full)
    }

    /** The screen has got another size, or is there for the first time. */
    private fun moveIn() {
        if (root.height == 0) return
        val was = sheet.heightOf(Sheet.At.FULL)
        arrange()
        if (sheet.heightOf(Sheet.At.FULL) != was) current?.frame()
    }

    /** The clock is on the map, or on the search. */
    private fun showBars() {
        val night = resources.configuration.isNightModeActive
        val above = if (if (box.full) night else map.dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        val below = if (night) 0 else WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(above or below,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
    }

    private var backCallback: OnBackInvokedCallback? = null

    /** From Android 13 on, the system must be told in advance whether the app handles "back". */
    private fun updateBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val wanted = screens.size > 1 || query != null
        val callback = backCallback
        if (wanted && callback == null) {
            backCallback = (if (Build.VERSION.SDK_INT >= 34) Peeling() else OnBackInvokedCallback { back() }).also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
            }
        } else if (!wanted && callback != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
            backCallback = null
        }
    }

    /** From Android 14 on, what is open follows the finger that is about to leave it. */
    @TargetApi(34)
    private inner class Peeling : OnBackAnimationCallback {
        override fun onBackProgressed(event: BackEvent) {
            if (!Pace.moving) return
            if (query != null) box.peel(event.progress) else sheet.peel(event.progress)
        }

        override fun onBackCancelled() = if (query != null) box.unpeel() else sheet.unpeel()

        override fun onBackInvoked() {
            back()
        }
    }

    @SuppressLint("GestureBackNavigation") // newer versions use the callback above
    @Deprecated("Used by Android 12 only")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!back()) super.onBackPressed()
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
    }

    // ------------------------------------------------------------ the box at the top

    /** What is in the box now, so that it does not change when there is no need. */
    private var boxed: Any? = null

    /** Shows what belongs to the open screen, and closes the search. */
    private fun showBox() {
        val screen = current ?: return
        if (query != null) hideKeyboard()
        query = null
        val want = listOf(screen.head, screen.title) + if (screen.head == Head.ENDS) listOf(from, to) else emptyList()
        if (want == boxed) return
        boxed = want
        val hint = getString(R.string.choose)
        box.show(when (screen.head) {
            Head.SEARCH -> box.home(getString(R.string.search_hint), { openSearch(null) }, { if (ready) go(settingsScreen()) })
            Head.TITLE -> box.title(screen.title, if (screen.key == TRIP) ({ openSearch(End.TO) }) else null, ::back)
            Head.ENDS -> box.ends(listOf(
                TopBox.End(R.drawable.ring, if (from?.mine == true) MapView.BLUE else ui.accent, from?.name, hint, getString(R.string.from)) { openSearch(End.FROM) },
                TopBox.End(R.drawable.place, ui.accent, to?.name, hint, getString(R.string.to)) { openSearch(End.TO) },
            ), ::back) {
                from = to.also { to = from }
                plan()
            }
        }, full = false)
        coverPanel(false)
    }

    /** While the search fills the screen, screen readers must not find what is behind it. */
    private fun coverPanel(covered: Boolean) {
        val mode = if (covered) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        for (v in listOf(map, locator, doubtRoom, sheet)) v.importantForAccessibility = mode
        showBars()
    }

    // ------------------------------------------------------------ search

    /** An open search for an [end] of the route, or for anything. */
    private class Query(val end: End?)

    private var query: Query? = null

    private fun openSearch(end: End?, text: String = "", keyboard: Boolean = true) {
        if (!ready) return
        val q = Query(end)
        query = q
        boxed = q
        val hint = getString(when (end) { null -> R.string.search_hint; End.FROM -> R.string.search_from; End.TO -> R.string.search_to })
        lateinit var view: TopBox.SearchView
        view = box.search(hint, text, ::back) { fillSearch(q, it, view.results) }
        fillSearch(q, text, view.results)
        view.input.setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
        view.list.setOnScrollChangeListener { _, _, y, _, old -> if (y != old && view.input.hasFocus()) hideKeyboard() }
        box.show(view.view, full = true)
        coverPanel(true)
        updateBack()
        if (keyboard) view.input.post {
            view.input.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(view.input, 0)
        }
    }

    private fun fillSearch(q: Query, text: String, results: LinearLayout) {
        val turn = ++typing
        if (text.isBlank()) {
            results.removeAllViews()
            if (q.end != null) results.addView(ui.mineResult(getString(R.string.my_location), getString(R.string.my_location_hint)) { locate(q.end) })
            val before = (trips.saved + trips.recent).flatMap { listOf(it.to, it.from) }.filter { !it.mine }.distinctBy { it.name }.take(PLACES_BEFORE)
            if (before.isNotEmpty()) {
                results.addView(ui.heading(getString(R.string.places_before)), ui.inset(12))
                for (p in before) results.addView(ui.placeResult(p.name, "") { set(q.end ?: End.TO, p) })
            }
            results.addView(ui.text(getString(if (q.end == null) R.string.search_about else R.string.place_hint), 14f, ui.muted), ui.inset(12))
            return
        }
        worker.execute {
            if (turn != typing) return@execute
            val found = find(text, lines = q.end == null)
            main.post {
                if (turn != typing || isDestroyed) return@post
                results.removeAllViews()
                if (found.isEmpty()) results.addView(ui.text(getString(R.string.nothing_found), 15f, ui.muted), ui.inset(12))
                found.forEach { results.addView(resultRow(it, q, text)) }
                results.addView(ui.row().apply { addView(ui.pill(getString(R.string.search_online), R.drawable.search) { searchOnline(text, q, results) }) }, ui.inset(12))
                results.addView(ui.text(getString(R.string.search_online_hint), 13f, ui.muted), ui.inset(6))
            }
        }
    }

    /**
     * Stops and other places together: whole names first, then beginnings, then the rest. With [lines], their
     * indexes are in between. A number means a line. A name means a place, though it is also in the titles of
     * many lines, unless it is the name of the line itself.
     */
    private fun find(query: String, lines: Boolean): List<Any> {
        val typed = Search.plain(query)
        val spots = places.find(query).groupBy { Search.match(Search.plain(it.name), typed) }
        val stops = search.places(query, if (spots.isEmpty()) 40 else 12).groupBy { Search.match(Search.plain(it.name), typed) }
        val named = (0..2).flatMap { stops[it].orEmpty() + spots[it].orEmpty() }
        if (!lines) return named
        val number = query.any { it.isDigit() }
        val (first, last) = search.lines(query).partition { number || typed.length > 2 && Search.match(Search.plain(net.lines[it].name), typed) < 2 }
        return first + named + last
    }

    private fun resultRow(found: Any, q: Query, text: String): View = when (found) {
        is Int -> ui.lineResult(net.lines[found]) { go(lineScreen(found, 0).also { it.typed = text }) }
        is Spot -> ui.spotResult(found) { set(q.end ?: End.TO, Place(found.name, found.point)) }
        is Search.Place -> ui.stopResult(found) {
            if (q.end != null) set(q.end, Place(found.name, found.point))
            else go((if (found.stops.size == 1) stopScreen(found.stops[0]) else stopsScreen(found.stops)).also { it.typed = text })
        }
        else -> error("not a search result")
    }

    private fun searchOnline(text: String, q: Query, results: LinearLayout) {
        val turn = ++typing
        hideKeyboard()
        results.removeAllViews()
        results.addView(ui.text(getString(R.string.searching_online), 15f, ui.muted), ui.inset(12))
        online.execute {
            val found = runCatching { Photon.search(text) }
            main.post {
                if (turn != typing || isDestroyed) return@post
                results.removeAllViews()
                val heading = when {
                    found.isFailure -> R.string.online_failed
                    found.getOrThrow().isEmpty() -> R.string.online_none
                    else -> R.string.found_online
                }
                results.addView(ui.text(getString(heading), 15f, ui.muted), ui.inset(12))
                found.getOrNull()?.forEach { results.addView(resultRow(it, q, text)) }
                if (found.isFailure) results.addView(ui.row().apply {
                    addView(ui.pill(getString(R.string.search_online), R.drawable.search) { searchOnline(text, q, results) })
                }, ui.inset(12))
            }
        }
    }

    // ------------------------------------------------------------ the first screen

    /** What the first screen looks like until the timetable is loaded. */
    private fun loadingScreen() = Screen(Head.SEARCH, getString(R.string.loading), 0, 0.5, Sheet.At.LOW).apply {
        list.addView(ui.heading(getString(R.string.your_trips)).apply { minimumHeight = ui.dp(44); gravity = Gravity.CENTER_VERTICAL }, ui.inset(0))
        repeat(3) { list.addView(ui.placeholder(48), ui.inset(12)) }
    }

    private fun messageScreen(text: String) = Screen(Head.SEARCH, text, 0, 0.5).apply { list.addView(ui.text(text, 16f, ui.ink), ui.inset(12)) }

    /** What the app opens with: the trips made before, and what comes to the stops nearby. */
    private fun homeScreen(): Screen = Screen(Head.SEARCH, getString(R.string.app_name), 0, 0.5, Sheet.At.LOW).apply {
        class Row(val trip: Trip, val view: Ui.TripRow)
        key = HOME
        val wifiNews = ui.column()
        val mapNews = ui.column()
        val tripList = ui.column()
        val nearList = ui.column()
        list.addView(wifiNews)
        list.addView(mapNews)
        list.addView(tripList)
        list.addView(ui.heading(getString(R.string.near_you)), ui.inset(14))
        list.addView(nearList)

        var rows = emptyList<Row>()
        var written: String? = null // the trips that are in the list
        var editing = false
        val plans = HashMap<Trip, Journey?>()
        var near: List<Stops.Near>? = null
        var day = now().toLocalDate()
        var arrivals: Arrivals? = null
        var onMap: List<Int>? = null
        var framed: Point? = null
        var turns = 0

        /** Says before it matters that finding the phone will be slow, and how to change that. */
        fun fillWifi() {
            val memory = getPreferences(MODE_PRIVATE)
            val needed = !memory.getBoolean(WIFI_READ, false) && mayLocate() && noWifi()
            if (needed == wifiNews.childCount > 0) return
            wifiNews.removeAllViews()
            if (!needed) return
            wifiNews.addView(ui.notice(getString(R.string.wifi_before)) {
                memory.edit().putBoolean(WIFI_READ, true).apply()
                fillWifi()
            }, ui.inset(4))
            wifiNews.addView(ui.row().apply { addView(ui.pill(getString(R.string.wifi_allow), action = ::askForWifi)) }, ui.inset(8))
        }

        var percent: TextView? = null
        var failureRead = false
        download = {
            val progress = offline.progress
            val line = percent
            if (progress != null) {
                failureRead = false
                val words = getString(R.string.downloading_map, progress)
                if (line != null) line.text = words else {
                    mapNews.removeAllViews()
                    mapNews.addView(ui.notice(words).also { percent = it }, ui.inset(4))
                }
            } else {
                percent = null
                mapNews.removeAllViews()
                if (offline.failed && !failureRead) {
                    mapNews.addView(ui.notice(getString(R.string.map_failed)) { failureRead = true; download() }, ui.inset(4))
                    mapNews.addView(ui.row().apply { addView(ui.pill(getString(R.string.try_again)) { offline.download() }) }, ui.inset(8))
                }
            }
        }

        fun fillTrips() {
            written = trips.toString()
            tripList.removeAllViews()
            val all = trips.saved + trips.recent
            if (all.isEmpty()) editing = false
            val word = ui.word(getString(if (editing) R.string.done else R.string.edit)) { editing = !editing; fill() }
            word.visibility = if (all.isEmpty()) View.INVISIBLE else View.VISIBLE
            tripList.addView(ui.heading(getString(R.string.your_trips), word))
            if (all.isEmpty()) tripList.addView(ui.text(getString(R.string.no_trips), 14f, ui.muted).also { least = it }, ui.inset(0))
            rows = all.map { trip ->
                val row = ui.tripRow(titleOf(trip), trip.saved, { if (editing) nameTrip(trip) else openTrip(trip) },
                    if (!editing) null else getString(R.string.remove_trip, titleOf(trip)) to { trips.remove(trip); tripsChanged() })
                tripList.addView(row.view)
                Row(trip, row)
            }
            rows.firstOrNull()?.let { least = it.view.view }
            if (editing && trips.recent.isNotEmpty()) tripList.addView(ui.word(getString(R.string.clear_recent)) {
                trips.forgetRecent()
                tripsChanged()
            }.apply { gravity = Gravity.CENTER_VERTICAL })
        }

        fun lost(trip: Trip) = here == null && (trip.from.mine || trip.to.mine)
        fun fillPlans() = rows.forEach { row ->
            val lines = row.view.lines
            lines.removeAllViews()
            val j = plans[row.trip]
            val lost = lost(row.trip)
            fun say(text: Int) = lines.addView(ui.text(getString(text), 13f, ui.muted))
            when {
                lost && !mayLocate() -> say(R.string.trip_no_location)
                lost && row === rows.first { lost(it.trip) } -> say(noPlace ?: R.string.trip_waiting)
                lost -> say(noPlace?.takeIf { it == R.string.location_off } ?: R.string.trip_waiting) // the long advice is said once
                row.trip !in plans -> lines.addView(ui.placeholder(22, 110))
                j == null -> say(R.string.trip_none)
                j.rides.isEmpty() -> say(R.string.walk_only)
                else -> j.rides.map { net.line(it.pattern) }.let { all -> ui.colors(all).forEachIndexed { i, c ->
                    if (i > 0) lines.addView(ui.then())
                    lines.addView(ui.chip(all[i], c))
                } }
            }
        }

        fun fillNear() {
            val found = near
            if (found != null && arrivals?.renew(day, found.flatMap { it.services.take(CARD_LINES) }) == true) return
            nearList.removeAllViews()
            fun say(text: Int) = nearList.addView(ui.text(getString(text), 14f, ui.muted), ui.inset(8))
            when {
                !mayLocate() -> nearList.addView(ui.row().apply { addView(ui.pill(getString(R.string.show_near), R.drawable.locate) { askForLocation { refreshNow() } }) }, ui.inset(8))
                found == null && here == null && noPlace != null -> say(noPlace!!)
                found == null -> repeat(4) { nearList.addView(ui.placeholder(if (it % 4 == 0) 40 else 28), ui.inset(14)) }
                found.isEmpty() -> say(R.string.near_none)
            }
            arrivals = Arrivals(day).apply {
                found?.forEachIndexed { i, stop ->
                    if (i > 0) nearList.addView(ui.divider())
                    addStop(stop, this, nearList)
                }
            }
        }

        fun calculate() {
            val turn = ++turns // the phone may move on until this is done, but only the latest one counts
            val p = here
            val time = now()
            val all = rows.map { it.trip }
            worker.execute {
                val second = time.toLocalTime().toSecondOfDay()
                val date = time.toLocalDate()
                val found = p?.let { stops.worthwhile(router.stopsNear(it, NEAR_METRES), date, second, NEAR_STOPS) }
                main.post {
                    if (isDestroyed || turn != turns) return@post
                    val first = near == null
                    day = date
                    near = found
                    nearby = found.orEmpty()
                    fillNear()
                    if (first && found != null) ui.appear(nearList)
                    val ids = found?.map { it.stop }
                    if (p != null && ids != null && ids != onMap) {
                        onMap = ids
                        val close = ids.take(3).map { net.stopPoint[it] }
                        val across = close.map { Point(2 * p.lat - it.lat, 2 * p.lon - it.lon) } // so that the phone is in the middle
                        // The map does not follow every step, but it is right when someone comes back to this screen.
                        val away = !open || framed.let { it == null || it.metresTo(p) >= AWAY }
                        if (away) framed = p
                        map(MapView.Scene(markers = signs(ids)), (close + across + p).takeIf { away }, CLOSE_HOME, gently = true)
                    }
                    if (open) update()
                }
                val made = all.associateWith { trip ->
                    val a = if (trip.from.mine) p else trip.from.point
                    val b = if (trip.to.mine) p else trip.to.point
                    if (a == null || b == null) null else router.plan(a, b, date, second, rare = false).firstOrNull()
                }
                main.post {
                    if (isDestroyed || turn != turns) return@post
                    plans.clear()
                    plans += made
                    day = date
                    fillPlans()
                    if (open) update()
                }
            }
        }

        fill = {
            fillTrips()
            fillPlans()
            if (rows.any { it.trip !in plans }) calculate()
            update()
        }
        refresh = {
            if (written != trips.toString()) {
                fillTrips()
                fillPlans()
            }
            if (near == null) fillNear()
            calculate()
            findMe {
                if (here == null) { // there is something to say about it
                    fillNear()
                    fillPlans()
                } else calculate()
            }
        }
        update = {
            fillWifi()
            val second = Stops.secondOf(day, now())
            for (row in rows) {
                val times = row.view.times
                val j = plans[row.trip]
                when {
                    j == null -> ui.show(times, "", live = false, "")
                    j.rides.isEmpty() -> ui.show(times, words.between(j.start, j.end), live = false, getString(R.string.on_foot))
                    else -> {
                        val left = j.start - second
                        val soon = if (left < 60) getString(R.string.now_short) else getString(R.string.in_time, minutes(left / 60 * 60))
                        ui.show(times, soon, live = false, getString(R.string.arrive, clock(j.end)))
                        times.first.contentDescription = words.leaveIn(left)
                    }
                }
            }
            arrivals?.run { write() }
        }
        fillTrips()
        fillPlans()
        fillNear()
        download()
    }

    private fun titleOf(trip: Trip) = when {
        trip.saved -> trip.name
        trip.from.mine -> trip.to.name
        else -> getString(R.string.trip_between, trip.from.name, trip.to.name)
    }

    private fun openTrip(trip: Trip) {
        fun place(p: Place) = if (!p.mine) p else here?.let(::myPlace)
        val a = place(trip.from)
        val b = place(trip.to)
        if (a == null || b == null) {
            if (mayLocate()) ui.toast(getString(R.string.trip_waiting)) else askForLocation { refreshNow() }
            return
        }
        from = a
        to = b
        wish = null
        openPlanned()
    }

    private fun myPlace(p: Point) = Place(getString(R.string.my_location), p, mine = true)

    private fun saveTrips() = getPreferences(MODE_PRIVATE).edit().putString(TRIPS, trips.toString()).apply()

    private fun tripsChanged() {
        saveTrips()
        screens.filter { it.key == HOME || it.key == RESULTS }.forEach { it.fill() }
    }

    /** Asks for a name to save a trip under. A saved trip can also be removed. */
    private fun nameTrip(trip: Trip) {
        val old = trips.find(trip)?.takeIf { it.saved }
        val name = ui.input(trip.to.name).apply { setText(old?.name ?: trip.to.name); selectAll() }
        val frame = FrameLayout(this).apply {
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0)
            addView(name)
        }
        AlertDialog.Builder(this).setTitle(R.string.save_title).setView(frame)
            .setPositiveButton(R.string.save) { _, _ ->
                trips.save(trip, name.text.toString())
                tripsChanged()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .apply {
                if (old != null) setNeutralButton(R.string.remove) { _, _ ->
                    trips.remove(old)
                    tripsChanged()
                }
            }.show()
    }

    // ------------------------------------------------------------ routes

    /** The open list of routes, if there is one. */
    private val results get() = screens.firstOrNull { it.key == RESULTS }

    /** Opens the routes, or goes back to them. */
    private fun openResults() {
        val old = results
        if (old == null) return go(resultsScreen())
        val way = if (old.open) 0 else -1
        while (screens.last() !== old) screens.removeAt(screens.lastIndex)
        old.fill()
        enter(old, way)
    }

    /** Opens the routes between the two ends and starts looking for them. */
    private fun openPlanned() {
        plan()
        openResults()
    }

    private fun resultsScreen(): Screen = Screen(Head.ENDS, getString(R.string.routes), 176, 0.46).apply {
        key = RESULTS
        val pills = ui.flow(8)
        val found = ui.column()
        list.addView(pills, ui.inset(4))
        list.addView(found, ui.spaced(12))
        var onMap: Any? = Unit // the route that the map was last moved to
        var waiting = false
        var facts = emptyList<Pair<Journey, TextView>>()

        fun fillPills() {
            pills.removeAllViews()
            val time = wish
            pills.addView(ui.pill(if (time == null) getString(R.string.leave_now) else getString(if (time.arrive) R.string.arrive_by else R.string.leave_at, whenOf(time.time)), R.drawable.clock) { chooseTime() })
            if (time != null) pills.addView(ui.pill(getString(R.string.now)) { wish = null; plan() })
            val a = from ?: return
            val b = to ?: return
            val saved = trips.find(Trip(a, b))?.saved == true
            pills.addView(ui.pill(getString(if (saved) R.string.saved_trip else R.string.save_trip), if (saved) R.drawable.star else R.drawable.star_empty,
                description = getString(if (saved) R.string.saved_trip_long else R.string.save_trip_long)) { nameTrip(Trip(a, b)) })
        }

        fill = {
            fillPills()
            found.removeAllViews()
            facts = emptyList()
            val all = journeys
            val shown = all?.let(::shown)
            when {
                from == null || to == null -> found.addView(ui.text(getString(R.string.route_hint), 14f, ui.muted), ui.inset(4))
                all == null -> repeat(3) {
                    found.addView(ui.divider())
                    found.addView(ui.placeholder(20), ui.inset(16))
                    found.addView(ui.placeholder(28), ui.inset(9))
                    found.addView(ui.placeholder(16, 200), ui.inset(9).apply { width = ui.dp(200); bottomMargin = ui.dp(16) })
                }
                all.isEmpty() -> found.addView(ui.text(getString(R.string.no_route), 15f, ui.ink), ui.inset(4))
                else -> {
                    val goal = wish
                    if (tooLate && goal != null) found.addView(ui.notice(getString(R.string.too_late, whenOf(goal.time))), ui.inset(0).apply { bottomMargin = ui.dp(12) })
                    showExpiry(all, found)
                    facts = all.map { j ->
                        val text = ui.text("", 13f, ui.muted)
                        found.addView(ui.divider())
                        found.addView(journeyCard(j, marked = j === shown && all.size > 1, text))
                        j to text
                    }
                }
            }
            if (waiting && all != null) ui.appear(found)
            waiting = all == null
            val route = shown?.let(::routeOf)
            val moved = route != onMap || route == null
            onMap = route
            if (shown != null) sceneOf(shown).let { (scene, _) -> map(scene, scene.points.takeIf { moved }, gently = true) }
            else map(endsScene(), listOfNotNull(from?.point, to?.point))
            if (open) showBox()
            update()
        }
        refresh = {
            here?.let(::moved) // it may have been found while a route was open
            replan()
        }
        update = {
            val second = Stops.secondOf(journeysDay, now())
            for ((j, text) in facts) {
                val left = j.start - second
                // The time to leave is of no use for a trip on another day, and a walk can begin at any time.
                val leave = if (wish?.arrive == false || j.rides.isEmpty() && wish == null || left < -60 || wish != null && left > SOON) emptyList() else listOf(words.leaveIn(left))
                text.text = ui.join(leave + factsOf(j))
            }
        }
        fill()
    }

    /** The same route at another time is still the same route. */
    private fun routeOf(j: Journey): Any = j.rides.map { Triple(it.pattern, it.board, it.alight) }

    /** The journey to draw on the map: the one that was opened last, or else the first. */
    private fun shown(found: List<Journey>) = found.firstOrNull { routeOf(it) == chosen } ?: found.firstOrNull()

    private fun now(): LocalDateTime = LocalDateTime.now(ISTANBUL)

    /** From when on someone can leave. */
    private fun earliest() = wish?.takeIf { !it.arrive }?.time ?: now()

    /** A time, with its day if that is not today. */
    private fun whenOf(time: LocalDateTime): String = time.format(if (time.toLocalDate() == now().toLocalDate()) HOUR else WHEN)

    private fun plan() {
        journeys = null
        chosen = null
        planning++
        val a = from
        val b = to
        if (a != null && b != null) {
            trips.used(Trip(a, b))
            saveTrips()
            calculate(a, b, earliest(), quiet = false)
        }
        results?.fill?.invoke()
    }

    /**
     * Finds journeys in the background and shows them, for someone who can leave from [time] on. A [quiet] search
     * leaves the old ones on the screen until then, and comes to nothing if the list of routes is no longer open.
     */
    private fun calculate(a: Place, b: Place, time: LocalDateTime, quiet: Boolean, then: () -> Unit = {}) {
        val turn = ++planning
        loose = (a.mine || b.mine) && spot?.trust != Trust.SURE
        astray = null
        val goal = wish?.takeIf { it.arrive }?.time
        worker.execute {
            fun leaving(from: LocalDateTime) = from.toLocalDate() to router.plan(a.point, b.point, from.toLocalDate(), from.toLocalTime().toSecondOfDay())
            val inTime = goal?.let { arriving(a.point, b.point, it, time) }
            val missed = inTime != null && inTime.second.isEmpty()
            // Then the soonest ones are the best that is left, also when the goal is on a later day.
            val (day, found) = if (!missed) inTime ?: leaving(time) else leaving(maxOf(time, goal.minusHours(6)))
            main.post {
                if (turn != planning || isDestroyed || quiet && results?.open != true) return@post
                val same = found == journeys && day == journeysDay && missed == tooLate && a.point == from?.point && b.point == to?.point
                from = a
                to = b
                journeys = found
                journeysDay = day
                plannedFor = time
                tooLate = missed
                if (!same) results?.fill?.invoke()
                then()
                here?.let(::moved)
            }
        }
    }

    /** Journeys that are there some minutes before [goal], or else just in time, and the day that their times count from. */
    private fun arriving(a: Point, b: Point, goal: LocalDateTime, earliest: LocalDateTime): Pair<LocalDate, List<Journey>> {
        // A journey that ends in the night may begin on the evening before.
        val day = if (goal.hour < NIGHT_ENDS) goal.toLocalDate().minusDays(1) else goal.toLocalDate()
        val first = maxOf(0, Stops.secondOf(day, earliest))
        fun by(deadline: Int) = router.planBy(a, b, day, deadline, first)
        val deadline = Stops.secondOf(day, goal)
        return day to by(deadline - EARLY).ifEmpty { by(deadline) }
    }

    /** Brings the routes up to date. A time to leave that someone chose stays as it is. */
    private fun replan() {
        val a = from ?: return
        val b = to ?: return
        if (wish?.arrive == false || journeys == null || Duration.between(plannedFor, now()).seconds < 45) return
        calculate(a, b, now(), quiet = true)
    }

    /** Someone has chosen one end of a route. If the other one is missing, it is where the phone is, or it is asked for. */
    private fun set(end: End, place: Place) {
        if (end == End.FROM) from = place else to = place
        if (end == End.TO && from == null) from = here?.let(::myPlace)
        if (from != null && to != null) return openPlanned()
        journeys = null
        openResults()
        when {
            to == null -> openSearch(End.TO)
            mayLocate() -> locate(End.FROM)
            else -> askForLocation { locate(End.FROM) }
        }
    }

    /** Asks when to leave or to arrive, all in one window. */
    private fun chooseTime() {
        val old = wish
        var way = old?.arrive // null is "leave now"
        val now = now()
        var time = old?.time ?: now
        var touched = old != null
        val clock = layoutInflater.inflate(R.layout.time, null) as TimePicker
        clock.setIs24HourView(false)
        val ways = ui.flow(8)
        val days = ui.flow(8)
        val content = ui.column().apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0)
            addView(ways)
            addView(days, ui.spaced(16))
            addView(clock, ui.spaced(4))
        }

        fun fill() {
            ways.removeAllViews()
            for ((text, value) in listOf(R.string.leave_now to null, R.string.way_leave to false, R.string.way_arrive to true)) {
                ways.addView(ui.choice(getString(text), way == value) {
                    clock.clearFocus() // takes over what was typed
                    way = value
                    // Until someone sets a time, it is one that makes sense.
                    if (!touched) time = if (value == true) now.plusMinutes(60L + (5 - now.minute % 5) % 5) else now
                    fill()
                })
            }
            days.visibility = if (way == null) View.GONE else View.VISIBLE
            clock.visibility = days.visibility
            days.removeAllViews()
            val day = time.toLocalDate()
            fun day(name: String, chosen: Boolean, action: () -> Unit) = days.addView(ui.choice(name, chosen, action))
            fun take(new: LocalDate) {
                clock.clearFocus()
                touched = true
                time = time.with(new)
                fill()
            }
            val today = now.toLocalDate()
            day(getString(R.string.today), day == today) { take(today) }
            day(getString(R.string.tomorrow), day == today.plusDays(1)) { take(today.plusDays(1)) }
            val other = day != today && day != today.plusDays(1)
            day(if (other) day.format(SHORT_DAY) else getString(R.string.other_day), other) {
                DatePickerDialog(this, { _, y, m, d -> take(LocalDate.of(y, m + 1, d)) }, day.year, day.monthValue - 1, day.dayOfMonth).apply {
                    datePicker.minDate = today.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                }.show()
            }
            clock.setOnTimeChangedListener(null)
            clock.hour = time.hour
            clock.minute = time.minute
            clock.setOnTimeChangedListener { _, h, m ->
                touched = true
                time = time.withHour(h).withMinute(m)
            }
        }
        fill()
        AlertDialog.Builder(this).setTitle(R.string.when_title).setView(ui.scroll(content))
            .setPositiveButton(R.string.done) { _, _ ->
                clock.clearFocus()
                wish = way?.let { Wish(time.truncatedTo(ChronoUnit.MINUTES), it) }
                plan()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun choosePoint(p: Point) {
        AlertDialog.Builder(this).setTitle(R.string.point_on_map)
            .setItems(arrayOf(getString(R.string.start_here), getString(R.string.go_here))) { _, i ->
                set(if (i == 0) End.FROM else End.TO, Place(getString(R.string.point_on_map), p))
            }.show()
    }

    // ------------------------------------------------------------ location

    /** What was wanted while Android asks whether the app may know the location. */
    private var onAllowed: (() -> Unit)? = null

    private fun mayLocate() = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun askForLocation(then: () -> Unit) {
        onAllowed = then
        requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
    }

    /** Lets the open screen ask for new data at once. */
    private fun refreshNow() {
        refreshed = -REFRESH_MS
        ticker.run()
    }

    private fun locate(end: End) {
        if (!mayLocate()) return askForLocation { locate(end) }
        val started = position { p -> if (p == null) ui.toast(getString(R.string.no_location)) else set(end, myPlace(p)) }
        ui.toast(getString(if (started) R.string.locating else R.string.location_off))
    }

    /** Moves the map to the phone. */
    private fun showMe() {
        if (!mayLocate()) return askForLocation { showMe(); refreshNow() }
        fun show(p: Point) {
            current?.look(listOf(p), CLOSE_HOME)
            map.ping()
        }
        val known = here
        if (known != null) show(known)
        val started = position { p ->
            if (p == null) {
                ui.toast(getString(R.string.no_location))
                return@position
            }
            if (known == null || known.metresTo(p) > 30) show(p)
        }
        following = spot?.trust != Trust.SURE
        if (known == null || !started) ui.toast(getString(if (started) R.string.locating else R.string.location_off))
    }

    /** Whether the phone could be found when that was last looked at, or null before the first time. */
    private var findable: Boolean? = null

    /** Android tells this when location is turned on or off, which needs no more than a swipe from the top while the app is open. */
    private val switched = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            locationChanged()
        }
    }

    /** Looks for the phone at once if that has become possible, and says so if it no longer is. Returns whether anything has changed. */
    private fun locationChanged(): Boolean {
        val can = mayLocate() && whereabouts(getSystemService(LocationManager::class.java)) != null
        val before = findable
        findable = can
        if (!can) stopLooking()
        if (before == null || before == can) return false
        seek()
        refreshNow()
        return true
    }

    /** Why the first screen has no location yet, if there is a reason. */
    private var noPlace: Int? = null

    /** Whether only satellites can find the phone. That takes long and rarely works indoors. */
    private fun onlySatellites(): Boolean {
        val manager = getSystemService(LocationManager::class.java)
        val network = LocationManager.NETWORK_PROVIDER
        return whereabouts(manager) != null && network in manager.allProviders && !manager.isProviderEnabled(network)
    }

    /** Whether Android may not use the Wi-Fi networks nearby, because Wi-Fi is off and so is the search for them. Then only masts and satellites are left. */
    @Suppress("DEPRECATION") // there is nothing else that tells this
    private fun noWifi() = runCatching {
        val wifi = getSystemService(WifiManager::class.java)
        !wifi.isWifiEnabled && !wifi.isScanAlwaysAvailable
    }.getOrDefault(false)

    /** Lets Android ask whether it may look for Wi-Fi networks while Wi-Fi is off. */
    private fun askForWifi() {
        runCatching { startActivityForResult(Intent(WifiManager.ACTION_REQUEST_SCAN_ALWAYS_AVAILABLE), WIFI) }.onFailure { openLocationSettings() }
    }

    private fun openLocationSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
    }

    @Deprecated("Deprecated in Java") // but the way for an activity without a library
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code != WIFI) return
        if (seek != null) listen() // so that Android looks again at once
        sayDoubt()
        current?.let { if (it.key == SETTINGS) it.fill() else it.update() }
    }

    /** Writes the note on the map about the place of the phone, or takes it away. */
    private fun sayDoubt() {
        val known = spot
        val sure = known?.trust == Trust.SURE
        val elsewhere = current?.key == TRIP && loose && sure && astray == true
        val off = !sure && whereabouts(getSystemService(LocationManager::class.java)) == null
        val help = mayLocate() && !sure && onlySatellites()
        val wifi = mayLocate() && !sure && !off && !help && noWifi()
        val text = when {
            elsewhere -> getString(R.string.place_elsewhere)
            !mayLocate() || sure -> ""
            else -> listOfNotNull(
                when {
                    known == null -> null
                    known.trust == Trust.ROUGH -> getString(R.string.place_rough, roughly(known.metres))
                    else -> getString(R.string.place_old, ago(SystemClock.elapsedRealtime() - known.at))
                },
                when {
                    help -> getString(R.string.place_help)
                    wifi -> getString(R.string.place_wifi)
                    known == null -> null // the list says it
                    off -> getString(R.string.location_off)
                    seek != null -> getString(R.string.place_updating)
                    else -> null
                },
            ).joinToString("\n")
        }
        ui.note(doubt, text, when {
            elsewhere -> { { back() } }
            wifi -> { { askForWifi() } }
            help || off && text != "" -> { { openLocationSettings() } }
            else -> null
        })
    }

    private fun roughly(metres: Float) = if (metres < 950) getString(R.string.metres, maxOf(1, (metres / 50).roundToInt()) * 50) else getString(R.string.km, metres / 1000.0)

    private fun ago(age: Long): String {
        val minutes = maxOf(1, age / 60_000).toInt()
        return if (minutes < 60) getString(R.string.minutes, minutes) else getString(R.string.about_hours, (minutes + 30) / 60)
    }

    /** What the first screen does when the phone has moved, or when there is something to say about its location. */
    private var onMoved: () -> Unit = {}

    /** Finds the phone for the first screen. [then] is called each time that something is new. */
    private fun findMe(then: () -> Unit) {
        onMoved = then
        if (!mayLocate()) return
        val started = seek()
        if (here != null) return
        if (!started) noPlace = R.string.location_off
        else if (noPlace == R.string.location_off) noPlace = null // it is on now, and the phone is being looked for
        else return
        then()
    }

    /** The last exact place, also if only rough ones came after it. It is read from what [keep] has written once. */
    private var certain: Found? = null

    /** All places that are known from before: from this app's searches, from any source of the phone, and from the last time. */
    @SuppressLint("MissingPermission") // only called if mayLocate
    private fun remembered(): List<Found> {
        val manager = getSystemService(LocationManager::class.java)
        val others = manager.allProviders.mapNotNull { manager.getLastKnownLocation(it) }
            .map { Found(Point(it.latitude, it.longitude), metresOf(it), it.elapsedRealtimeNanos / 1_000_000, Trust.OLD) }
        // Android forgets it when location is turned off or the phone restarts. The clock may have been changed since.
        if (certain == null) certain = getPreferences(MODE_PRIVATE).getString(LAST_PLACE, null)?.split(" ")?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 4 }?.let { (lat, lon, metres, at) ->
            val age = System.currentTimeMillis() - at.toLong()
            if (age < 0) null else Found(Point(lat, lon), metres.toFloat(), SystemClock.elapsedRealtime() - age, Trust.OLD)
        }
        return listOfNotNull(spot, certain) + others
    }

    /** When a place was last kept, in the time of [SystemClock.elapsedRealtime]. */
    private var kept = -REFRESH_MS

    /** Keeps the last place for the next start, on this phone only. */
    private fun keep(s: Found) {
        kept = SystemClock.elapsedRealtime()
        val at = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - s.at)
        getPreferences(MODE_PRIVATE).edit().putString(LAST_PLACE, "${s.point.lat} ${s.point.lon} ${s.metres} $at").apply()
    }

    /** Without a known accuracy it may be anything, so it counts as rough. */
    private fun metresOf(l: Location) = if (l.hasAccuracy()) l.accuracy else 99_999f

    /** The search for the phone that is going on. */
    private var seek: Seek? = null

    /** Whether the phone has been found and its place is being renewed. */
    private var tracking = false

    /** The first search since the app came to the front. */
    private var timed: Seek? = null

    /** The map goes along with the phone until its place is certain, after a tap on the button for that. */
    private var following = false

    /** The routes on the screen begin or end at a place of the phone that was not certain. */
    private var loose = false

    /** Whether the phone turned out to be far from there, or null before its place was certain. Who then walks along the route is not astray. */
    private var astray: Boolean? = null

    /** Those who wait for the position. */
    private val askers = ArrayList<(Point?) -> Unit>()
    private val listener = LocationListener { l ->
        val p = Point(l.latitude, l.longitude)
        val metres = metresOf(l)
        val at = l.elapsedRealtimeNanos / 1_000_000 // it can come from a while ago
        val known = spot
        if (seek == null && known != null) {
            val rough = onlyRoughly()
            if (rough || !known.refutedBy(p, metres, at)) {
                known.next(p, metres, at, rough)?.let(::use)
                return@LocationListener
            }
            seek(doubt = true)
        }
        val s = seek
        tell(s?.hear(p, metres, at, SystemClock.elapsedRealtime()), l.provider.orEmpty())
    }
    private val lookAgain = Runnable { tell(seek?.look(SystemClock.elapsedRealtime())) }
    private val sayNothingYet = Runnable {
        if (here == null && seek != null) {
            noPlace = R.string.no_location
            onMoved()
        }
    }

    /**
     * Asks for the phone's position. [then] gets it once, or null if it takes long. The search goes on after that.
     * Returns false if location is turned off or not allowed.
     */
    private fun position(then: (Point?) -> Unit): Boolean {
        if (!seek()) return false
        val known = here
        if (known != null) { // better than waiting for one that may not come, and corrected when that does
            main.post { if (!isDestroyed) then(known) }
            return true
        }
        askers += then
        main.postDelayed({ if (!isDestroyed && askers.remove(then)) then(null) }, LOCATE_MS)
        return true
    }

    /** Whether the app may only know the rough position. */
    private fun onlyRoughly() = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED

    /**
     * Starts to look for the phone, if that is not going on already and its place is not known. With [doubt], the place
     * that is known has turned out to be wrong. Returns false if location is turned off or not allowed.
     */
    private fun seek(doubt: Boolean = false): Boolean {
        if (!mayLocate()) return false
        val can = whereabouts(getSystemService(LocationManager::class.java)) != null
        if (can && (seek != null || tracking && !doubt && !outdated())) return true
        val began = SystemClock.elapsedRealtime()
        val before = remembered()
        val new = Seek(began, onlyRoughly(), Seek.newest(before, began), doubt, Seek.exact(before))
        // Also when location is off, the last place is better than none.
        val known = new.told
        if (known != null && (known.at != spot?.at || known.trust != spot?.trust)) use(known)
        if (!can) return false
        if (timed == null) timed = new
        if (new.over) {
            track()
            return true
        }
        seek = new
        listen()
        main.postDelayed(lookAgain, Seek.PATIENCE)
        main.postDelayed(sayNothingYet, LOCATE_MS)
        return true
    }

    /** Looks again with everything if the place of the phone has not been renewed for a while, as after a ride with the metro. */
    private fun keepUp() {
        val s = seek
        if (s != null) tell(s.look(SystemClock.elapsedRealtime())) else if (outdated()) seek()
    }

    private fun outdated() = spot.let { it == null || SystemClock.elapsedRealtime() - it.at > if (onlyRoughly()) ROUGH_MS else Seek.NOW }

    /**
     * Listens to every source at once, also to those that are off: they join in when they are turned on. One alone can
     * stay silent, such as GPS indoors, and one short question is often over before GPS has found its satellites.
     */
    private fun listen() {
        tracking = false
        hear(SOURCES, 1000)
    }

    /** Renews the place of the phone while the app is open, so that it is known whenever it is needed. The best source is enough for that. */
    private fun track() {
        if (tracking) return
        val manager = getSystemService(LocationManager::class.java)
        manager.removeUpdates(listener)
        hear(listOfNotNull(whereabouts(manager)), TRACK_MS)
        tracking = true
    }

    @SuppressLint("MissingPermission") // only called if mayLocate
    private fun hear(sources: List<String>, every: Long) {
        if (!visible) return
        val manager = getSystemService(LocationManager::class.java)
        // The default quality would leave GPS off.
        val request = LocationRequest.Builder(every).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).build()
        for (source in sources) if (source in manager.allProviders) runCatching { manager.requestLocationUpdates(source, request, mainExecutor, listener) }
    }

    private fun stopSeeking() {
        seek = null
        for (r in listOf(lookAgain, sayNothingYet)) main.removeCallbacks(r)
    }

    /** Ends a search, and does not renew the place any more. */
    private fun stopLooking() {
        seek?.let { note(it, "") }
        stopSeeking()
        tracking = false
        getSystemService(LocationManager::class.java).removeUpdates(listener)
    }

    /** Takes what a search has found, and ends the search if that is exact. [source] is what found it. */
    private fun tell(new: Found?, source: String = "") {
        seek?.takeIf { it.over }?.let {
            note(it, source)
            stopSeeking()
            track()
            current?.takeIf { s -> s.key == SETTINGS }?.update?.invoke()
        }
        if (new != null && !isDestroyed) use(new) else sayDoubt()
    }

    /** Writes down how a search went, for the settings. */
    private fun note(s: Seek, source: String) {
        val took = SystemClock.elapsedRealtime() - s.began
        if (took < TRIED_MS && !(s.over && s === timed)) return
        val began = System.currentTimeMillis() - took
        val store = getPreferences(MODE_PRIVATE)
        store.edit().putString(TRIED, Tried.add(store.getString(TRIED, "").orEmpty(), Tried(began, s.roughAfter, s.exactAfter, source, !noWifi()))).apply()
    }

    /** The place that the lists and routes were last made for, and when that was. */
    private var counted: Point? = null
    private var countedAt = 0L

    /** From now on, the phone is there. */
    private fun use(new: Found) {
        val old = spot
        val p = new.point
        val now = SystemClock.elapsedRealtime()
        spot = new
        if (new.trust == Trust.SURE) {
            if (new.metres <= Seek.EXACT || onlyRoughly()) {
                certain = new
                if (old?.trust != Trust.SURE || now - kept >= REFRESH_MS) keep(new)
            }
            val start = listOfNotNull(from, to).firstOrNull { it.mine }?.point
            if (loose && astray == null && start != null) {
                astray = p.metresTo(start) > ELSEWHERE
                if (p.metresTo(start) < MOVED) loose = false
            }
        }
        if (new.trust != Trust.OLD) noPlace = null
        sayDoubt()
        if (following && (old == null || old.point.metresTo(p) > 30)) current?.look(listOf(p), CLOSE_HOME)
        if (new.trust == Trust.SURE) following = false
        val asked = askers.toList()
        askers.clear()
        for (then in asked) then(p)
        if (counted.let { it != null && it.metresTo(p) < MOVED }) return
        // A correction is used at once. Who only walks on gets new lists now and then.
        if (counted != null && old?.trust == Trust.SURE && now - countedAt < MOVED_MS) return
        counted = p
        countedAt = now
        onMoved()
        if (asked.isEmpty()) moved(p)
    }

    /** Plans the journeys on the screen again from where the phone is now. */
    private fun moved(p: Point) {
        val a = from ?: return
        val b = to ?: return
        if (wish?.arrive == false && !loose || !a.mine && !b.mine || journeys == null || results?.open != true) return
        if (p.metresTo((if (a.mine) a else b).point) < MOVED) return
        fun there(place: Place) = if (place.mine) Place(place.name, p, mine = true) else place
        calculate(there(a), there(b), earliest(), quiet = true)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == FOLLOW || code == REMIND) return allowed(code)
        if (code != 1) return
        val then = onAllowed
        onAllowed = null
        if (results.none { it == PackageManager.PERMISSION_GRANTED }) return ui.toast(getString(R.string.location_denied))
        seek()
        if (then != null) then() else refreshNow()
    }

    // ------------------------------------------------------------ following a trip

    /** What the button for alerts was tapped for, while Android asks for permission. */
    private var wanted: Outing? = null

    private fun mayNotify() = getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    private fun ask(outing: Outing, code: Int) {
        wanted = outing
        val missing = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 && !mayNotify()) missing += Manifest.permission.POST_NOTIFICATIONS
        if (code == FOLLOW && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            missing += listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (missing.isEmpty()) allowed(code) else requestPermissions(missing.toTypedArray(), code)
    }

    private fun allowed(code: Int) {
        val outing = wanted ?: return
        wanted = null
        when {
            !mayNotify() -> ui.toast(getString(R.string.follow_needs_notices))
            code == REMIND -> Reminder.set(this, outing)
            !mayLocate() -> ui.toast(getString(R.string.follow_needs_location))
            else -> {
                if (Reminder.isSet(this, outing)) Reminder.cancel(this)
                FollowService.start(this, outing)
            }
        }
        main.postDelayed({ current?.update?.invoke() }, 300) // the service needs a moment to begin
    }

    // ------------------------------------------------------------ journeys

    private fun clock(seconds: Int) = words.clock(seconds)
    private fun minutes(seconds: Int) = words.minutes(seconds)

    private fun date(d: Int): LocalDate = LocalDate.of(d / 10000, d / 100 % 100, d % 100)

    /** How long ago a day was, in days, and in months after the second one. */
    private fun since(day: LocalDate): String {
        val days = ChronoUnit.DAYS.between(day, now().toLocalDate()).toInt()
        val months = ChronoUnit.MONTHS.between(day, now().toLocalDate()).toInt()
        return if (months < 2) resources.getQuantityString(R.plurals.days_ago, days, days) else resources.getQuantityString(R.plurals.months_ago, months, months)
    }

    /**
     * A warning if a journey uses a timetable that has run out. All bus lines run out on the same day, so
     * it is shown until it has been read, and not on every route from then on.
     */
    private fun showExpiry(found: List<Journey>, list: LinearLayout) {
        val until = found.flatMap { it.rides }.map { net.line(it.pattern) }
            .firstOrNull { !it.approximate && it.validUntil != 0 && journeysDay > date(it.validUntil) }?.validUntil ?: return
        val ended = now().toLocalDate() > date(until)
        val known = "$until $ended"
        val memory = getPreferences(MODE_PRIVATE)
        if (memory.getString(EXPIRY_READ, "") == known) return
        val day = date(until).format(DAY)
        val text = if (ended) getString(R.string.expired, day, since(date(until))) else getString(R.string.expires, day)
        var notice: View? = null
        notice = ui.notice(text) {
            memory.edit().putString(EXPIRY_READ, known).apply()
            list.removeView(notice)
        }
        list.addView(notice, ui.inset(0).apply { bottomMargin = ui.dp(12) })
    }

    /** What there is to say about a journey besides its times. */
    private fun factsOf(j: Journey): List<String> {
        val facts = ArrayList<String>()
        val walks = j.legs.filterIsInstance<Walk>()
        facts += when (j.rides.size) {
            0 -> getString(R.string.walk_only)
            1 -> getString(R.string.no_change)
            else -> resources.getQuantityString(R.plurals.changes, j.rides.size - 1, j.rides.size - 1)
        }
        if (j.rides.isEmpty()) facts += words.distance(j.walkMetres)
        else walks.sumOf { words.gap(it.start, it.end) }.let { if (it > 0) facts += getString(R.string.walking, minutes(it * 60)) }
        j.rides.map { net.line(it.pattern) }.filter { it.approximate }.map { it.name }.distinct().takeIf { it.isNotEmpty() }
            ?.let { facts += getString(R.string.approximate, it.joinToString(", ")) }
        wish?.takeIf { it.arrive && !tooLate }?.let { facts += getString(R.string.early, minutes(words.gap(j.end, Stops.secondOf(journeysDay, it.time)) * 60)) }
        return facts
    }

    /** The parts of the bar of a journey, and the leg that each of them stands for. A walk of less than a minute has none. */
    private fun partsOf(j: Journey): Pair<List<Ui.Part>, List<Int>> {
        val colors = ui.colors(j.rides.map { net.line(it.pattern) })
        val parts = ArrayList<Ui.Part>()
        val legs = ArrayList<Int>()
        var ridden = 0
        j.legs.forEachIndexed { i, leg ->
            val long = words.gap(leg.start, leg.end)
            if (leg is Walk && long < 1) return@forEachIndexed
            parts += if (leg is Ride) Ui.Part(long, net.line(leg.pattern).name, colors[ridden++], board.asGood(j, i, journeysDay)) else Ui.Part(long, "$long", null)
            legs += i
        }
        return parts to legs
    }

    private fun journeyCard(j: Journey, marked: Boolean, facts: TextView): View = ui.card(marked) {
        chosen = routeOf(j)
        go(tripScreen(j))
        results?.fill?.invoke() // it is this one that is marked now
    }.apply {
        if (marked) stateDescription = getString(R.string.on_the_map)
        addView(ui.row().apply {
            addView(ui.text("${clock(j.start)} – ${clock(j.end)}", 17f, ui.ink, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(ui.text(words.between(j.start, j.end), 17f, ui.ink, bold = true))
        })
        addView(ui.Ribbon(partsOf(j).first), ui.spaced(8))
        addView(facts, ui.spaced(7))
    }

    /** What goes to the same stop after this ride. */
    private fun ifMissed(ride: Ride): String {
        val next = board.after(ride, journeysDay) ?: return getString(R.string.last_one)
        val about = if (next.line.approximate) "~" else ""
        val later = if (next.time / 86_400 > ride.start / 86_400) getString(R.string.next_day) else ""
        return getString(R.string.if_missed, next.line.name, about + clock(next.time) + later)
    }

    /**
     * A bus ride on the screen, the place of its leg in the journey, and the line of text for its live bus.
     * [stage] is what a screen reader said last.
     */
    private class LiveRow(val ride: Ride, val leg: Int, val view: TextView, var stage: Int = LOADING)

    private fun tripScreen(j: Journey): Screen = Screen(Head.TITLE, if (to?.mine == true) getString(R.string.to_me) else getString(R.string.to_place, to?.name ?: getString(R.string.destination)), 146, 0.43).apply {
        key = TRIP
        journey = j
        val day = journeysDay
        val colors = ui.colors(j.rides.map { net.line(it.pattern) })
        val (scene, tracks) = sceneOf(j)
        val (parts, legs) = partsOf(j)

        // When to leave, how long it takes, and what it is made of.
        val status = ui.text("", 22f, ui.ink, bold = true)
        val arrival = if (j.end / 86_400 > 0) getString(R.string.next_day) else ""
        list.addView(ui.row().apply {
            gravity = Gravity.TOP
            addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (j.rides.isNotEmpty()) addView(ui.text(words.between(j.start, j.end), 22f, ui.ink, bold = true), ui.after(12))
        }, ui.inset(2))
        list.addView(ui.text(ui.join(listOf("${clock(j.start)} – ${clock(j.end)}$arrival") + factsOf(j)), 13f, ui.muted), ui.inset(2))
        val bar = ui.Ribbon(parts)
        list.addView(bar, ui.inset(10))
        least = bar

        val a = from
        val b = to
        val outing = if (a == null || b == null || j.rides.isEmpty()) null else Outing(j, day, a, b)
        var tapped: () -> Unit = {}
        val alerts = ui.pill("", R.drawable.alerts, main = true) { tapped() }
        val later = ui.pill(getString(R.string.find_later), R.drawable.clock) {
            wish = null
            back()
            plan()
        }
        list.addView(ui.flow(8).apply {
            addView(later)
            addView(alerts)
        }, ui.inset(12).apply { bottomMargin = ui.dp(6) })

        // A tap on a step shows it on the map, and a second one shows the whole trip again.
        val steps = ArrayList<Pair<Int, Ui.Step>>()
        var picked = -1
        fun pick(leg: Int) {
            picked = if (picked == leg) -1 else leg
            for ((i, step) in steps) step.chosen = i == picked
            bar.chosen = legs.indexOf(picked)
            val track = if (picked < 0) -1 else tracks[picked]
            map.stress(track)
            if (sheet.at == Sheet.At.FULL) sheet.settle(Sheet.At.HALF)
            if (track < 0) frame() else look(scene.tracks[track].points, CLOSE_STEP)
        }
        ui.tapAt(bar) { x -> legs.getOrNull(bar.partAt(x))?.let(::pick) }

        val liveRows = ArrayList<LiveRow>()
        var ridden = 0
        fun step(leg: Int, start: String, end: String, color: Int?, fill: LinearLayout.() -> Unit) {
            val step = ui.Step(start, end, color) { pick(leg) }
            step.texts.fill()
            steps += leg to step
            list.addView(step)
        }
        j.legs.forEachIndexed { i, leg ->
            when (leg) {
                is Walk -> step(i, clock(leg.start), "", null) {
                    val change = ridden in 1 until j.rides.size
                    addView(ui.text(words.walkTitle(leg, change, to?.name ?: getString(R.string.destination)), 16f, ui.ink, bold = true))
                    addView(ui.text("${words.between(leg.start, leg.end)} · ${words.distance(leg.metres)}", 13f, ui.muted))
                }
                is Ride -> {
                    val line = net.line(leg.pattern)
                    if (ridden > 0 && j.legs[i - 1] is Ride) step(i, clock(j.legs[i - 1].end), "", null) {
                        addView(ui.text(getString(R.string.change_here, stopName(net.patternStops[leg.board])), 16f, ui.ink, bold = true))
                    }
                    val color = colors[ridden++]
                    val about = if (line.approximate) "~" else ""
                    val count = leg.alight - leg.board
                    val others = board.alternatives(leg)
                    step(i, about + clock(leg.start), about + clock(leg.end), color) {
                        addView(ui.text(stopName(net.patternStops[leg.board]), 16f, ui.ink, bold = true))
                        addView(ui.lineButton(line, color, getString(R.string.towards, Search.front(net.patternHeadsign[leg.pattern]))) { openTimetable(leg, day) })
                        if (line.mode == Mode.BUS) {
                            val row = ui.text("", 14f, ui.live, bold = true)
                            addView(row, ui.spaced(6))
                            liveRows += LiveRow(leg, i, row)
                        }
                        addView(ui.text("${resources.getQuantityString(R.plurals.stops, count, count)} · ${words.between(leg.start, leg.end)}", 13f, ui.muted), ui.spaced(6))
                        addView(ui.text(ifMissed(leg), 13f, ui.muted))
                        if (others.isNotEmpty()) addView(ui.text(getString(R.string.also, others.take(8).joinToString(", ")), 13f, ui.muted))
                        addView(ui.text(getString(R.string.get_off_at, stopName(net.patternStops[leg.alight])), 16f, ui.ink, bold = true), ui.spaced(10))
                    }
                }
            }
        }
        if (j.rides.any { net.line(it.pattern).mode != Mode.BUS }) list.addView(ui.text(getString(R.string.no_live_rail), 13f, ui.muted), ui.inset(12))
        map(scene, scene.points)

        val liveLines = liveRows.map { net.line(it.ride.pattern).name }.distinct()
        fun second() = Duration.between(day.atStartOfDay(), now()).seconds.toInt()
        fun soon() = j.start - second() < LIVE_AHEAD
        val anyTime = wish == null
        update = {
            val second = second()
            val wait = j.start - second
            status.text = when {
                j.rides.isEmpty() -> words.between(j.start, j.end) // a walk can begin at any time
                second >= j.end -> getString(R.string.over, clock(j.end))
                wait > SOON -> getString(R.string.leave_at, day.atStartOfDay().plusSeconds(j.start.toLong()).format(WHEN))
                wait > -60 -> words.leaveIn(wait)
                else -> getString(R.string.started, minutes(-wait / 60 * 60))
            }
            later.visibility = if (j.rides.isEmpty() || wait > -60) View.GONE else View.VISIBLE

            val following = outing?.same(FollowService.active) == true
            val soonEnough = wait < LIVE_AHEAD
            val reminded = outing != null && Reminder.isSet(this@MainActivity, outing)
            alerts.visibility = if (outing == null || second > j.end) View.GONE else View.VISIBLE
            if (outing != null) {
                alerts.text = when {
                    following -> getString(R.string.follow_stop)
                    soonEnough -> getString(R.string.follow_start)
                    reminded -> getString(R.string.remind_cancel, clock(j.start - Reminder.AHEAD))
                    else -> getString(R.string.remind)
                }
                ui.paint(alerts, R.drawable.alerts, main = !following && !reminded)
                tapped = {
                    if (following) FollowService.stop(this@MainActivity) else if (soonEnough) ask(outing, FOLLOW)
                    else if (reminded) Reminder.cancel(this@MainActivity) else ask(outing, REMIND)
                    main.postDelayed({ if (open) update() }, 300)
                }
            }

            val mines = HashSet<Bus>()
            for (row in liveRows) {
                val line = net.line(row.ride.pattern).name
                val buses = LiveBuses.of(line)
                val failed = LiveBuses.failed(line)
                row.view.visibility = if (second > row.ride.end) View.GONE else View.VISIBLE
                var stage = LOADING
                val text = if (!soon()) getString(R.string.live_later)
                else if (buses == null) getString(if (failed) R.string.live_failed else R.string.live_loading)
                else {
                    val found = stops.catch(row.ride, buses, day, now(), ready(j, row.leg, second, anyTime))
                    val mine = found.mine
                    if (mine != null && second <= row.ride.end) mines += mine.bus
                    stage = if (mine == null) NONE else Live.stage(mine.seconds)
                    val missed = found.missed.takeIf { anyTime && row === liveRows[0] && row.leg <= 1 }
                    if (mine == null && failed) getString(R.string.live_failed) else words.approach(line, mine, missed, now())
                }
                ui.update(row.view, text, matters = stage != row.stage && stage != LOADING)
                row.stage = stage
            }
            showBuses(this, liveRows.flatMap { row ->
                val line = net.line(row.ride.pattern).name
                (if (soon()) LiveBuses.of(line) else null).orEmpty().filter { it.age(now()) <= Live.USABLE && Live.sameDirection(it.route, net.patternCode[row.ride.pattern]) }
                    .map { Triple(it, line, net.patternHeadsign[row.ride.pattern]) }
            }.distinctBy { it.first }.map { (b, line, towards) -> Shown(b, line, towards, faded = mines.isNotEmpty() && b !in mines) })
            if (soon()) askLive(this, liveLines)
        }
    }

    /** The timetable of the line that someone rides, where they get on and on that [day]. */
    private fun openTimetable(ride: Ride, day: LocalDate) {
        val line = net.patternLine[ride.pattern]
        val directions = board.directions(line)
        val way = directions.indexOfFirst { ride.pattern in it.patterns }
        val stops = net.stopsOf(directions[way].main).dropLast(1)
        val stop = net.patternStops[ride.board]
        // Some buses take another way than most of their line. Then it is the nearest stop.
        val at = stops.indexOf(stop).takeIf { it >= 0 } ?: stops.indices.minBy { net.stopPoint[stops[it]].metresTo(net.stopPoint[stop]) }
        go(timetableScreen(line, way, at, Integer.numberOfTrailingZeros(Router.dayBit(day))))
    }

    private fun stopName(stop: Int) = net.stopName[stop]

    /**
     * Seconds until the traveller can be at the stop where a leg begins. Someone who has not left yet and
     * is free to go at [anyTime] could leave at once; otherwise the plan counts.
     */
    private fun ready(j: Journey, leg: Int, second: Int, anyTime: Boolean): Int {
        val before = j.legs.getOrNull(leg - 1)
        val planned = (before?.end ?: j.start) - second
        return when {
            !anyTime || leg > 1 || before is Ride -> planned
            before == null -> 0
            else -> minOf(planned, before.end - before.start)
        }.coerceAtLeast(0)
    }

    /** The start as a ring, unless it is the blue dot of the phone itself, and the destination as a pin. */
    private fun endsScene(key: Any? = null, tracks: List<MapView.Track> = emptyList()) = MapView.Scene(
        key, tracks, listOfNotNull(from).filter { !it.mine }.map { MapView.Marker(it.point, ui.pin) }, to?.takeIf { !it.mine }?.point,
    )

    /** A journey on the map, and for each of its legs the number of its track, or -1. */
    private fun sceneOf(j: Journey): Pair<MapView.Scene, List<Int>> {
        val tracks = ArrayList<MapView.Track>()
        val numbers = ArrayList<Int>()
        val colors = ui.colors(j.rides.map { net.line(it.pattern) })
        var ridden = 0
        fun at(stop: Int?, other: Place?) = stop?.let { net.stopPoint[it] } ?: other?.point
        for (leg in j.legs) {
            val track = when (leg) {
                is Walk -> leg.path.ifEmpty { listOfNotNull(at(leg.from, from), at(leg.to, to)) }.takeIf { it.size > 1 }
                    ?.let { MapView.Track(it, if (map.dark) ui.walkLineDark else ui.walkLine, dashed = true) }
                is Ride -> MapView.Track(net.path(leg.board, leg.alight), colors[ridden++])
            }
            numbers += if (track == null) -1 else tracks.size
            if (track != null) tracks += track
        }
        return endsScene(listOf(routeOf(j), from?.point, to?.point), tracks) to numbers
    }

    // ------------------------------------------------------------ stops

    /** What comes to the stops on the screen. It keeps the times of one screen up to date. */
    private inner class Arrivals(private var day: LocalDate) {
        private inner class Row(var service: Service, val view: Ui.Arrival)
        private val rows = ArrayList<Row>()

        /** Puts newer departures into the same lines. Returns false if there are other lines now, which need another layout. */
        fun renew(day: LocalDate, services: List<Service>): Boolean {
            fun keys(s: List<Service>) = s.map { Triple(it.stop, it.line, it.direction) }
            if (rows.isEmpty() || keys(rows.map { it.service }) != keys(services)) return false
            this.day = day
            rows.forEachIndexed { i, r -> r.service = services[i] }
            return true
        }

        /** Adds a line, which opens itself when it is tapped. */
        fun add(service: Service, list: LinearLayout) {
            val row = Row(service, ui.arrival(net.lines[service.line], Search.front(service.towards)) {
                val way = board.directions(service.line).indexOfFirst { d -> service.positions.keys.any { it in d.patterns } }
                go(lineScreen(service.line, way.coerceAtLeast(0)))
            })
            rows += row
            list.addView(row.view.view)
        }

        private fun buses(s: Service) = net.lines[s.line].takeIf { it.mode == Mode.BUS }?.let { LiveBuses.of(it.name) }

        fun next(s: Service) = stops.next(s, buses(s), day, now())

        /** Writes the times, and asks for the live buses that these lines need. */
        fun Screen.write() {
            val second = Stops.secondOf(day, now())
            for (r in rows) {
                val next = next(r.service)
                val first = next.firstOrNull()
                val about = if (net.lines[r.service.line].approximate) "~" else ""
                fun clockOf(n: Next) = about + clock((second + n.seconds) % 86_400)
                r.view.view.visibility = if (first == null) View.GONE else View.VISIBLE
                if (first == null) continue
                val later = next.drop(1).take(if (resources.configuration.fontScale > 1.2f) 1 else 2).joinToString(", ") { if (it.bus == null) clockOf(it) else minutes(it.seconds) }
                ui.show(r.view.times, if (first.bus == null) clockOf(first) else if (first.seconds < 60) getString(R.string.now_short) else minutes(first.seconds),
                    live = first.bus != null, if (later == "") "" else getString(R.string.then_times, later))
            }
            askLive(this, rows.map { net.lines[it.service.line] }.filter { it.mode == Mode.BUS }.map { it.name })
        }
    }

    /** A stop with its next lines. */
    private fun addStop(near: Stops.Near, arrivals: Arrivals, list: LinearLayout) {
        fun open() = go(stopScreen(near.stop))
        list.addView(ui.stopHead(stopName(near.stop), whereIs(near.stop, near.metres), ::open), ui.spaced(4))
        near.services.take(CARD_LINES).forEach { arrivals.add(it, list) }
        if (near.services.size > CARD_LINES) list.addView(ui.word(getString(R.string.more_lines, near.services.size), ::open).apply { gravity = Gravity.CENTER_VERTICAL })
    }

    /** Which way the buses of a stop go, and how far it is to walk there if that is known. */
    private fun whereIs(stop: Int, metres: Int) =
        listOf(words.signOf(stop), if (metres < 0) "" else getString(R.string.walk_away, minutes((metres / Router.WALK_SPEED).toInt()))).filter { it != "" }.let(ui::join)

    /** The signs of stops on the map. A tap opens them, except the one that is open already. */
    private fun signs(ids: List<Int>, big: Int = -1) = ids.map { s ->
        MapView.Marker(net.stopPoint[s], colorOf(s), icon = signOf(net.stopMode[s]), name = stopName(s), big = s == big,
            onTap = if (s == big) null else { { go(stopScreen(s)) } })
    }

    /** A metro station has the colour of its line. */
    private fun colorOf(stop: Int): Int {
        val mode = net.stopMode[stop]
        val metro = if (mode != Mode.METRO) null else
            (net.callsFrom[stop] until net.callsFrom[stop + 1]).map { net.line(net.callPattern[it]) }.firstOrNull { it.mode == Mode.METRO }
        return metro?.let(ui::color) ?: ui.color(mode)
    }

    /** Puts every stop that something calls at on the map, behind what the screens show there. */
    private fun showStops() {
        val icons = Mode.entries.associateWith(::signOf)
        worker.execute {
            val all = (0 until net.stopCount).filter { net.callsFrom[it + 1] > net.callsFrom[it] }.map { s ->
                MapView.Marker(net.stopPoint[s], colorOf(s), icon = icons[net.stopMode[s]]) { go(stopScreen(s)) }
            }
            val sorted = MapView.sorted(all)
            main.post { if (!isDestroyed) map.background(sorted) }
        }
    }

    private val signs = HashMap<Mode, Drawable>()
    private fun signOf(mode: Mode) = signs.getOrPut(mode) { ui.markerIcon(mode, Color.WHITE) }

    /** Stops that share a name, such as those on both sides of a road. */
    private fun stopsScreen(ids: List<Int>): Screen = Screen(Head.TITLE, stopName(ids[0]), 146, 0.5).apply {
        key = STOPS + " " + ids.joinToString(" ")
        map(MapView.Scene(markers = signs(ids)), ids.map { net.stopPoint[it] }, CLOSE_STOP)
        var arrivals: Arrivals? = null
        refresh = {
            val time = now()
            val day = time.toLocalDate()
            val found = ids.map { Stops.Near(it, -1, stops.services(it, day, time.toLocalTime().toSecondOfDay())) }
                .filter { it.services.isNotEmpty() }.sortedByDescending { it.services.size }
            if (arrivals?.renew(day, found.flatMap { it.services.take(CARD_LINES) }) != true) {
                list.removeAllViews()
                if (found.isEmpty()) list.addView(ui.text(getString(R.string.stop_none), 15f, ui.ink), ui.inset(8))
                arrivals = Arrivals(day).apply {
                    found.forEachIndexed { i, stop ->
                        if (i > 0) list.addView(ui.divider())
                        addStop(stop, this, list)
                    }
                }
            }
        }
        update = { arrivals?.run { write() } }
    }

    /** Everything that leaves a stop in the next hour. */
    private fun stopScreen(stop: Int): Screen = Screen(Head.TITLE, stopName(stop), 146, 0.5).apply {
        key = "$STOP $stop"
        list.addView(ui.heading(stopName(stop)), ui.inset(2))
        val where = whereIs(stop, nearby.firstOrNull { it.stop == stop }?.metres ?: -1)
        if (where != "") list.addView(ui.text(where, 13f, ui.muted), ui.inset(0))
        val place = Place(stopName(stop), net.stopPoint[stop])
        val pills = ui.flow(8).apply {
            addView(ui.pill(getString(R.string.go_here), main = true) { set(End.TO, place) })
            addView(ui.pill(getString(R.string.start_here)) { set(End.FROM, place) })
        }
        list.addView(pills, ui.inset(10))
        least = pills
        val rows = ui.column()
        list.addView(rows, ui.spaced(8))
        list.addView(ui.text(getString(R.string.stop_note), 13f, ui.muted), ui.inset(12))
        // The stops around it stay on the map if they are there already.
        val around = nearby.map { it.stop }
        map(MapView.Scene(markers = signs(if (stop in around) around else listOf(stop), big = stop)), listOf(net.stopPoint[stop]), CLOSE_STOP)

        var arrivals: Arrivals? = null
        var services = emptyList<Service>()
        refresh = {
            val time = now()
            services = stops.services(stop, time.toLocalDate(), time.toLocalTime().toSecondOfDay())
            if (arrivals?.renew(time.toLocalDate(), services) != true) {
                rows.removeAllViews()
                if (services.isEmpty()) rows.addView(ui.text(getString(R.string.stop_none), 15f, ui.ink), ui.inset(4))
                arrivals = Arrivals(time.toLocalDate()).apply { for (s in services) add(s, rows) }
            }
        }
        update = {
            arrivals?.run { write() }
            showBuses(this, services.flatMap { s ->
                arrivals?.next(s).orEmpty().mapNotNull { it.bus }.map { Shown(it, net.lines[s.line].name, s.towards) }
            }.distinctBy { it.bus })
        }
    }

    // ------------------------------------------------------------ lines

    private fun lineScreen(index: Int, way: Int): Screen = Screen(Head.TITLE, getString(R.string.line_title, net.lines[index].name, net.lines[index].title), 124, 0.5).apply {
        key = "$LINE $index $way"
        val line = net.lines[index]
        val directions = board.directions(index)
        val direction = directions[way]
        val stops = net.stopsOf(direction.main)
        val color = ui.color(line)

        list.addView(ui.row().apply {
            minimumHeight = ui.dp(32)
            addView(ui.chip(line))
            addView(ui.heading(getString(R.string.towards, direction.towards)), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = ui.dp(10) })
        }, ui.inset(2))
        val live = if (line.mode == Mode.BUS) LiveLine(this, line, direction) else null
        val status = live?.status ?: ui.text(getString(R.string.no_live_line), 14f, ui.muted)
        list.addView(status, ui.inset(4))
        least = status
        list.addView(ui.flow(8).apply {
            if (directions.size > 1) addView(ui.pill(getString(R.string.other_way), R.drawable.swap) { otherWay(directions, way) { swap(lineScreen(index, it)) } })
            addView(ui.pill(getString(R.string.timetables), R.drawable.clock) { go(timetableScreen(index, way)) })
        }, ui.inset(10).apply { bottomMargin = ui.dp(8) })
        if (line.approximate) list.addView(ui.notice(getString(R.string.line_approximate)), ui.inset(4))

        val details = stops.mapIndexed { i, s ->
            val row = ui.stopRow(net.stopName[s], color, first = i == 0, last = i == stops.size - 1) {
                if (sheet.at == Sheet.At.FULL) sheet.settle(Sheet.At.HALF)
                look(listOf(net.stopPoint[s]), CLOSE_STOP)
            }
            list.addView(row.view)
            row.detail
        }
        val points = stops.map { net.stopPoint[it] }
        val track = MapView.Track(net.path(net.stopsFrom[direction.main], net.stopsFrom[direction.main + 1] - 1), color)
        map(MapView.Scene(key, listOf(track), points.map { MapView.Marker(it, color, small = true) }), points + track.points)

        var asOf: LocalDateTime? = null
        var times = emptyList<String>()
        fun renewTimes() {
            val minute = now().truncatedTo(ChronoUnit.MINUTES)
            if (minute == asOf) return
            asOf = minute
            times = stops.map { s ->
                board.next(direction.patterns, s, minute.toLocalDate(), minute.toLocalTime().toSecondOfDay(), 3)
                    .joinToString("   ") { clock(it) }.ifEmpty { getString(R.string.last_stop) }
            }
        }
        update = {
            renewTimes()
            val fresh = live?.show().orEmpty()
            val at = fresh.groupBy { Live.stopIndex(net, direction.main, it) }
            details.forEachIndexed { i, view ->
                val (here, near) = at[i].orEmpty().partition { it.age(now()) <= Live.CURRENT }
                view.text = listOfNotNull(
                    if (here.isEmpty()) null else resources.getQuantityString(R.plurals.bus_here, here.size, here.size),
                    if (near.isEmpty()) null else resources.getQuantityString(R.plurals.bus_near, near.size, near.size, ago(near.minBy { it.age(now()) })),
                    times[i],
                ).joinToString("\n")
                view.setTextColor(if (here.isEmpty()) ui.muted else ui.live)
            }
        }
    }

    /** Turns a line around. The few that go more than two ways ask which one. */
    private fun otherWay(directions: List<Board.Direction>, way: Int, then: (Int) -> Unit) {
        if (directions.size == 2) return then(1 - way)
        val names = directions.map { getString(R.string.towards, it.towards) }.toTypedArray()
        AlertDialog.Builder(this).setTitle(R.string.other_way).setSingleChoiceItems(names, way) { d, i -> d.dismiss(); then(i) }.show()
    }

    // ------------------------------------------------------------ timetables

    /** All departures of a week from one stop, [at] places along the line. [chosen] is a weekday, Monday = 0. */
    private fun timetableScreen(index: Int, way: Int, at: Int = 0, chosen: Int = now().dayOfWeek.value - 1): Screen =
        Screen(Head.TITLE, getString(R.string.timetable_of, net.lines[index].name), 124, 0.5, Sheet.At.FULL).apply {
            key = "$TIMETABLE $index $way $at $chosen"
            fun change(way: Int, at: Int, chosen: Int) = swap(timetableScreen(index, way, at, chosen))

            val line = net.lines[index]
            val directions = board.directions(index)
            val direction = directions[way]
            val stops = net.stopsOf(direction.main)
            val groups = board.week(direction.patterns, stops[at])
            val group = groups.first { chosen in it.first..it.last }
            val time = now()

            list.addView(ui.row().apply {
                minimumHeight = ui.dp(32)
                addView(ui.chip(line))
                addView(ui.heading(getString(R.string.towards, direction.towards)), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = ui.dp(10) })
            }, ui.inset(2))
            if (line.mode == Mode.BUS) {
                val live = LiveLine(this, line, direction)
                list.addView(live.status, ui.inset(4))
                update = { live.show() }
            }
            if (directions.size > 1) list.addView(ui.row().apply {
                addView(ui.pill(getString(R.string.other_way), R.drawable.swap) { otherWay(directions, way) { change(it, 0, chosen) } })
            }, ui.inset(10))
            list.addView(ui.field(getString(R.string.from_stop), net.stopName[stops[at]]) {
                val names = stops.dropLast(1).map { net.stopName[it] }.toTypedArray()
                AlertDialog.Builder(this@MainActivity).setTitle(R.string.from_stop)
                    .setSingleChoiceItems(names, at) { d, i -> d.dismiss(); change(way, i, chosen) }.show()
            }, ui.inset(10))
            list.addView(ui.flow(6).apply {
                for (g in groups) addView(ui.choice(days(g), g === group) { change(way, at, g.first) })
            }, ui.inset(10))
            if (line.approximate) list.addView(ui.notice(getString(R.string.line_approximate)), ui.inset(10))

            if (group.times.isEmpty()) list.addView(ui.text(getString(R.string.no_service), 15f, ui.ink), ui.inset(14))
            val today = time.dayOfWeek.value - 1 in group.first..group.last
            group.times.groupBy { it / 3600 }.forEach { (hour, times) ->
                val color = if (today && hour == time.hour) ui.accent else ui.ink
                list.addView(LinearLayout(this@MainActivity).apply {
                    val label = if (hour < 24) "%02d".format(hour) else getString(R.string.after_midnight, hour - 24)
                    addView(ui.text(label, 16f, color, bold = true), LinearLayout.LayoutParams(ui.dp(60), WRAP_CONTENT))
                    addView(ui.text(times.joinToString("   ") { "%02d".format(it / 60 % 60) }, 16f, color), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                }, ui.inset(12))
            }
            if (group.times.isNotEmpty()) list.addView(ui.text(getString(R.string.timetable_note), 13f, ui.muted), ui.inset(16))

            // The line stays on the map, and the stop stands out.
            val color = ui.color(line)
            val track = MapView.Track(net.path(net.stopsFrom[direction.main], net.stopsFrom[direction.main + 1] - 1), color)
            map(MapView.Scene("$LINE $index $way", listOf(track), listOf(MapView.Marker(net.stopPoint[stops[at]], color))), track.points)
        }

    private fun days(g: Board.DayGroup): String {
        fun name(d: Int, style: TextStyle) = DayOfWeek.of(d + 1).getDisplayName(style, java.util.Locale.UK)
        return when {
            g.first == 0 && g.last == 6 -> getString(R.string.every_day)
            g.first == 0 && g.last == 4 -> getString(R.string.weekdays)
            g.first == g.last -> name(g.first, TextStyle.FULL)
            else -> getString(R.string.days, name(g.first, TextStyle.SHORT), name(g.last, TextStyle.SHORT))
        }
    }

    // ------------------------------------------------------------ settings

    private fun settingsScreen(): Screen = Screen(Head.TITLE, getString(R.string.settings), 200, 0.5).apply {
        key = SETTINGS
        fun heading(text: Int, top: Int) = list.addView(ui.heading(getString(text)), ui.inset(top))
        fun body(text: String) = list.addView(ui.text(text, 14f, ui.muted), ui.inset(4))
        if (nearby.isNotEmpty()) map(MapView.Scene(markers = signs(nearby.map { it.stop })))
        var running: TextView? = null // about a search that is going on

        fill = {
            list.removeAllViews()
            heading(R.string.map_theme, 4)
            val theme = mapTheme()
            list.addView(ui.flow(8).apply {
                for (t in MapTheme.entries) addView(ui.choice(getString(t.label), t == theme) { setMapTheme(t) })
            }, ui.inset(8))

            heading(R.string.offline_map, 24)
            body(getString(R.string.offline_about, OfflineMap.DOWNLOAD_MB))
            if (offline.installed) {
                val date = offline.date()
                val state = if (date == null) getString(R.string.offline_broken) else getString(R.string.offline_ready, offline.sizeMb, date.format(DAY))
                list.addView(ui.text(state, 14f, ui.ink), ui.inset(8))
            }
            if (offline.failed) list.addView(ui.notice(getString(R.string.download_failed)), ui.inset(8))
            val progress = offline.progress
            if (progress != null) {
                list.addView(ui.text(getString(R.string.downloading, progress), 15f, ui.accent, bold = true), ui.inset(8))
                body(getString(R.string.downloading_hint))
            } else {
                list.addView(ui.flow(8).apply {
                    addView(ui.pill(getString(if (offline.installed) R.string.update_map else R.string.download)) { offline.download() })
                    if (offline.installed) addView(ui.pill(getString(R.string.delete)) { offline.delete() })
                }, ui.inset(10))
            }

            val tried = Tried.read(getPreferences(MODE_PRIVATE).getString(TRIED, "").orEmpty())
            heading(R.string.place_title, 24)
            running = seek?.let { ui.text(runningText(it), 14f, ui.ink).also { v -> list.addView(v, ui.inset(4)) } }
            if (mayLocate() && noWifi()) {
                body(getString(R.string.wifi_about))
                list.addView(ui.flow(8).apply { addView(ui.pill(getString(R.string.wifi_allow), action = ::askForWifi)) }, ui.inset(10))
            }
            if (seek == null && timed?.exactAfter == 0L) body(getString(R.string.place_known))
            body(getString(if (tried.isEmpty()) R.string.place_untried else R.string.place_tried))
            for (t in tried) body(triedText(t))

            heading(R.string.timetable_title, 24)
            val built = date(net.built).format(DAY)
            val until = date(net.lines.first { it.mode == Mode.BUS }.validUntil)
            body(if (now().toLocalDate() > until) getString(R.string.timetable_ended, built, until.format(DAY), since(until))
                else getString(R.string.timetable_built, built, until.format(DAY)))
            heading(R.string.about_title, 24)
            body(getString(R.string.about))
            body(getString(R.string.version, packageManager.getPackageInfo(packageName, 0).versionName))
        }
        update = {
            val s = seek
            val line = running
            if ((s == null) != (line == null)) fill() else if (s != null) line?.text = runningText(s)
        }
        fill()
    }

    private fun seconds(ms: Long?) = ms?.let { getString(R.string.seconds, it / 1000.0) } ?: getString(R.string.not_found)

    private fun runningText(s: Seek) = getString(R.string.place_running, ((SystemClock.elapsedRealtime() - s.began) / 1000).toInt())

    /** How long one search for the phone took, and what found it. */
    private fun triedText(t: Tried): String {
        val source = when (t.source) {
            LocationManager.GPS_PROVIDER -> R.string.by_satellites
            LocationManager.NETWORK_PROVIDER -> R.string.by_network
            LocationManager.FUSED_PROVIDER -> R.string.by_fused
            else -> null
        }
        return listOfNotNull(
            getString(R.string.place_times, java.time.Instant.ofEpochMilli(t.began).atZone(ISTANBUL).format(WHEN), seconds(t.first), seconds(t.exact)),
            source?.let(::getString),
            if (t.wifi) null else getString(R.string.without_wifi),
        ).joinToString(", ")
    }

    private fun mapTheme() = MapTheme.entries[getPreferences(MODE_PRIVATE).getInt(MAP_THEME, 0)]

    private fun darkMap() = when (mapTheme()) {
        MapTheme.SYSTEM -> resources.configuration.isNightModeActive
        MapTheme.LIGHT -> false
        MapTheme.DARK -> true
    }

    private fun setMapTheme(theme: MapTheme) {
        getPreferences(MODE_PRIVATE).edit().putInt(MAP_THEME, theme.ordinal).apply()
        map.dark = darkMap()
        showBars() // the clock may need the other colour now
        current?.fill?.invoke()
    }

    /** Asks once, on the first start, whether to download the map. */
    private fun offerMap() {
        val memory = getPreferences(MODE_PRIVATE)
        if (memory.getBoolean(MAP_OFFERED, false) || offline.installed || offline.progress != null) return
        AlertDialog.Builder(this).setTitle(R.string.offline_ask)
            .setMessage(getString(R.string.offline_about, OfflineMap.DOWNLOAD_MB) + "\n\n" + getString(R.string.offline_later))
            .setPositiveButton(R.string.download) { _, _ -> offline.download() } // the first screen says how it is doing
            .setNegativeButton(R.string.not_now, null)
            .setOnDismissListener { memory.edit().putBoolean(MAP_OFFERED, true).apply() }
            .show()
    }

    // ------------------------------------------------------------ live buses

    private fun ago(b: Bus) = words.ago(b, now())

    private val busIcon by lazy { ui.markerIcon(Mode.BUS, ui.onLive) }

    /** A live bus on the map. A [faded] one is not the one to take. */
    private class Shown(val bus: Bus, val line: String, val towards: String, val faded: Boolean = false)

    private fun showBuses(screen: Screen, buses: List<Shown>) {
        screen.buses = buses
        if (screen.open) putBuses(buses)
    }

    /** Puts live buses on the map, and into words for screen readers, which cannot reach what is drawn there. */
    private fun putBuses(buses: List<Shown>) {
        map.vehicles(buses.map { b ->
            MapView.Marker(b.bus.point, ui.live, b.line, icon = busIcon, ink = ui.onLive, faded = b.faded, id = b.bus.door) {
                ui.toast(getString(R.string.bus_info, b.line, Search.front(b.towards), ago(b.bus)))
            }
        })
        if (buses.isEmpty()) {
            map.contentDescription = getString(R.string.map)
            return
        }
        val named = buses.sortedBy { it.faded }.take(5).map { b ->
            val stop = net.stopWithCode(b.bus.nearStop)
            if (stop == null) getString(R.string.map_bus_somewhere, b.line, ago(b.bus)) else getString(R.string.map_bus, b.line, stopName(stop), ago(b.bus))
        }
        val more = if (buses.size > named.size) listOf(getString(R.string.map_more, buses.size - named.size)) else emptyList()
        map.contentDescription = getString(R.string.map_buses, (named + more).joinToString("; "))
    }

    /** The live buses of a line that go in one [direction], on the map of a [screen] and in words. */
    private inner class LiveLine(private val screen: Screen, private val line: Line, private val direction: Board.Direction) {
        val status = ui.text(getString(R.string.live_loading), 14f, ui.live, bold = true)
        private var said = LOADING

        init {
            screen.buses = shown(fresh()) // those that are known already are there when the screen opens
        }

        private fun fresh() = LiveBuses.of(line.name).orEmpty().filter { it.age(now()) <= Live.USABLE && Live.sameDirection(it.route, net.patternCode[direction.main]) }
        private fun shown(buses: List<Bus>) = buses.map { Shown(it, line.name, direction.towards) }

        /** Brings both up to date, and asks for news if it is time to. Returns the buses. */
        fun show(): List<Bus> {
            val fresh = fresh()
            val failed = LiveBuses.failed(line.name)
            val waiting = LiveBuses.of(line.name) == null
            val text = when {
                failed -> getString(R.string.live_failed)
                waiting -> getString(R.string.live_loading)
                fresh.isEmpty() -> getString(R.string.no_buses)
                else -> resources.getQuantityString(R.plurals.buses, fresh.size, fresh.size, ago(fresh.minBy { it.age(now()) }))
            }
            val say = if (waiting && !failed) LOADING else if (failed || fresh.isEmpty()) NONE else 0
            ui.update(status, text, matters = say != said)
            said = say
            showBuses(screen, shown(fresh))
            askLive(screen, listOf(line.name))
            return fresh
        }
    }

    /** Asks for live buses if it is time to, and brings a screen up to date with each answer, unless another one is open by then. */
    private fun askLive(screen: Screen, lines: List<String>) = LiveBuses.ask(lines) { if (!isDestroyed && screen.open) screen.update() }

    private companion object {
        const val MAP_OFFERED = "map offered"
        const val MAP_THEME = "map theme"
        const val TRIPS = "trips"
        const val EXPIRY_READ = "expiry read"
        const val LAST_PLACE = "last place"
        const val TRIED = "searches for the phone"
        const val WIFI_READ = "wifi read"

        // What a live line shows when it is not about a bus. See Live.stage for the other numbers.
        const val LOADING = -2
        const val NONE = -1

        // The kinds of screens. For those that show one of many things, numbers follow.
        const val HOME = "home"
        const val RESULTS = "results"
        const val TRIP = "trip"
        const val STOP = "stop"
        const val STOPS = "stops"
        const val LINE = "line"
        const val TIMETABLE = "timetable"
        const val SETTINGS = "settings"

        // What outlives the screen.
        const val KEYS = "keys"
        const val BUILT = "built"
        const val AT = "at"
        const val FROM = "from"
        const val TO = "to"
        const val WISH = "wish"
        const val ARRIVE = "arrive"
        const val PLANNED_FOR = "planned for"
        const val OPEN = "open"
        // What a permission was asked for.
        const val FOLLOW = 2
        const val REMIND = 3
        const val WIFI = 4

        /** Room between the box and what must not be covered, and between the box and the panel. */
        const val FREE = 14

        // How far the map comes close to one place, in its levels.
        const val CLOSE_TRIP = 16.85
        const val CLOSE_HOME = 16.8
        const val CLOSE_STOP = 17.4
        const val CLOSE_STEP = 16.7
        val HOUR: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
        val SHORT_DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM", java.util.Locale.UK)
        val WHEN: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", java.util.Locale.UK)
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.UK)
    }
}
