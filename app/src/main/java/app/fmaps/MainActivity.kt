package app.fmaps

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import app.fmaps.core.Board
import app.fmaps.core.Bus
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
import app.fmaps.core.Service
import app.fmaps.core.Spot
import app.fmaps.core.Stops
import app.fmaps.core.Trip
import app.fmaps.core.Trips
import app.fmaps.core.Walk
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors

private const val REFRESH_MS = 60_000L
private const val UPDATE_MS = 15_000L
private const val RELOCATE_MS = 120_000L

/** The first screen shows this many stops within ten minutes on foot, with this many lines each. */
private const val NEAR_METRES = 690.0
private const val NEAR_STOPS = 5
private const val CARD_LINES = 3

/** Seconds before a journey begins from which on its live buses are of use. */
private const val LIVE_AHEAD = 1800

class MainActivity : Activity() {
    private enum class End { FROM, TO }
    private enum class MapTheme(val label: Int) { SYSTEM(R.string.theme_system), LIGHT(R.string.theme_light), DARK(R.string.theme_dark) }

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

    /** Where the phone was last found. */
    private var here: Point? = null
        set(v) { field = v; map.me = v }

    private lateinit var root: LinearLayout
    private lateinit var map: MapView
    private val offline by lazy { OfflineMap.get(this) }
    private lateinit var panel: FrameLayout
    private lateinit var tabs: List<TextView>

    /** The open screens; each entry draws itself into the panel. */
    private val screens = ArrayList<() -> Unit>()
    private var backCallback: OnBackInvokedCallback? = null

    private var from: Place? = null
    private var to: Place? = null
    private var leaveAt: LocalDateTime? = null
    private var journeys: List<Journey>? = null

    /** The time for which [journeys] were found. Their seconds count from the midnight before it. */
    private var plannedFor: LocalDateTime = LocalDateTime.now(ISTANBUL)
    private val journeysDay get() = plannedFor.toLocalDate()

    /** Shows [journeys] again after they changed. Null while another screen is open. */
    private var showResults: (() -> Unit)? = null

    /** The route that was opened last: its card is marked, and it stays on the map. */
    private var chosen: Any? = null

    /** The journey whose steps are on the screen. */
    private var open: Journey? = null
    private var planning = 0
    private var lineQuery = ""

    private var settingsOpen = false
    private var tab = 0

    /** What an earlier run of the app left behind, until the timetable is loaded. */
    private var pending: Bundle? = null

    /** Counts searches, so that the answer to an older one is dropped. */
    @Volatile private var typing = 0

    /** Asks for new data, now and once a minute while the current screen is open. */
    private var refresh: (() -> Unit)? = null
    private var refreshed = -REFRESH_MS

