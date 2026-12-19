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
import app.fmaps.core.Point
import app.fmaps.core.Ride
import app.fmaps.core.Router
import app.fmaps.core.Search
import app.fmaps.core.Walk
import java.net.HttpURLConnection
import java.net.URL
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

private val ISTANBUL = ZoneId.of("Europe/Istanbul")
private const val REFRESH_MS = 15_000L

class MainActivity : Activity() {
    private class Place(val name: String, val point: Point)
    private enum class End { FROM, TO }

    private val ui by lazy { Ui(this) }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val online = Executors.newFixedThreadPool(3)

    private lateinit var net: Network
    private lateinit var search: Search
    private lateinit var router: Router
    private lateinit var board: Board

    private lateinit var root: LinearLayout
    private lateinit var map: MapView
    private lateinit var panel: FrameLayout
    private lateinit var tabs: List<TextView>

    /** The open screens; each entry draws itself into the panel. */
    private val screens = ArrayList<() -> Unit>()
    private var backCallback: OnBackInvokedCallback? = null

    private var from: Place? = null
    private var to: Place? = null
    private var leaveAt: LocalDateTime? = null
    private var journeys: List<Journey>? = null
    private var journeysDay: LocalDate = LocalDate.now(ISTANBUL)
    private var planning = 0
    private var lineQuery = ""

    /** Runs now and every few seconds while the current screen is open. */
    private var refresh: (() -> Unit)? = null
    private var visible = false
    private val ticker = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            val r = refresh ?: return
            if (visible) {
                r()
                main.postDelayed(this, REFRESH_MS)
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        map = MapView(this)
        panel = FrameLayout(this).apply { setBackgroundColor(ui.surface) }
        tabs = listOf(getString(R.string.tab_route), getString(R.string.tab_lines)).mapIndexed { i, name ->
            ui.text(name, 15f, ui.ink, bold = true).apply {
                gravity = Gravity.CENTER
                isClickable = true
                setBackgroundResource(ui.ripple)
                setOnClickListener { openTab(i) }
            }
        }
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
            // The map is always light; without it, the background follows the theme.
            val light = !typing || !resources.configuration.isNightModeActive
            window.insetsController?.setSystemBarsAppearance(if (light) LIGHT_STATUS else 0, LIGHT_STATUS)
            root.setPadding(bars.left, if (typing) bars.top else 0, bars.right, maxOf(bars.bottom, keyboard))
            insets
        }
        setContentView(root)
        map.onLongPress = { p -> if (::router.isInitialized) choosePoint(p) }

