package app.fmaps

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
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
import app.fmaps.core.Coming
import app.fmaps.core.Journey
import app.fmaps.core.Line
import app.fmaps.core.Live
import app.fmaps.core.Mode
import app.fmaps.core.Network
import app.fmaps.core.Places
import app.fmaps.core.Point
import app.fmaps.core.Ride
import app.fmaps.core.Router
import app.fmaps.core.Search
import app.fmaps.core.Spot
import app.fmaps.core.Walk
import java.net.HttpURLConnection
import java.net.URL
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.concurrent.Executors

private val ISTANBUL = ZoneId.of("Europe/Istanbul")
private const val REFRESH_MS = 60_000L // IBB refuses after about 100 requests in five minutes
private const val UPDATE_MS = 15_000L
private const val RELOCATE_MS = 120_000L

/** Seconds before a journey begins from which on its live buses are of use. */
private const val LIVE_AHEAD = 1800

/** Someone in a hurry gains this many seconds on the way to the stop. */
private const val HURRY = 60

class MainActivity : Activity() {
    /** [mine] is the place where the phone was found, which moves along with it. */
    private class Place(val name: String, val point: Point, val mine: Boolean = false)
    private enum class End { FROM, TO }
    private enum class MapTheme(val label: Int) { SYSTEM(R.string.theme_system), LIGHT(R.string.theme_light), DARK(R.string.theme_dark) }

    private val ui by lazy { Ui(this) }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val online = Executors.newFixedThreadPool(3)