    /** Brings the times and distances on the screen up to date, which needs no new data. */
    private var update: (() -> Unit)? = null
    private var visible = false
    private val ticker = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (!visible || refresh == null && update == null) return
            if (SystemClock.elapsedRealtime() - refreshed >= REFRESH_MS) {
                refreshed = SystemClock.elapsedRealtime()
                refresh?.invoke()
            }
            update?.invoke()
            main.postDelayed(this, UPDATE_MS)
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        pending = state?.getBundle(TRIP)
        map = MapView(this).apply { dark = darkMap() }
        panel = FrameLayout(this).apply { setBackgroundColor(ui.surface) }
        tabs = listOf(R.string.tab_route, R.string.tab_lines, R.string.tab_settings).mapIndexed { i, name -> ui.tab(getString(name)) { openTab(i) } }
        val bar = LinearLayout(this).apply {
            setBackgroundColor(ui.raised)
            tabs.forEach { addView(it, LinearLayout.LayoutParams(0, ui.dp(52), 1f)) }
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.raised)
            addView(map, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(panel, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.25f))
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom
            val typing = keyboard > bars.bottom
            // While typing, the list needs the room more than the map and the tabs do.
            map.visibility = if (typing) View.GONE else View.VISIBLE
            bar.visibility = map.visibility
            // The clock is on the map, or on the app's own background where the map is hidden or begins below it.
            val dark = if (typing || bars.top == 0) resources.configuration.isNightModeActive else map.dark
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else LIGHT_STATUS, LIGHT_STATUS)
            root.setPadding(bars.left, if (typing) bars.top else 0, bars.right, maxOf(bars.bottom, keyboard))
            insets
        }
        setContentView(root)
        offline.onChange = { mapChanged ->
            if (mapChanged) map.reload()
            if (settingsOpen) draw()
        }
        map.onLongPress = { p -> if (::router.isInitialized) choosePoint(p) }

        panel.addView(ui.text(getString(R.string.loading), 16f, ui.muted).apply { gravity = Gravity.CENTER })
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
                    val outing = Outing.of(intent.extras)?.takeIf { trip == null && intent.action == Outing.OPEN && !it.over }
                    if (outing != null) openOuting(outing) else if (trip == null) openTab(0) else restore(trip)
                    offerMap()
                }.onFailure { e -> message(getString(R.string.load_failed, e.message)) }
            }
        }
    }

    /** A tap on a notification while the app is open. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (::router.isInitialized && intent.action == Outing.OPEN) Outing.of(intent.extras)?.let(::openOuting)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        ticker.run()
    }

    override fun onStop() {
        visible = false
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
        out.putBundle(TRIP, pending ?: Bundle().apply {
            putInt(TAB, tab)
            putString(LINE_QUERY, lineQuery)
            putBundle(FROM, from?.let(Outing::pack))
            putBundle(TO, to?.let(Outing::pack))
            putString(LEAVE_AT, leaveAt?.toString())
            if (journeys != null) putString(PLANNED_FOR, plannedFor.toString())
            putIntArray(OPEN, open?.let(::ridesOf))
        })
    }

    /** Tells one journey from another. */
    private fun ridesOf(j: Journey) = j.rides.flatMap { listOf(it.pattern, it.trip, it.board, it.alight) }.toIntArray()

    /** Planning again for the same time finds the same journeys, so the one that was open can be opened again. */
    private fun restore(trip: Bundle) {
        from = trip.getBundle(FROM)?.let(Outing::unpack)
        to = trip.getBundle(TO)?.let(Outing::unpack)
        leaveAt = trip.getString(LEAVE_AT)?.let(LocalDateTime::parse)
        lineQuery = trip.getString(LINE_QUERY, "")
        here = listOfNotNull(from, to).firstOrNull { it.mine }?.point
        val a = from
        val b = to
        val time = trip.getString(PLANNED_FOR)?.let(LocalDateTime::parse) ?: leaveAt ?: now()
        if (a == null || b == null) return openTab(trip.getInt(TAB))
        if (trip.getInt(TAB) == 0) {
            openResults()
            draw()
        } else openTab(trip.getInt(TAB))
        calculate(a, b, time, quiet = false) {
            if (showResults == null) return@calculate
            val rides = trip.getIntArray(OPEN)
            val before = journeys?.firstOrNull { rides != null && ridesOf(it).contentEquals(rides) }
            if (before != null) push { journeyScreen(before) } else replan()
        }
    }

    /** Shows the steps of a journey from a notification. Behind it are the routes for the same trip, which renew themselves. */
    private fun openOuting(outing: Outing) {
        from = outing.from
        to = outing.to
        leaveAt = null
        val turn = ++planning
        worker.execute {
            val j = router.withPaths(outing.journey, outing.from.point, outing.to.point)
            main.post {
                if (isDestroyed || turn != planning) return@post
                journeys = listOf(j)
                plannedFor = outing.day.atStartOfDay()
                openResults()
                push { journeyScreen(j) }
            }
        }
    }

    // ------------------------------------------------------------ navigation

    private fun showTab(index: Int) {
        tab = index
        tabs.forEachIndexed { i, t -> ui.select(t, i == index) }
    }

    private fun openTab(index: Int) {
        if (!::router.isInitialized) return
        // Coming back from another tab, the routes are still there. A second tap leaves them.
        if (index == 0 && tab != 0 && from != null && to != null) {
            openResults()
            return draw()
        }
        showTab(index)
        screens.clear()
        push(listOf(::startScreen, ::linesScreen, ::settingsScreen)[index])
    }

    /** The routes, with the first screen behind them. They still have to be drawn. */
    private fun openResults() {
        showTab(0)
        screens.clear()
        screens += ::startScreen
        screens += ::resultsScreen
    }

    private fun push(screen: () -> Unit) {
        screens += screen
        draw()
    }

    private fun draw() {
        refresh = null
        refreshed = -REFRESH_MS
        update = null
        showResults = null
        open = null
        settingsOpen = false
        typing++
        main.removeCallbacks(ticker)
        showBuses(emptyList())
        map.goal = null
        hideKeyboard()
        val screen = screens[screens.size - 1]
        screen()
        updateBack()
        ticker.run()
    }

    private fun back(): Boolean {
        if (screens.size < 2) return false
        screens.removeAt(screens.size - 1)
        draw()
        return true
    }

    /** From Android 13 on, the system must be told in advance whether the app handles "back". */
    private fun updateBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val wanted = screens.size > 1
        val callback = backCallback
        if (wanted && callback == null) {
            backCallback = OnBackInvokedCallback { back() }.also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
            }
        } else if (!wanted && callback != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
            backCallback = null
        }
    }

    @SuppressLint("GestureBackNavigation") // newer versions use the callback above
    @Deprecated("Used by Android 12 only")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!back()) super.onBackPressed()
    }

    private fun show(view: View) {
        panel.removeAllViews()
        panel.addView(view, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(panel.windowToken, 0)
    }

    private fun message(text: String) {
        show(ui.text(text, 16f, ui.ink).apply { gravity = Gravity.CENTER; setPadding(ui.dp(24), 0, ui.dp(24), 0) })
    }

    // ------------------------------------------------------------ route planner

    private fun endsOfRoute() = ui.column(0).apply {
        addView(ui.field(getString(R.string.from), from?.name) { push { placeScreen(End.FROM) } })
        addView(ui.field(getString(R.string.to), to?.name) { push { placeScreen(End.TO) } })
    }

    private fun myPlace(p: Point) = Place(getString(R.string.my_location), p, mine = true)

    /** What the app opens with: where to go, the trips made before, and what comes to the stops nearby. */
    private fun startScreen() {
        if (from != null && to != null) { // someone came back from the routes
            from = null
            to = null
            leaveAt = null
            journeys = null
            planning++
        }
        if (from == null) from = here?.let(::myPlace)
        map.tracks = emptyList()
        map.markers = emptyList()

        val list = ui.column()
        val ends = ui.column(0)
        list.addView(ends)
        fun fillEnds() {
            ends.removeAllViews()
            ends.addView(endsOfRoute())
            ends.addView(ui.text(getString(if (from == null) R.string.route_hint_both else R.string.route_hint), 13f, ui.muted), ui.spaced(2))
        }
        fillEnds()

        val cards = trips.saved + trips.recent
        val tripTexts = ArrayList<Pair<TextView, LinearLayout>>()
        if (cards.isNotEmpty()) {
            list.addView(ui.heading(getString(R.string.your_trips)), ui.spaced(18))
            for (trip in cards) list.addView(ui.card { openTrip(trip) }.apply {
                addView(ui.text(titleOf(trip), 16f, ui.ink, bold = true))
                val text = ui.text("", 14f, ui.muted)
                addView(text, ui.spaced(2))
                val lines = ui.column(0)
                addView(lines)
                tripTexts += text to lines
            }, ui.spaced(8))
            if (trips.recent.isNotEmpty()) list.addView(ui.button(getString(R.string.clear_recent)) {
                trips.forgetRecent()
                saveTrips()
                draw()
            }, ui.spaced(8))
        }

        list.addView(ui.heading(getString(R.string.near_you)), ui.spaced(18))
        val nearby = ui.column(0)
        list.addView(nearby)
        show(ui.scroll(list))

        var plans: List<Journey?>? = null // one for each card
        var near: List<Stops.Near>? = null
        var day = now().toLocalDate()
        var arrivals: Arrivals? = null
        fun fillNear() {
            val found = near
            if (found != null && arrivals?.renew(day, found.flatMap { it.services.take(CARD_LINES) }) == true) return
            nearby.removeAllViews()
            when {
                !mayLocate() -> nearby.addView(ui.button(getString(R.string.show_near)) { askForLocation(null) }, ui.spaced(8))
                here == null || found == null -> nearby.addView(ui.text(getString(noPlace ?: R.string.near_searching), 14f, ui.muted), ui.spaced(8))
                found.isEmpty() -> nearby.addView(ui.text(getString(R.string.near_none), 14f, ui.muted), ui.spaced(8))
            }
            arrivals = Arrivals(day).apply { if (here != null) found?.forEach { nearby.addView(stopCard(it, this), ui.spaced(8)) } }
        }
        fillNear()

        var shownStops: List<Int>? = null
        fun calculate() {
            val p = here
            val time = now()
            val asked = refresh
            worker.execute {
                val second = time.toLocalTime().toSecondOfDay()
                val date = time.toLocalDate()
                val found = p?.let { stops.worthwhile(router.stopsNear(it, NEAR_METRES), date, second, NEAR_STOPS) }
                main.post {
                    if (isDestroyed || asked !== refresh || p != here) return@post
                    day = date
                    near = found
                    fillNear()
                    val ids = found?.map { it.stop }
                    if (p != null && ids != null && ids != shownStops) {
                        shownStops = ids
                        map.markers = ids.map { s -> MapView.Marker(net.stopPoint[s], ui.color(net.stopMode[s])) { push { stopScreen(s) } } }
                        map.fit(ids.map { net.stopPoint[it] } + p)
                    }
                    update?.invoke()
                }
                val made = cards.map { trip ->
                    val a = if (trip.from.mine) p else trip.from.point
                    val b = if (trip.to.mine) p else trip.to.point
                    if (a == null || b == null) null else router.plan(a, b, date, second).firstOrNull()
                }
                main.post {
                    if (isDestroyed || asked !== refresh || p != here) return@post
                    plans = made
                    day = date
                    tripTexts.forEachIndexed { i, (_, lines) ->
                        lines.removeAllViews()
                        val rides = made[i]?.rides.orEmpty()
                        if (rides.isNotEmpty()) lines.addView(ui.chips(rides.map { net.line(it.pattern) }), ui.spaced(6))
                    }
                    update?.invoke()
                }
            }
        }
        refresh = {
            calculate()
            findMe {
                if (here == null) return@findMe fillNear() // there is something to say about it
                if (from == null) {
                    from = here?.let(::myPlace)
                    fillEnds()
                    if (to != null) return@findMe openPlanned()
                } else if (from?.mine == true) from = here?.let(::myPlace)
                calculate()
            }
        }
        update = {
            val second = Stops.secondOf(day, now())
            tripTexts.forEachIndexed { i, (text, _) ->
                val trip = cards[i]
                val made = plans
                val j = made?.get(i)
                text.text = when {
                    here == null && (trip.from.mine || trip.to.mine) -> getString(R.string.trip_waiting)
                    made == null -> getString(R.string.searching)
                    j == null -> getString(R.string.trip_none)
                    j.rides.isEmpty() -> getString(R.string.walk_only) + " · " + minutes(j.end - j.start)
                    else -> getString(R.string.trip_times, words.leaveIn(j.start - second), clock(j.end))
                }
            }
            arrivals?.update()
        }
    }

    private fun titleOf(trip: Trip) = when {
        trip.saved -> getString(R.string.trip_saved, trip.name)
        trip.from.mine -> getString(R.string.trip_to, trip.to.name)
        else -> getString(R.string.trip_between, trip.from.name, trip.to.name)
    }

    private fun openTrip(trip: Trip) {
        fun place(p: Place) = if (!p.mine) p else here?.let(::myPlace)
        val a = place(trip.from)
        val b = place(trip.to)
        if (a == null || b == null) {
            if (mayLocate()) ui.toast(getString(R.string.trip_waiting)) else askForLocation(null)
            return
        }
        from = a
        to = b
        leaveAt = null
        openPlanned()
    }

    /** Opens the routes between the two ends and starts looking for them. */
    private fun openPlanned() {
        openResults()
        plan()
    }

    private fun saveTrips() = getPreferences(MODE_PRIVATE).edit().putString(TRIPS, trips.toString()).apply()

    /** Asks for a name to save the current trip under. A saved trip can also be removed. */
    private fun nameTrip(trip: Trip) {
        val old = trips.find(trip)?.takeIf { it.saved }
        val box = ui.input(trip.to.name).apply { setText(old?.name ?: trip.to.name); selectAll() }
        val frame = FrameLayout(this).apply {
            setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0)
            addView(box)
        }
        AlertDialog.Builder(this).setTitle(R.string.save_title).setView(frame)
            .setPositiveButton(R.string.save) { _, _ ->
                trips.save(trip, box.text.toString())
                saveTrips()
                draw()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .apply {
                if (old != null) setNeutralButton(R.string.remove) { _, _ ->
                    trips.remove(old)
                    saveTrips()
                    draw()
                }
            }.show()
    }

    private fun resultsScreen() {
        val list = ui.column()
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(endsOfRoute(), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(ui.column(0).apply {
                addView(ui.button("⇅", getString(R.string.swap)) {
                    from = to.also { to = from }
                    plan()
                }, LinearLayout.LayoutParams(ui.dp(52), ui.dp(48)))
                val a = from
                val b = to
                if (a != null && b != null) {
                    val saved = trips.find(Trip(a, b))?.saved == true
                    addView(ui.button(if (saved) "★" else "☆", getString(if (saved) R.string.saved_trip else R.string.save_trip)) { nameTrip(Trip(a, b)) },
                        LinearLayout.LayoutParams(ui.dp(52), ui.dp(48)).apply { topMargin = ui.dp(6) })
                }
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = ui.dp(8) })
        })
        val time = leaveAt
        list.addView(LinearLayout(this).apply {
            addView(ui.button(if (time == null) getString(R.string.leave_now) else getString(R.string.leave_at, time.format(WHEN))) { chooseTime() })
            if (time != null) {
                addView(ui.button(getString(R.string.now)) { leaveAt = null; plan() },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = ui.dp(8) })
            }
        }, ui.spaced(8))

        val results = ui.column(0)
        list.addView(results)
        show(ui.scroll(list))

        var onMap: Any? = Unit // the route that the map was last moved to
        fun fill() {
            results.removeAllViews()
            val found = journeys
            when {
                from == null || to == null -> results.addView(ui.text(getString(R.string.route_hint_both), 14f, ui.muted), ui.spaced(12))
                found == null -> results.addView(ui.text(getString(R.string.searching), 15f, ui.muted), ui.spaced(12))
                found.isEmpty() -> results.addView(ui.text(getString(R.string.no_route), 15f, ui.ink), ui.spaced(12))
                else -> {
                    showExpiry(found, results)
                    val shown = shown(found)
                    found.forEach { j -> results.addView(journeyCard(j, marked = j === shown && found.size > 1), ui.spaced(8)) }
                }
            }
            val shown = found?.let(::shown)
            val route = shown?.let(::routeOf)
            if (shown != null) drawJourney(shown, move = route != onMap) else {
                map.tracks = emptyList()
                drawEnds()
                val ends = listOfNotNull(from?.point, to?.point)
                if (route != onMap) {
                    if (ends.size == 1) map.centre(ends[0]) else map.fit(ends)
                }
            }
            onMap = route
        }
        fill()
        showResults = ::fill
        refresh = {
            relocate()
            replan()
        }
    }

    /** The same route at another time is still the same route. */
    private fun routeOf(j: Journey): Any = j.rides.map { Triple(it.pattern, it.board, it.alight) }

    /** The journey to draw on the map: the one that was opened last, or else the first. */
    private fun shown(found: List<Journey>) = found.firstOrNull { routeOf(it) == chosen } ?: found.firstOrNull()

    /** The start as a ring, unless it is the blue dot of the phone itself, and the destination as a pin. */
    private fun drawEnds() {
        map.markers = listOfNotNull(from).filter { !it.mine }.map { MapView.Marker(it.point, ui.pin) }
        map.goal = to?.takeIf { !it.mine }?.point
    }

    private fun now(): LocalDateTime = LocalDateTime.now(ISTANBUL)

    private fun plan() {
        journeys = null
        chosen = null
        planning++
        val a = from
        val b = to
        if (a != null && b != null) {
            trips.used(Trip(a, b))
            saveTrips()
            calculate(a, b, leaveAt ?: now(), quiet = false)
        }
        draw()
    }

    /**
     * Finds journeys in the background and shows them. A [quiet] search leaves the old ones on the
     * screen until then, and comes to nothing if the list of routes is no longer open.
     */
    private fun calculate(a: Place, b: Place, time: LocalDateTime, quiet: Boolean, then: () -> Unit = {}) {
        val turn = ++planning
        worker.execute {
            val found = router.plan(a.point, b.point, time.toLocalDate(), time.toLocalTime().toSecondOfDay())
            main.post {
                if (turn != planning || isDestroyed || quiet && showResults == null) return@post
                val same = found == journeys && a.point == from?.point && b.point == to?.point
                from = a
                to = b
                journeys = found
                plannedFor = time
                if (!same) showResults?.invoke()
                then()
            }
        }
    }

    /** Brings the routes for "leave now" up to date. A time that someone chose stays as it is. */
    private fun replan() {
        val a = from ?: return
        val b = to ?: return
        if (leaveAt != null || journeys == null || Duration.between(plannedFor, now()).seconds < 45) return
        calculate(a, b, now(), quiet = true)
    }

    private fun set(end: End, place: Place) {
        if (end == End.FROM) from = place else to = place
        if (from != null && to != null) return openPlanned()
        showTab(0)
        screens.clear()
        push(::startScreen)
    }

    private fun chooseTime() {
        val start = leaveAt ?: now()
        DatePickerDialog(this, { _, y, m, d ->
            TimePickerDialog(this, { _, h, min ->
                leaveAt = LocalDateTime.of(y, m + 1, d, h, min)
                plan()
            }, start.hour, start.minute, true).show()
        }, start.year, start.monthValue - 1, start.dayOfMonth).show()
    }

    private fun choosePoint(p: Point) {
        AlertDialog.Builder(this).setTitle(R.string.point_on_map)
            .setItems(arrayOf(getString(R.string.start_here), getString(R.string.go_here))) { _, i ->
                set(if (i == 0) End.FROM else End.TO, Place(getString(R.string.point_on_map), p))
            }.show()
    }

    private fun placeScreen(end: End) {
        val results = ui.column()
        fun fill(query: String) {
            val turn = ++typing
            if (query.isBlank()) {
                results.removeAllViews()
                results.addView(ui.row(getString(R.string.my_location), getString(R.string.my_location_hint)) { locate(end) })
                results.addView(ui.text(getString(R.string.map_hint), 14f, ui.muted), ui.spaced(12))
                return
            }
            worker.execute {
                if (turn != typing) return@execute
                val found = find(query)
                main.post {
                    if (turn != typing || isDestroyed) return@post
                    results.removeAllViews()
                    if (found.isEmpty()) results.addView(ui.text(getString(R.string.no_stop), 15f, ui.muted), ui.spaced(12))
                    found.forEach { results.addView(resultRow(it, end)) }
                    results.addView(ui.button(getString(R.string.search_online)) { searchOnline(query, end, results) }, ui.spaced(12))
                    results.addView(ui.text(getString(R.string.search_online_hint), 13f, ui.muted), ui.spaced(4))
                }
            }
        }
        val title = getString(if (end == End.FROM) R.string.search_from else R.string.search_to)
        show(searchLayout(title, "", results, ::fill))
    }

    /** Stops and other places together: whole names first, then beginnings, then the rest. */
    private fun find(query: String): List<Any> {
        val typed = Search.plain(query)
        val spots = places.find(query).groupBy { Search.match(Search.plain(it.name), typed) }
        val stops = search.places(query, if (spots.isEmpty()) 40 else 12).groupBy { Search.match(Search.plain(it.name), typed) }
        return (0..2).flatMap { stops[it].orEmpty() + spots[it].orEmpty() }
    }

    private fun resultRow(found: Any, end: End): View = when (found) {
        is Search.Place -> ui.stopRow(found) { set(end, Place(found.name, found.point)) }
        is Spot -> ui.spotRow(found) { set(end, Place(found.name, found.point)) }
        else -> error("not a search result")
    }

    private fun searchOnline(query: String, end: End, results: LinearLayout) {
        val turn = ++typing
        hideKeyboard()
        results.removeAllViews()
        results.addView(ui.text(getString(R.string.searching_online), 15f, ui.muted), ui.spaced(12))
        online.execute {
            val found = runCatching { Photon.search(query) }
            main.post {
                if (turn != typing || isDestroyed) return@post
                results.removeAllViews()
                val heading = when {
                    found.isFailure -> R.string.online_failed
                    found.getOrThrow().isEmpty() -> R.string.online_none
                    else -> R.string.found_online
                }
                results.addView(ui.text(getString(heading), 15f, ui.muted), ui.spaced(12))
                found.getOrNull()?.forEach { results.addView(resultRow(it, end)) }
                if (found.isFailure) results.addView(ui.button(getString(R.string.search_online)) { searchOnline(query, end, results) }, ui.spaced(12))
            }
        }
    }

    private fun searchLayout(hint: String, start: String, results: LinearLayout, fill: (String) -> Unit): View {
        val box = ui.input(hint)
        box.setText(start)
        box.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) = fill(s.toString())
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        fill(start)
        if (start.isEmpty()) box.post {
            box.requestFocus()
            getSystemService(InputMethodManager::class.java).showSoftInput(box, 0)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                setMargins(ui.dp(16), ui.dp(12), ui.dp(16), 0)
            })
            addView(ui.scroll(results), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    // ------------------------------------------------------------ location

    private var locatingFor: End? = null

    private fun mayLocate() = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** [end] is what the location is wanted for, or null for the first screen. */
    private fun askForLocation(end: End?) {
        locatingFor = end
        requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
    }

    private fun locate(end: End) {
        if (!mayLocate()) return askForLocation(end)
        val started = position { p ->
            if (p == null) ui.toast(getString(R.string.no_location)) else {
                here = p
                located = SystemClock.elapsedRealtime()
                set(end, myPlace(p))
            }
        }
        ui.toast(getString(if (started) R.string.locating else R.string.location_off))
    }

    /** Why the first screen has no location yet, if there is a reason. */
    private var noPlace: Int? = null

    /**
     * Finds the phone for the first screen, unless that was done a moment ago. [then] is called when it is
     * known to have moved: at once with the last position that the phone remembers, and again with a new one.
     * It is also called when the phone cannot be found at all.
     */
    @SuppressLint("MissingPermission") // checked by mayLocate
    private fun findMe(then: () -> Unit) {
        if (!mayLocate() || SystemClock.elapsedRealtime() - located < RELOCATE_MS) return
        located = SystemClock.elapsedRealtime()
        val asked = refresh
        fun found(p: Point?) {
            val old = here
            if (p == null && old != null || p != null && old != null && old.metresTo(p) < 50) return
            noPlace = if (p == null) R.string.no_location else null
            if (p != null) here = p
            if (asked === refresh) then()
        }
        val manager = getSystemService(LocationManager::class.java)
        if (here == null) manager.allProviders.mapNotNull { manager.getLastKnownLocation(it) }.maxByOrNull { it.elapsedRealtimeNanos }
            ?.takeIf { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 10 * 60_000_000_000L }
            ?.let { found(Point(it.latitude, it.longitude)) }
        if (!position(::found) && here == null) {
            noPlace = R.string.location_off
            then()
        }
    }

    /** Asks for the phone's position, which may be null. Returns false if location is turned off or not allowed. */
    private fun position(then: (Point?) -> Unit): Boolean {
        if (!mayLocate()) return false
        val manager = getSystemService(LocationManager::class.java)
        val provider = whereabouts(manager) ?: return false
        // The default quality would leave GPS off.
        val request = LocationRequest.Builder(0).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).setDurationMillis(30_000).build()
        manager.getCurrentLocation(provider, request, null, mainExecutor) { spot ->
            if (!isDestroyed) then(spot?.let { Point(it.latitude, it.longitude) })
        }
        return true
    }

    /** When the phone was last located, in the time of [SystemClock.elapsedRealtime]. */
    private var located = -RELOCATE_MS

    /** Plans again if the journey begins or ends at "my location" and the phone has moved since. */
    private fun relocate() {
        val a = from ?: return
        val b = to ?: return
        if (leaveAt != null || !a.mine && !b.mine || SystemClock.elapsedRealtime() - located < RELOCATE_MS) return
        located = SystemClock.elapsedRealtime()
        position { p ->
            if (p == null || journeys == null || showResults == null || from !== a || to !== b) return@position
            here = p
            if (p.metresTo((if (a.mine) a else b).point) < 50) return@position
            fun moved(place: Place) = if (place.mine) Place(place.name, p, mine = true) else place
            calculate(moved(a), moved(b), now(), quiet = true)
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == FOLLOW || code == REMIND) return allowed(code)
        if (code != 1) return
        val end = locatingFor
        locatingFor = null
        if (results.none { it == PackageManager.PERMISSION_GRANTED }) ui.toast(getString(R.string.location_denied))
        else if (end != null) locate(end) else if (::router.isInitialized) draw()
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
        main.postDelayed({ update?.invoke() }, 300) // the service needs a moment to begin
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
        list.addView(notice, ui.spaced(8))
    }

    private fun journeyCard(j: Journey, marked: Boolean = false): View {
        val lines = j.rides.map { net.line(it.pattern) }
        val facts = ArrayList<String>()
        facts += when (j.rides.size) {
            0 -> getString(R.string.walk_only)
            1 -> getString(R.string.no_change)
            else -> resources.getQuantityString(R.plurals.changes, j.rides.size - 1, j.rides.size - 1)
        }
        if (j.rides.isEmpty()) facts += words.distance(j.walkMetres)
        else if (j.walkMetres > 0) facts += getString(R.string.walking, minutes(j.walkTime), words.distance(j.walkMetres))
        lines.filter { it.approximate }.map { it.name }.distinct().takeIf { it.isNotEmpty() }
            ?.let { facts += getString(R.string.approximate, it.joinToString(", ")) }
        return ui.card(marked) { push { journeyScreen(j) } }.apply {
            if (marked) addView(ui.text(getString(R.string.on_the_map), 13f, ui.accent, bold = true))
            addView(LinearLayout(context).apply {
                addView(ui.text("${clock(j.start)} – ${clock(j.end)}", 18f, ui.ink, bold = true),
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(ui.text(minutes(j.end - j.start), 18f, ui.ink))
            })
            if (lines.isNotEmpty()) addView(ui.chips(lines), ui.spaced(6))
            addView(ui.text(facts.joinToString(" · "), 13f, ui.muted), ui.spaced(6))
            j.rides.firstOrNull()?.let { addView(ui.text(ifMissed(it), 13f, ui.muted), ui.spaced(2)) }
        }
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

    private fun journeyScreen(j: Journey) {
        open = j
        chosen = routeOf(j)
        val day = journeysDay
        val colors = ui.colors(j.rides.map { net.line(it.pattern) })
        val list = ui.column()
        val arrival = if (j.end / 86_400 > 0) getString(R.string.next_day) else ""
        list.addView(ui.text("${clock(j.start)} – ${clock(j.end)}$arrival  ·  ${minutes(j.end - j.start)}", 19f, ui.ink, bold = true))
        val status = ui.text("", 15f, ui.accent, bold = true)
        list.addView(status, ui.spaced(4))
        val later = ui.button(getString(R.string.find_later)) {
            leaveAt = null
            screens.removeAt(screens.size - 1)
            plan()
        }
        list.addView(later, ui.spaced(8))
        val a = from
        val b = to
        val outing = if (a == null || b == null || j.rides.isEmpty()) null else Outing(j, day, a, b)
        var tapped: () -> Unit = {}
        val alerts = ui.button("") { tapped() }
        val alertsHint = ui.text(getString(R.string.follow_hint), 13f, ui.muted)
        list.addView(alerts, ui.spaced(8))
        list.addView(alertsHint, ui.spaced(4))

        val liveRows = ArrayList<LiveRow>()
        var ridden = 0
        j.legs.forEachIndexed { i, leg ->
            when (leg) {
                is Walk -> {
                    val change = ridden in 1 until j.rides.size
                    list.addView(ui.step(ui.muted, dashed = true).apply {
                        addView(ui.text(words.walkTitle(leg, change, to?.name ?: getString(R.string.destination)), 15f, ui.ink, bold = change))
                        addView(ui.text("${words.distance(leg.metres)} · ${minutes(leg.end - leg.start)}", 13f, ui.muted))
                    }, ui.spaced(10))
                }
                is Ride -> {
                    val line = net.line(leg.pattern)
                    if (ridden > 0 && j.legs[i - 1] is Ride) {
                        list.addView(ui.step(ui.muted, dashed = true).apply {
                            addView(ui.text(getString(R.string.change_here, stopName(net.patternStops[leg.board])), 15f, ui.ink, bold = true))
                        }, ui.spaced(10))
                    }
                    val color = colors[ridden++]
                    val about = if (line.approximate) "~" else ""
                    val stops = leg.alight - leg.board
                    val others = board.alternatives(leg)
                    list.addView(ui.step(color).apply {
                        addView(LinearLayout(context).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            addView(ui.chip(line, color))
                            addView(ui.text(getString(R.string.towards, net.patternHeadsign[leg.pattern]), 13f, ui.muted).apply {
                                setPadding(ui.dp(8), 0, 0, 0)
                            })
                        })
                        addView(ui.text(getString(R.string.get_on, about + clock(leg.start), stopName(net.patternStops[leg.board])), 15f, ui.ink), ui.spaced(6))
                        if (line.mode == Mode.BUS) {
                            val row = ui.text("", 14f, ui.live, bold = true)
                            addView(row, ui.spaced(2))
                            liveRows += LiveRow(leg, i, row)
                        }
                        addView(ui.text(ifMissed(leg), 13f, ui.muted), ui.spaced(2))
                        val riding = resources.getQuantityString(R.plurals.stops, stops, stops)
                        addView(ui.text("$riding · ${minutes(leg.end - leg.start)}", 13f, ui.muted), ui.spaced(6))
                        addView(ui.text(getString(R.string.get_off, about + clock(leg.end), stopName(net.patternStops[leg.alight])), 15f, ui.ink), ui.spaced(2))
                        if (others.isNotEmpty()) {
                            addView(ui.text(getString(R.string.also, others.take(8).joinToString(", ")), 13f, ui.muted), ui.spaced(4))
                        }
                    }, ui.spaced(10))
                }
            }
        }
        if (j.rides.any { net.line(it.pattern).mode != Mode.BUS }) {
            list.addView(ui.text(getString(R.string.no_live_rail), 13f, ui.muted), ui.spaced(12))
        }
        show(ui.scroll(list))
        drawJourney(j)

        val liveLines = liveRows.map { net.line(it.ride.pattern).name }.distinct()
        fun second() = Duration.between(day.atStartOfDay(), now()).seconds.toInt()
        fun soon() = j.start - second() < LIVE_AHEAD
        val anyTime = leaveAt == null
        update = {
            val second = second()
            val wait = j.start - second
            status.text = when {
                second >= j.end -> getString(R.string.over, clock(j.end))
                wait > 12 * 3600 -> getString(R.string.leave_at, day.atStartOfDay().plusSeconds(j.start.toLong()).format(WHEN))
                wait >= 60 -> getString(R.string.leave_in, minutes(wait / 60 * 60))
                wait > -60 -> getString(R.string.leave_now)
                else -> getString(R.string.started, minutes(-wait / 60 * 60))
            }
            // A walk can begin at any time.
            status.visibility = if (j.rides.isEmpty()) View.GONE else View.VISIBLE
            later.visibility = if (j.rides.isEmpty() || wait > -60) View.GONE else View.VISIBLE

            val following = outing?.same(FollowService.active) == true
            val soonEnough = wait < LIVE_AHEAD
            val reminded = outing != null && Reminder.isSet(this, outing)
            alerts.visibility = if (outing == null || second > j.end) View.GONE else View.VISIBLE
            alertsHint.visibility = if (alerts.visibility == View.VISIBLE && soonEnough && !following) View.VISIBLE else View.GONE
            if (outing != null) {
                alerts.text = when {
                    following -> getString(R.string.follow_stop)
                    soonEnough -> getString(R.string.follow_start)
                    reminded -> getString(R.string.remind_cancel, clock(j.start - Reminder.AHEAD))
                    else -> getString(R.string.remind)
                }
                tapped = {
                    if (following) FollowService.stop(this) else if (soonEnough) ask(outing, FOLLOW)
                    else if (reminded) Reminder.cancel(this) else ask(outing, REMIND)
                    main.postDelayed({ update?.invoke() }, 300)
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
            showBuses(liveRows.flatMap { row ->
                val line = net.line(row.ride.pattern).name
                (if (soon()) LiveBuses.of(line) else null).orEmpty().filter { it.age(now()) <= Live.USABLE && Live.sameDirection(it.route, net.patternCode[row.ride.pattern]) }
                    .map { Triple(it, line, net.patternHeadsign[row.ride.pattern]) }
            }.distinctBy { it.first }.map { (b, line, towards) -> Shown(b, line, towards, faded = mines.isNotEmpty() && b !in mines) })
            if (soon()) askLive(liveLines)
        }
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

    /** Draws a journey, and moves the map to show all of it if [move]. */
    private fun drawJourney(j: Journey, move: Boolean = true) {
        drawEnds()
        val tracks = ArrayList<MapView.Track>()
        val markers = ArrayList(map.markers)
        val colors = ui.colors(j.rides.map { net.line(it.pattern) })
        var ridden = 0
        fun at(stop: Int?, other: Place?) = stop?.let { net.stopPoint[it] } ?: other?.point
        for (leg in j.legs) when (leg) {
            is Walk -> {
                val way = leg.path.ifEmpty { listOfNotNull(at(leg.from, from), at(leg.to, to)) }
                if (way.size > 1) tracks += MapView.Track(way, if (map.dark) ui.walkLineDark else ui.walkLine, dashed = true)
            }
            is Ride -> {
                val color = colors[ridden++]
                val points = net.path(leg.board, leg.alight)
                tracks += MapView.Track(points, color)
                markers += MapView.Marker(points.first(), color)
                markers += MapView.Marker(points.last(), color)
            }
        }
        map.tracks = tracks
        map.markers = markers
        if (move) map.fit(tracks.flatMap { it.points })
    }

    // ------------------------------------------------------------ lines

    private fun linesScreen() {
        map.tracks = emptyList()
        map.markers = emptyList()
        val results = ui.column()
        fun fill(query: String) {
            lineQuery = query
            results.removeAllViews()
            if (query.isBlank()) {
                results.addView(ui.text(getString(R.string.lines_hint), 14f, ui.muted), ui.spaced(4))
                return
            }
            val found = search.lines(query)
            val places = search.places(query, 12)
            if (found.isEmpty() && places.isEmpty()) results.addView(ui.text(getString(R.string.no_line), 15f, ui.muted), ui.spaced(12))
            fun lines() = found.forEach { i -> results.addView(ui.lineRow(net.lines[i]) { push { lineScreen(i, 0) } }) }
            fun stops() = places.forEach { p -> results.addView(ui.stopRow(p) { push { if (p.stops.size == 1) stopScreen(p.stops[0]) else stopsScreen(p.stops) } }) }
            // A number means a line. A name means a stop, though it is also in the titles of many lines.
            if (query.any { it.isDigit() }) { lines(); stops() } else { stops(); lines() }
        }
        show(searchLayout(getString(R.string.search_line), lineQuery, results, ::fill))
    }

    // ------------------------------------------------------------ stops

    /** What comes to the stops on the screen. It keeps the times in the cards of one screen up to date. */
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

        fun add(service: Service, list: LinearLayout, action: (() -> Unit)? = null) {
            val row = Row(service, ui.arrival(net.lines[service.line], getString(R.string.towards, service.towards), action))
            rows += row
            list.addView(row.view.view)
        }

        private fun buses(s: Service) = net.lines[s.line].takeIf { it.mode == Mode.BUS }?.let { LiveBuses.of(it.name) }

        fun next(s: Service) = stops.next(s, buses(s), day, now())

        /** Writes the times, and asks for the live buses that these lines need. */
        fun update() {
            val second = Stops.secondOf(day, now())
            for (r in rows) {
                val next = next(r.service)
                val first = next.firstOrNull()
                val about = if (net.lines[r.service.line].approximate) "~" else ""
                fun clockOf(n: Next) = about + clock((second + n.seconds) % 86_400)
                r.view.view.visibility = if (first == null) View.GONE else View.VISIBLE
                if (first == null) continue
                r.view.next.text = when {
                    first.bus == null -> clockOf(first)
                    first.seconds < 60 -> getString(R.string.now_live)
                    else -> getString(R.string.live_minutes, minutes(first.seconds))
                }
                r.view.next.setTextColor(if (first.bus == null) ui.ink else ui.live)
                val later = next.drop(1).take(2).joinToString(", ") { if (it.bus == null) clockOf(it) else minutes(it.seconds) }
                r.view.later.text = if (later == "") "" else getString(R.string.then_times, later)
                r.view.later.visibility = if (later == "") View.GONE else View.VISIBLE
            }
            askLive(rows.map { net.lines[it.service.line] }.filter { it.mode == Mode.BUS }.map { it.name })
        }
    }

    /** A stop with its next lines. A tap shows all of them. */
    private fun stopCard(near: Stops.Near, arrivals: Arrivals): View = ui.card { push { stopScreen(near.stop) } }.apply {
        addView(ui.text(stopName(near.stop), 16f, ui.ink, bold = true))
        val facts = listOf(net.stopNote[near.stop], if (near.metres < 0) "" else getString(R.string.walk_away, minutes((near.metres / Router.WALK_SPEED).toInt())))
        addView(ui.text(facts.filter { it != "" }.joinToString(" · "), 13f, ui.muted))
        near.services.take(CARD_LINES).forEach { arrivals.add(it, this) }
        if (near.services.size > CARD_LINES) addView(ui.text(getString(R.string.more_lines, near.services.size), 13f, ui.accent, bold = true), ui.spaced(2))
    }

    private fun showStops(stops: List<Int>, tap: Boolean) {
        map.tracks = emptyList()
        map.markers = stops.map { s -> MapView.Marker(net.stopPoint[s], ui.color(net.stopMode[s]), onTap = if (tap) { { push { stopScreen(s) } } } else null) }
        if (stops.size == 1) map.centre(net.stopPoint[stops[0]]) else map.fit(stops.map { net.stopPoint[it] })
    }

    /** Stops that share a name, such as those on both sides of a road. */
    private fun stopsScreen(ids: List<Int>) {
        val list = ui.column()
        list.addView(ui.heading(stopName(ids[0])))
        val cards = ui.column(0)
        list.addView(cards)
        show(ui.scroll(list))
        showStops(ids, tap = true)
        var arrivals: Arrivals? = null
        refresh = {
            val time = now()
            val day = time.toLocalDate()
            val found = ids.map { Stops.Near(it, -1, stops.services(it, day, time.toLocalTime().toSecondOfDay())) }
                .filter { it.services.isNotEmpty() }.sortedByDescending { it.services.size }
            if (arrivals?.renew(day, found.flatMap { it.services.take(CARD_LINES) }) != true) {
                cards.removeAllViews()
                if (found.isEmpty()) cards.addView(ui.text(getString(R.string.stop_none), 15f, ui.ink), ui.spaced(12))
                arrivals = Arrivals(day).apply { found.forEach { cards.addView(stopCard(it, this), ui.spaced(8)) } }
            }
        }
        update = { arrivals?.update() }
    }

    /** Everything that leaves a stop in the next hour. */
    private fun stopScreen(stop: Int) {
        val list = ui.column()
        list.addView(ui.heading(stopName(stop)))
        if (net.stopNote[stop] != "") list.addView(ui.text(net.stopNote[stop], 13f, ui.muted))
        list.addView(LinearLayout(this).apply {
            val place = Place(stopName(stop), net.stopPoint[stop])
            addView(ui.button(getString(R.string.go_here)) { set(End.TO, place) })
            addView(ui.button(getString(R.string.start_here)) { set(End.FROM, place) },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = ui.dp(8) })
        }, ui.spaced(8))
        val rows = ui.column(0)
        list.addView(rows, ui.spaced(8))
        list.addView(ui.text(getString(R.string.stop_note), 13f, ui.muted), ui.spaced(12))
        show(ui.scroll(list))
        showStops(listOf(stop), tap = false)

        var arrivals: Arrivals? = null
        var services = emptyList<Service>()
        refresh = {
            val time = now()
            services = stops.services(stop, time.toLocalDate(), time.toLocalTime().toSecondOfDay())
            if (arrivals?.renew(time.toLocalDate(), services) != true) {
                rows.removeAllViews()
                if (services.isEmpty()) rows.addView(ui.text(getString(R.string.stop_none), 15f, ui.ink), ui.spaced(4))
                arrivals = Arrivals(time.toLocalDate()).apply {
                    for (s in services) add(s, rows) {
                        val way = board.directions(s.line).indexOfFirst { d -> s.positions.keys.any { it in d.patterns } }
                        push { lineScreen(s.line, way.coerceAtLeast(0)) }
                    }
                }
            }
        }
        update = {
            arrivals?.update()
            showBuses(services.flatMap { s ->
                arrivals?.next(s).orEmpty().mapNotNull { it.bus }.map { Shown(it, net.lines[s.line].name, s.towards) }
            }.distinctBy { it.bus })
        }
    }

    private fun lineScreen(index: Int, way: Int) {
        val line = net.lines[index]
        val directions = board.directions(index)
        val direction = directions[way]
        val stops = net.stopsOf(direction.main)
        val color = ui.color(line)

        val list = ui.column()
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ui.chip(line))
            addView(ui.text(line.title, 15f, ui.ink, bold = true).apply { setPadding(ui.dp(8), 0, 0, 0) })
        })
        if (directions.size > 1) {
            directions.forEachIndexed { i, d ->
                list.addView(ui.choice(getString(R.string.towards, d.towards), i == way) {
                    screens[screens.size - 1] = { lineScreen(index, i) }
                    draw()
                }, ui.spaced(if (i == 0) 8 else 4))
            }
        }
        if (line.approximate) list.addView(ui.notice(getString(R.string.line_approximate)), ui.spaced(8))
        list.addView(ui.iconButton(R.drawable.clock, getString(R.string.timetables)) { push { timetableScreen(index, way) } }, ui.spaced(8))
        val status = ui.text(getString(if (line.mode == Mode.BUS) R.string.live_loading else R.string.no_live_line), 14f,
            if (line.mode == Mode.BUS) ui.live else ui.muted, bold = line.mode == Mode.BUS)
        list.addView(status, ui.spaced(8))

        val details = stops.map { s -> ui.detailOf(ui.row(net.stopName[s], "") { map.centre(net.stopPoint[s]) }.also(list::addView)) }
        show(ui.scroll(list))

        val points = stops.map { net.stopPoint[it] }
        map.tracks = listOf(MapView.Track(net.path(net.stopsFrom[direction.main], net.stopsFrom[direction.main + 1] - 1), color))
        map.markers = points.map { MapView.Marker(it, color, small = true) }
        map.fit(points)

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
        var said = LOADING
        update = {
            renewTimes()
            val buses = if (line.mode == Mode.BUS) LiveBuses.of(line.name)?.filter { Live.sameDirection(it.route, net.patternCode[direction.main]) } else null
            val failed = LiveBuses.failed(line.name)
            val fresh = buses.orEmpty().filter { it.age(now()) <= Live.USABLE }
            if (line.mode == Mode.BUS) {
                val text = when {
                    failed -> getString(R.string.live_failed)
                    buses == null -> getString(R.string.live_loading)
                    fresh.isEmpty() -> getString(R.string.no_buses)
                    else -> resources.getQuantityString(R.plurals.buses, fresh.size, fresh.size, ago(fresh.minBy { it.age(now()) }))
                }
                val say = if (buses == null && !failed) LOADING else if (failed || fresh.isEmpty()) NONE else 0
                ui.update(status, text, matters = say != said)
                said = say
                showBuses(fresh.map { Shown(it, line.name, direction.towards) })
            }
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
            if (line.mode == Mode.BUS) askLive(listOf(line.name))
        }
    }

    // ------------------------------------------------------------ timetables

    /** All departures of a week from one stop, [at] places along the line. [chosen] is a weekday, Monday = 0. */
    private fun timetableScreen(index: Int, way: Int, at: Int = 0, chosen: Int = now().dayOfWeek.value - 1) {
        fun change(way: Int, at: Int, chosen: Int) {
            screens[screens.size - 1] = { timetableScreen(index, way, at, chosen) }
            draw()
        }

        val line = net.lines[index]
        val directions = board.directions(index)
        val direction = directions[way]
        val stops = net.stopsOf(direction.main)
        val groups = board.week(direction.patterns, stops[at])
        val group = groups.first { chosen in it.first..it.last }
        val time = now()

        val list = ui.column()
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ui.chip(line))
            addView(ui.text(line.title, 15f, ui.ink, bold = true).apply { setPadding(ui.dp(8), 0, 0, 0) })
        })
        if (directions.size > 1) directions.forEachIndexed { i, d ->
            list.addView(ui.choice(getString(R.string.towards, d.towards), i == way) { change(i, 0, chosen) }, ui.spaced(if (i == 0) 8 else 4))
        }
        list.addView(ui.field(getString(R.string.from_stop), net.stopName[stops[at]], labelWidth = 72) {
            val names = stops.dropLast(1).map { net.stopName[it] }.toTypedArray()
            AlertDialog.Builder(this).setTitle(R.string.from_stop)
                .setSingleChoiceItems(names, at) { d, i -> d.dismiss(); change(way, i, chosen) }.show()
        }, ui.spaced(8))
        list.addView(LinearLayout(this).apply {
            groups.forEachIndexed { i, g ->
                addView(ui.choice(days(g), g === group) { change(way, at, g.first) }.apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { if (i > 0) leftMargin = ui.dp(4) })
            }
        }, ui.spaced(8))
        if (line.approximate) list.addView(ui.notice(getString(R.string.line_approximate)), ui.spaced(8))

        if (group.times.isEmpty()) list.addView(ui.text(getString(R.string.no_service), 15f, ui.ink), ui.spaced(12))
        val today = time.dayOfWeek.value - 1 in group.first..group.last
        group.times.groupBy { it / 3600 }.forEach { (hour, times) ->
            val color = if (today && hour == time.hour) ui.accent else ui.ink
            list.addView(LinearLayout(this).apply {
                val label = if (hour < 24) "%02d".format(hour) else getString(R.string.after_midnight, hour - 24)
                addView(ui.text(label, 16f, color, bold = true), LinearLayout.LayoutParams(ui.dp(60), WRAP_CONTENT))
                addView(ui.text(times.joinToString("   ") { "%02d".format(it / 60 % 60) }, 16f, color),
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }, ui.spaced(10))
        }
        if (group.times.isNotEmpty()) list.addView(ui.text(getString(R.string.timetable_note), 13f, ui.muted), ui.spaced(16))
        show(ui.scroll(list))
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

    private fun settingsScreen() {
        settingsOpen = true
        map.tracks = emptyList()
        map.markers = emptyList()
        val list = ui.column()
        fun heading(text: Int, top: Int) = list.addView(ui.text(getString(text), 18f, ui.ink, bold = true), ui.spaced(top))
        fun body(text: String) = list.addView(ui.text(text, 14f, ui.muted), ui.spaced(4))

        heading(R.string.map_theme, 0)
        val theme = mapTheme()
        list.addView(LinearLayout(this).apply {
            MapTheme.entries.forEachIndexed { i, t ->
                addView(ui.choice(getString(t.label), t == theme) { setMapTheme(t) }.apply { gravity = Gravity.CENTER },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, if (t == MapTheme.SYSTEM) 1.6f else 1f).apply { if (i > 0) leftMargin = ui.dp(8) })
            }
        }, ui.spaced(8))

        heading(R.string.offline_map, 24)
        body(getString(R.string.offline_about, OfflineMap.DOWNLOAD_MB))
        if (offline.installed) {
            val date = offline.date()
            val state = if (date == null) getString(R.string.offline_broken) else getString(R.string.offline_ready, offline.sizeMb, date.format(DAY))
            list.addView(ui.text(state, 14f, ui.ink), ui.spaced(8))
        }
        if (offline.failed) list.addView(ui.notice(getString(R.string.download_failed)), ui.spaced(8))
        val progress = offline.progress
        if (progress != null) {
            list.addView(ui.text(getString(R.string.downloading, progress), 15f, ui.accent, bold = true), ui.spaced(8))
            body(getString(R.string.downloading_hint))
        } else {
            list.addView(LinearLayout(this).apply {
                addView(ui.button(getString(if (offline.installed) R.string.update_map else R.string.download)) { offline.download() })
                if (offline.installed) addView(ui.button(getString(R.string.delete)) { offline.delete() },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { leftMargin = ui.dp(8) })
            }, ui.spaced(8))
        }

        heading(R.string.timetable_title, 24)
        val built = date(net.built).format(DAY)
        val until = date(net.lines.first { it.mode == Mode.BUS }.validUntil)
        body(if (now().toLocalDate() > until) getString(R.string.timetable_ended, built, until.format(DAY), since(until))
            else getString(R.string.timetable_built, built, until.format(DAY)))
        heading(R.string.about_title, 24)
        body(getString(R.string.about))
        show(ui.scroll(list))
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
        root.requestApplyInsets() // the clock may need the other colour now
        draw()
    }

    /** Asks once, on the first start, whether to download the map. */
    private fun offerMap() {
        val memory = getPreferences(MODE_PRIVATE)
        if (memory.getBoolean(MAP_OFFERED, false) || offline.installed || offline.progress != null) return
        AlertDialog.Builder(this).setTitle(R.string.offline_ask)
            .setMessage(getString(R.string.offline_about, OfflineMap.DOWNLOAD_MB) + "\n\n" + getString(R.string.offline_later))
            .setPositiveButton(R.string.download) { _, _ ->
                offline.download()
                openTab(2)
            }
            .setNegativeButton(R.string.not_now, null)
            .setOnDismissListener { memory.edit().putBoolean(MAP_OFFERED, true).apply() }
            .show()
    }

    // ------------------------------------------------------------ live buses

    private fun ago(b: Bus) = words.ago(b, now())

    private val busIcon by lazy { ui.markerIcon(Mode.BUS) }

    /** A live bus on the map. A [faded] one is not the one to take. */
    private class Shown(val bus: Bus, val line: String, val towards: String, val faded: Boolean = false)

    /** Puts live buses on the map, and into words for screen readers, which cannot reach what is drawn there. */
    private fun showBuses(buses: List<Shown>) {
        map.vehicles = buses.map { b ->
            MapView.Marker(b.bus.point, ui.live, b.line, icon = busIcon, ink = ui.onLive, faded = b.faded) {
                ui.toast(getString(R.string.bus_info, b.line, b.towards, ago(b.bus)))
            }
        }
        if (buses.isEmpty()) {
            map.contentDescription = getString(R.string.map)
            return
        }
        val named = buses.sortedBy { it.faded }.take(5).map { b ->
            val stop = if (::net.isInitialized) net.stopWithCode(b.bus.nearStop) else null
            if (stop == null) getString(R.string.map_bus_somewhere, b.line, ago(b.bus)) else getString(R.string.map_bus, b.line, stopName(stop), ago(b.bus))
        }
        val more = if (buses.size > named.size) listOf(getString(R.string.map_more, buses.size - named.size)) else emptyList()
        map.contentDescription = getString(R.string.map_buses, (named + more).joinToString("; "))
    }

    /** Asks for live buses if it is time to, and brings the screen up to date with each answer, unless another one is open by then. */
    private fun askLive(lines: List<String>) {
        val asked = update
        LiveBuses.ask(lines) { if (!isDestroyed && asked != null && asked === update) asked() }
    }

    private companion object {
        const val MAP_OFFERED = "map offered"
        const val MAP_THEME = "map theme"
        const val TRIPS = "trips"
        const val EXPIRY_READ = "expiry read"

        // What a live line shows when it is not about a bus. See Live.stage for the other numbers.
        const val LOADING = -2
        const val NONE = -1

        // The parts of a trip that outlive the screen.
        const val TRIP = "trip"
        const val TAB = "tab"
        const val LINE_QUERY = "line query"
        const val FROM = "from"
        const val TO = "to"
        const val LEAVE_AT = "leave at"
        const val PLANNED_FOR = "planned for"
        const val OPEN = "open"
        // What a permission was asked for.
        const val FOLLOW = 2
        const val REMIND = 3
        const val LIGHT_STATUS = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        val WHEN: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", java.util.Locale.UK)
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.UK)
    }
}