        panel.addView(ui.text(getString(R.string.loading), 16f, ui.muted).apply { gravity = Gravity.CENTER })
        worker.execute {
            val result = runCatching {
                val n = Network(assets.open("network.bin").use { it.readBytes() })
                Loaded(n, Search(n), Router(n), Board(n))
            }
            main.post {
                result.onSuccess {
                    net = it.net
                    search = it.search
                    router = it.router
                    board = it.board
                    openTab(0)
                }.onFailure { e -> message(getString(R.string.load_failed, e.message)) }
            }
        }
    }

    private class Loaded(val net: Network, val search: Search, val router: Router, val board: Board)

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
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        online.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------ navigation

    private fun openTab(index: Int) {
        if (!::router.isInitialized) return
        tabs.forEachIndexed { i, t -> t.setTextColor(if (i == index) ui.accent else ui.muted) }
        screens.clear()
        push(if (index == 0) ::routeScreen else ::linesScreen)
    }

    private fun push(screen: () -> Unit) {
        screens += screen
        draw()
    }

    private fun draw() {
        refresh = null
        main.removeCallbacks(ticker)
        map.vehicles = emptyList()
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

        val found = journeys
        when {
            from == null || to == null -> list.addView(ui.text(getString(R.string.route_hint), 14f, ui.muted), ui.spaced(12))
            found == null -> list.addView(ui.text(getString(R.string.searching), 15f, ui.muted), ui.spaced(12))
            found.isEmpty() -> list.addView(ui.text(getString(R.string.no_route), 15f, ui.ink), ui.spaced(12))
            else -> {
                expiry(found)?.let { list.addView(ui.notice(it), ui.spaced(8)) }
                found.forEach { j -> list.addView(journeyCard(j), ui.spaced(8)) }
            }
        }
        show(ui.scroll(list))

        val first = found?.firstOrNull()
        if (first != null) drawJourney(first) else {
            map.tracks = emptyList()
            map.markers = listOfNotNull(from, to).map { MapView.Marker(it.point, ui.accent) }
            val ends = listOfNotNull(from?.point, to?.point)
            if (ends.size == 1) map.centre(ends[0]) else map.fit(ends)
        }
    }

    private fun now(): LocalDateTime = LocalDateTime.now(ISTANBUL)

    private fun plan() {
        journeys = null
        val turn = ++planning
        val a = from
        val b = to
        if (a != null && b != null) {
            val time = leaveAt ?: now()
            worker.execute {
                val found = router.plan(a.point, b.point, time.toLocalDate(), time.toLocalTime().toSecondOfDay())
                main.post {
                    if (turn == planning) {
                        journeys = found
                        journeysDay = time.toLocalDate()
                        if (screens.size == 1) draw()
                    }
                }
            }
        }
        draw()
    }

    private fun set(end: End, place: Place) {
        if (end == End.FROM) from = place else to = place
        tabs.forEachIndexed { i, t -> t.setTextColor(if (i == 0) ui.accent else ui.muted) }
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
            results.removeAllViews()
            if (query.isBlank()) {
                results.addView(ui.row(getString(R.string.my_location), getString(R.string.my_location_hint)) { locate(end) })
                results.addView(ui.text(getString(R.string.map_hint), 14f, ui.muted), ui.spaced(12))
                return
            }
            val found = search.places(query)
            if (found.isEmpty()) results.addView(ui.text(getString(R.string.no_stop), 15f, ui.muted), ui.spaced(12))
            found.forEach { p -> results.addView(ui.row(p.name, p.detail) { set(end, Place(p.name, p.point)) }) }
        }
        val title = getString(if (end == End.FROM) R.string.search_from else R.string.search_to)
        show(searchLayout(title, "", results, ::fill))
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
        val manager = getSystemService(LocationManager::class.java)
        val provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .firstOrNull { it in manager.allProviders && manager.isProviderEnabled(it) }
        if (provider == null) return ui.toast(getString(R.string.location_off))
        ui.toast(getString(R.string.locating))
        // The default quality would leave GPS off.
        val request = LocationRequest.Builder(0).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).setDurationMillis(30_000).build()
        manager.getCurrentLocation(provider, request, null, mainExecutor) { spot ->
            if (spot == null) ui.toast(getString(R.string.no_location)) else {
                val p = Point(spot.latitude, spot.longitude)
                map.me = p
                set(end, Place(getString(R.string.my_location), p))
            }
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
        return if (m < 60) getString(R.string.minutes, m) else getString(R.string.hours, m / 60, m % 60)
    }

    private fun expired(line: Line, day: LocalDate) =
        line.validUntil != 0 && day.year * 10000 + day.monthValue * 100 + day.dayOfMonth > line.validUntil

    private fun approximate(line: Line, day: LocalDate) = line.approximate || expired(line, day)

    /** A warning if a journey uses a bus timetable that has run out. */
    private fun expiry(found: List<Journey>): String? {
        val line = found.flatMap { it.rides }.map { net.line(it.pattern) }
            .firstOrNull { !it.approximate && expired(it, journeysDay) } ?: return null
        val d = line.validUntil
        return getString(R.string.expired, LocalDate.of(d / 10000, d / 100 % 100, d % 100).format(DAY))
    }

    private fun journeyCard(j: Journey): View {
        val lines = j.rides.map { net.line(it.pattern) }
        val facts = ArrayList<String>()
        facts += when (j.rides.size) {
            0 -> getString(R.string.walk_only)
            1 -> getString(R.string.no_change)
            else -> resources.getQuantityString(R.plurals.changes, j.rides.size - 1, j.rides.size - 1)
        }
        if (j.rides.isEmpty()) facts += distance(j.walkMetres)
        else if (j.walkMetres > 0) facts += getString(R.string.walking, distance(j.walkMetres))
        if (lines.any { approximate(it, journeysDay) }) facts += getString(R.string.approximate)
        return ui.card { push { journeyScreen(j) } }.apply {
            addView(LinearLayout(context).apply {
                addView(ui.text("${clock(j.start)} – ${clock(j.end)}", 18f, ui.ink, bold = true),
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(ui.text(minutes(j.end - j.start), 18f, ui.ink))
            })
            if (lines.isNotEmpty()) addView(ui.chips(lines), ui.spaced(6))
            addView(ui.text(facts.joinToString(" · "), 13f, ui.muted), ui.spaced(6))
        }
    }

    private fun distance(metres: Int) =
        if (metres < 1000) getString(R.string.metres, (metres + 5) / 10 * 10) else getString(R.string.km, metres / 1000.0)

    private fun journeyScreen(j: Journey) {
        val list = ui.column()
        val arrival = if (j.end / 86_400 > 0) getString(R.string.next_day) else ""
        list.addView(ui.text("${clock(j.start)} – ${clock(j.end)}$arrival  ·  ${minutes(j.end - j.start)}", 19f, ui.ink, bold = true))

        val liveRows = ArrayList<Pair<Ride, TextView>>()
        var ridden = 0
        j.legs.forEachIndexed { i, leg ->
            when (leg) {
                is Walk -> {
                    val goal = leg.to?.let { stopName(it) } ?: to?.name ?: getString(R.string.destination)
                    val change = ridden in 1 until j.rides.size
                    val title = getString(if (change) R.string.change_walk else R.string.walk_to, goal)
                    list.addView(ui.step(ui.muted, dashed = true).apply {
                        addView(ui.text(title, 15f, ui.ink, bold = change))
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
                    ridden++
                    val about = if (approximate(line, journeysDay)) "~" else ""
                    val stops = leg.alight - leg.board
                    val others = board.alternatives(leg)
                    list.addView(ui.step(ui.color(line.mode)).apply {
                        addView(LinearLayout(context).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            addView(ui.chip(line))
                            addView(ui.text(getString(R.string.towards, net.patternHeadsign[leg.pattern]), 13f, ui.muted).apply {
                                setPadding(ui.dp(8), 0, 0, 0)
                            })
                        })
                        addView(ui.text(getString(R.string.get_on, about + clock(leg.start), stopName(net.patternStops[leg.board])), 15f, ui.ink), ui.spaced(6))
                        val riding = resources.getQuantityString(R.plurals.stops, stops, stops)
                        addView(ui.text("$riding · ${minutes(leg.end - leg.start)}", 13f, ui.muted), ui.spaced(2))
                        addView(ui.text(getString(R.string.get_off, about + clock(leg.end), stopName(net.patternStops[leg.alight])), 15f, ui.ink), ui.spaced(2))
                        if (others.isNotEmpty()) {
                            addView(ui.text(getString(R.string.also, others.take(8).joinToString(", ")), 13f, ui.muted), ui.spaced(4))
                        }
                        if (line.mode == Mode.BUS) {
                            val row = ui.text(getString(R.string.live_loading), 14f, ui.live, bold = true)
                            addView(row, ui.spaced(6))
                            liveRows += leg to row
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

        if (liveRows.isEmpty()) return
        val buses = HashMap<String, List<MapView.Marker>>()
        refresh = {
            for ((line, rows) in liveRows.groupBy { net.line(it.first.pattern).name }) {
                fetchBuses(line) { result ->
                    for ((ride, row) in rows) row.text = result.fold({ approach(ride, it) }, { getString(R.string.live_failed) })
                    result.onSuccess { all ->
                        val mine = all.filter { b -> rows.any { Live.sameDirection(b.route, net.patternCode[it.first.pattern]) } }
                        buses[line] = mine.map { busMarker(line, it) }
                        map.vehicles = buses.values.flatten()
                    }
                }
            }
        }
    }

    private fun stopName(stop: Int) = net.stopName[stop]

    /** How far the next bus is from the stop where this ride begins. */
    private fun approach(ride: Ride, buses: List<Bus>): String {
        val at = ride.board - net.stopsFrom[ride.pattern]
        val next = buses.mapNotNull { b -> Live.stopIndex(net, ride.pattern, b)?.let { it to b } }
            .filter { (i, b) -> i <= at && age(b) < 600 }.maxByOrNull { it.first }
            ?: return getString(R.string.live_none)
        val away = at - next.first
        val seen = ago(next.second)
        return if (away == 0) getString(R.string.live_here, next.second.door, seen)
        else resources.getQuantityString(R.plurals.live_away, away, away, next.second.door, seen)
    }

    private fun drawJourney(j: Journey) {
        val tracks = ArrayList<MapView.Track>()
        val markers = ArrayList<MapView.Marker>()
        fun at(stop: Int?, other: Place?) = stop?.let { net.stopPoint[it] } ?: other?.point
        for (leg in j.legs) when (leg) {
            is Walk -> {
                val a = at(leg.from, from)
                val b = at(leg.to, to)
                if (a != null && b != null) tracks += MapView.Track(listOf(a, b), ui.walkLine, dashed = true)
            }
            is Ride -> {
                val color = ui.color(net.line(leg.pattern).mode)
                val points = (leg.board..leg.alight).map { net.stopPoint[net.patternStops[it]] }
                tracks += MapView.Track(points, color)
                markers += MapView.Marker(points.first(), color)
                markers += MapView.Marker(points.last(), color)
            }
        }
        map.tracks = tracks
        map.markers = markers
        map.fit(tracks.flatMap { it.points })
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
        val color = ui.color(line.mode)
        val time = now()
        val today = time.toLocalDate()
        val second = time.toLocalTime().toSecondOfDay()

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
        if (approximate(line, today)) list.addView(ui.notice(getString(R.string.line_approximate)), ui.spaced(8))
        val status = ui.text(getString(if (line.mode == Mode.BUS) R.string.live_loading else R.string.no_live_line), 14f,
            if (line.mode == Mode.BUS) ui.live else ui.muted, bold = line.mode == Mode.BUS)
        list.addView(status, ui.spaced(8))

        val details = stops.map { s ->
            val times = board.next(direction.patterns, s, today, second, 3).joinToString("   ") { clock(it) }
            val row = ui.row(net.stopName[s], times.ifEmpty { getString(R.string.last_stop) }) { map.centre(net.stopPoint[s]) }
            list.addView(row)
            ui.detailOf(row) to times.ifEmpty { getString(R.string.last_stop) }
        }
        show(ui.scroll(list))

        val points = stops.map { net.stopPoint[it] }
        map.tracks = listOf(MapView.Track(points, color))
        map.markers = points.map { MapView.Marker(it, color, small = true) }
        map.fit(points)

        if (line.mode != Mode.BUS) return
        refresh = {
            fetchBuses(line.name) { result ->
                result.onFailure { status.text = getString(R.string.live_failed) }
                result.onSuccess { all ->
                    val mine = all.filter { Live.sameDirection(it.route, net.patternCode[direction.main]) }
                    val fresh = mine.filter { age(it) < 600 }
                    status.text = if (fresh.isEmpty()) getString(R.string.no_buses) else
                        resources.getQuantityString(R.plurals.buses, fresh.size, fresh.size, ago(fresh.minBy { age(it) }))
                    map.vehicles = fresh.map { busMarker(line.name, it) }
                    val here = fresh.groupBy { Live.stopIndex(net, direction.main, it) }
                    details.forEachIndexed { i, (view, times) ->
                        val doors = here[i]?.joinToString(", ") { it.door }
                        view.text = if (doors == null) times else getString(R.string.bus_here, doors) + "\n" + times
                        view.setTextColor(if (doors == null) ui.muted else ui.live)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ live buses

    private fun age(b: Bus) = Duration.between(b.seen, now()).seconds.coerceAtLeast(0)

    private fun ago(b: Bus): String {
        val s = age(b)
        return if (s < 60) getString(R.string.seconds_ago, s) else getString(R.string.minutes_ago, s / 60)
    }

    private fun busMarker(line: String, b: Bus) = MapView.Marker(b.point, ui.live, line) {
        ui.toast(getString(R.string.bus_info, line, b.door, b.towards, ago(b)))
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
        const val LIGHT_STATUS = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        val WHEN: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", java.util.Locale.UK)
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy", java.util.Locale.UK)
    }
}