    private lateinit var net: Network
    private lateinit var search: Search
    private lateinit var router: Router
    private lateinit var places: Places
    private lateinit var board: Board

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
                    places = it.places
                    val trip = pending
                    pending = null
                    if (trip == null) openTab(0) else restore(trip)
                    offerMap()
                }.onFailure { e -> message(getString(R.string.load_failed, e.message)) }
            }
        }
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
            putBundle(FROM, from?.let(::pack))
            putBundle(TO, to?.let(::pack))
            putString(LEAVE_AT, leaveAt?.toString())
            if (journeys != null) putString(PLANNED_FOR, plannedFor.toString())
            putIntArray(OPEN, open?.let(::ridesOf))
        })
    }

    private fun pack(p: Place) = Bundle().apply {
        putString(NAME, p.name)
        putDouble(LAT, p.point.lat)
        putDouble(LON, p.point.lon)
        putBoolean(MINE, p.mine)
    }

    private fun unpack(b: Bundle) = Place(b.getString(NAME, ""), Point(b.getDouble(LAT), b.getDouble(LON)), b.getBoolean(MINE))

    /** Tells one journey from another. */
    private fun ridesOf(j: Journey) = j.rides.flatMap { listOf(it.pattern, it.trip, it.board, it.alight) }.toIntArray()

    /** Planning again for the same time finds the same journeys, so the one that was open can be opened again. */
    private fun restore(trip: Bundle) {
        from = trip.getBundle(FROM)?.let(::unpack)
        to = trip.getBundle(TO)?.let(::unpack)
        leaveAt = trip.getString(LEAVE_AT)?.let(LocalDateTime::parse)
        lineQuery = trip.getString(LINE_QUERY, "")
        map.me = listOfNotNull(from, to).firstOrNull { it.mine }?.point
        openTab(trip.getInt(TAB))
        val a = from ?: return
        val b = to ?: return
        val time = trip.getString(PLANNED_FOR)?.let(LocalDateTime::parse) ?: leaveAt ?: now()
        calculate(a, b, time, quiet = false) {
            if (showResults == null) return@calculate
            val rides = trip.getIntArray(OPEN)
            val before = journeys?.firstOrNull { rides != null && ridesOf(it).contentEquals(rides) }
            if (before != null) push { journeyScreen(before) } else replan()
        }
    }

    // ------------------------------------------------------------ navigation

    private fun showTab(index: Int) {
        tab = index
        tabs.forEachIndexed { i, t -> ui.select(t, i == index) }
    }

    private fun openTab(index: Int) {
        if (!::router.isInitialized) return
        showTab(index)
        screens.clear()
        push(listOf(::routeScreen, ::linesScreen, ::settingsScreen)[index])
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

    private fun routeScreen() {
        val list = ui.column()
        list.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            val ends = ui.column(0).apply {
                addView(ui.field(getString(R.string.from), from?.name) { push { placeScreen(End.FROM) } })
                addView(ui.field(getString(R.string.to), to?.name) { push { placeScreen(End.TO) } })
            }
            addView(ends, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(ui.button("⇅", getString(R.string.swap)) {
                from = to.also { to = from }
                plan()
            }, LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)).apply { leftMargin = ui.dp(8) })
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
                from == null || to == null -> results.addView(ui.text(getString(R.string.route_hint), 14f, ui.muted), ui.spaced(12))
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
        if (a != null && b != null) calculate(a, b, leaveAt ?: now(), quiet = false)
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
        showTab(0)
        screens.clear()
        screens += ::routeScreen
        plan()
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

    private fun locate(end: End) {
        val fine = Manifest.permission.ACCESS_FINE_LOCATION
        val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
        if (checkSelfPermission(coarse) != PackageManager.PERMISSION_GRANTED) {
            locatingFor = end
            requestPermissions(arrayOf(fine, coarse), 1)
            return
        }
        val started = position { p ->
            if (p == null) ui.toast(getString(R.string.no_location)) else {
                map.me = p
                located = SystemClock.elapsedRealtime()
                set(end, Place(getString(R.string.my_location), p, mine = true))
            }
        }
        ui.toast(getString(if (started) R.string.locating else R.string.location_off))
    }

    /** Asks for the phone's position, which may be null. Returns false if location is turned off or not allowed. */
    private fun position(then: (Point?) -> Unit): Boolean {
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return false
        val manager = getSystemService(LocationManager::class.java)
        val provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .firstOrNull { it in manager.allProviders && manager.isProviderEnabled(it) } ?: return false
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
            map.me = p
            if (p.metresTo((if (a.mine) a else b).point) < 50) return@position
            fun moved(place: Place) = if (place.mine) Place(place.name, p, mine = true) else place
            calculate(moved(a), moved(b), now(), quiet = true)
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        val end = locatingFor ?: return
        locatingFor = null
        if (results.any { it == PackageManager.PERMISSION_GRANTED }) locate(end) else ui.toast(getString(R.string.location_denied))
    }

    // ------------------------------------------------------------ journeys

    private fun clock(seconds: Int): String = "%02d:%02d".format(seconds / 3600 % 24, seconds / 60 % 60)
    private fun minutes(seconds: Int): String {
        val m = (seconds + 30) / 60
        return if (m == 0) getString(R.string.under_a_minute) else if (m < 60) getString(R.string.minutes, m) else getString(R.string.hours, m / 60, m % 60)
    }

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
        if (j.rides.isEmpty()) facts += distance(j.walkMetres)
        else if (j.walkMetres > 0) facts += getString(R.string.walking, minutes(j.walkTime), distance(j.walkMetres))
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

    private fun distance(metres: Int) =
        if (metres < 1000) getString(R.string.metres, (metres + 5) / 10 * 10) else getString(R.string.km, metres / 1000.0)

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

        val liveRows = ArrayList<LiveRow>()
        var ridden = 0
        j.legs.forEachIndexed { i, leg ->
            when (leg) {
                is Walk -> {
                    val change = ridden in 1 until j.rides.size
                    list.addView(ui.step(ui.muted, dashed = true).apply {
                        addView(ui.text(walkTitle(leg, change), 15f, ui.ink, bold = change))
                        addView(ui.text("${distance(leg.metres)} · ${minutes(leg.end - leg.start)}", 13f, ui.muted))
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

        val seen = HashMap<String, List<Bus>>()
        val failed = HashSet<String>()
        fun second() = Duration.between(day.atStartOfDay(), now()).seconds.toInt()
        fun soon() = j.start - second() < LIVE_AHEAD
        if (liveRows.isNotEmpty()) refresh = {
            if (soon()) for (line in liveRows.map { net.line(it.ride.pattern).name }.distinct()) fetchBuses(line) { result ->
                result.onSuccess { seen[line] = it; failed -= line }.onFailure { failed += line }
                update?.invoke()
            }
        }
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

            val mines = HashSet<Bus>()
            for (row in liveRows) {
                val line = net.line(row.ride.pattern).name
                val buses = seen[line]
                row.view.visibility = if (second > row.ride.end) View.GONE else View.VISIBLE
                var stage = LOADING
                val text = if (!soon()) getString(R.string.live_later)
                else if (buses == null) getString(if (line in failed) R.string.live_failed else R.string.live_loading)
                else {
                    val coming = Live.coming(net, row.ride, buses, now(), starts(row.ride, day, second))
                    val ready = ready(j, row.leg, second, anyTime)
                    val mine = coming.firstOrNull { it.seconds >= ready - HURRY }
                    if (mine != null && second <= row.ride.end) mines += mine.bus
                    stage = if (mine == null) NONE else Live.stage(mine.seconds)
                    val missed = coming.lastOrNull { it.seconds < ready - HURRY }.takeIf { anyTime && row === liveRows[0] && row.leg <= 1 }
                    if (mine == null && line in failed) getString(R.string.live_failed) else approach(line, mine, missed)
                }
                ui.update(row.view, text, matters = stage != row.stage && stage != LOADING)
                row.stage = stage
            }
            showBuses(liveRows.flatMap { row ->
                val line = net.line(row.ride.pattern).name
                seen[line].orEmpty().filter { it.age(now()) <= Live.USABLE && Live.sameDirection(it.route, net.patternCode[row.ride.pattern]) }
                    .map { Triple(it, line, net.patternHeadsign[row.ride.pattern]) }
            }.distinctBy { it.first }.map { (b, line, towards) -> Shown(b, line, towards, faded = mines.isNotEmpty() && b !in mines) })
        }
    }

    /** Where a walk leads. Two stops on both sides of a road often share one name; the direction on their signs differs. */
    private fun walkTitle(leg: Walk, change: Boolean): String {
        val a = leg.from
        val b = leg.to
        if (!change || a == null || b == null) {
            return getString(R.string.walk_to, b?.let { stopName(it) } ?: to?.name ?: getString(R.string.destination))
        }
        val twins = stopName(a) == stopName(b) && net.stopMode[a] == Mode.BUS && net.stopMode[b] == Mode.BUS
        return if (twins && net.stopNote[b] != "" && net.stopNote[a] != net.stopNote[b]) getString(R.string.change_same_name, net.stopNote[b])
        else getString(R.string.change_walk, stopName(b))
    }

    private fun stopName(stop: Int) = net.stopName[stop]

    /** The next departures of a ride's line from its first stop, in seconds from now. A bus may be up to two minutes late to leave. */
    private fun starts(ride: Ride, day: LocalDate, second: Int): List<Int> {
        val first = net.patternStops[net.stopsFrom[ride.pattern]]
        return board.next(listOf(ride.pattern), first, day, second - 120, 5).map { it - second }
    }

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

    /** Where [mine] is, the first bus that the traveller can catch, and when the one before it passes. */
    private fun approach(line: String, mine: Coming?, missed: Coming?): String {
        val text = if (mine == null) getString(R.string.live_none) else {
            val seen = ago(mine.bus)
            val left = minutes(mine.seconds)
            val soon = mine.seconds < 60
            when {
                mine.stops == 0 && mine.waiting && !soon -> getString(R.string.live_leaves, line, left, seen)
                mine.stops == 0 -> getString(R.string.live_here, line, seen)
                soon -> resources.getQuantityString(R.plurals.live_now, mine.stops, mine.stops, line, seen)
                else -> resources.getQuantityString(R.plurals.live_away, mine.stops, mine.stops, line, left, seen)
            }
        }
        return when {
            missed == null -> text
            missed.seconds < 60 -> text + "\n" + getString(R.string.live_earlier_now)
            else -> text + "\n" + getString(R.string.live_earlier, minutes(missed.seconds))
        }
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
            if (found.isEmpty()) results.addView(ui.text(getString(R.string.no_line), 15f, ui.muted), ui.spaced(12))
            found.forEach { i ->
                val line = net.lines[i]
                results.addView(ui.lineRow(line) { push { lineScreen(i, 0) } })
            }
        }
        show(searchLayout(getString(R.string.search_line), lineQuery, results, ::fill))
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
        var buses: List<Bus>? = null
        var failed = false
        var said = LOADING
        if (line.mode == Mode.BUS) refresh = {
            fetchBuses(line.name) { result ->
                failed = result.isFailure
                result.onSuccess { all -> buses = all.filter { Live.sameDirection(it.route, net.patternCode[direction.main]) } }
                update?.invoke()
            }
        }
        update = {
            renewTimes()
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

    private fun ago(b: Bus): String {
        val s = b.age(now())
        return if (s < 60) getString(R.string.seconds_ago, s) else getString(R.string.minutes_ago, s / 60)
    }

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

    /** Ask IETT where a line's buses are. The answer is dropped if the screen has changed since. */
    private fun fetchBuses(line: String, then: (Result<List<Bus>>) -> Unit) {
        val askedFor = refresh
        online.execute {
            val result = runCatching {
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
                    Live.parse(c.inputStream.use { it.readBytes() }.decodeToString())
                } finally {
                    c.disconnect()
                }
            }
            main.post { if (askedFor === refresh && !isDestroyed) then(result) }
        }
    }

    private companion object {
        const val MAP_OFFERED = "map offered"
        const val MAP_THEME = "map theme"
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
        const val NAME = "name"
        const val LAT = "lat"
        const val LON = "lon"
        const val MINE = "mine"
        const val LIGHT_STATUS = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        val WHEN: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", java.util.Locale.UK)
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.UK)
    }
}
