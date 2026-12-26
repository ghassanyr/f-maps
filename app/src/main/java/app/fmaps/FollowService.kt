package app.fmaps

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import app.fmaps.core.Fix
import app.fmaps.core.Follow
import app.fmaps.core.Mode
import app.fmaps.core.Point
import app.fmaps.core.Ride
import app.fmaps.core.Stops
import app.fmaps.core.Walk
import java.time.LocalDateTime

/**
 * Accompanies someone on a journey while the phone is in a pocket: a notification that stays shows the
 * current step, and others say when to leave, to get off and to change. [Follow] decides; this only
 * finds the phone, asks for live buses and puts the answers into words.
 */
class FollowService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var follow: Follow? = null
    private lateinit var tables: Timetable
    private lateinit var stops: Stops
    private lateinit var words: Words
    private var fix: Pair<android.location.Location, Long>? = null
    private var locating = false
    private var shown = ""
    private var awake: PowerManager.WakeLock? = null

    private val listener = LocationListener { spot -> fix = spot to spot.elapsedRealtimeNanos / 1_000_000 }

    private val tick = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (step()) main.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        val outing = Outing.of(intent?.extras)
        if (outing == null || intent?.action == STOP) {
            finish()
            return START_NOT_STICKY
        }
        Notices.prepare(this)
        active = outing
        follow = null
        shown = ""
        val first = ongoing(outing, getString(R.string.follow_begins), outing.to.name)
        try {
            startForeground(Notices.ONGOING, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } catch (e: RuntimeException) {
            // Android closed the app on the way and does not let it go on by itself: it takes a tap to continue.
            Notices.alert(this, outing, getString(R.string.follow_stopped), getString(R.string.follow_stopped_text))
            finish()
            return START_NOT_STICKY
        }
        stayAwake(outing)
        Thread {
            val loaded = runCatching { Timetable.load(this) }
            main.post {
                if (active !== outing) return@post
                loaded.onSuccess {
                    tables = it
                    stops = Stops(it.net, it.board)
                    words = Words(this, it.net)
                    follow = Follow(it.net, it.board, outing.journey, outing.day, outing.to.point)
                    tick.run()
                }.onFailure { finish() }
            }
        }.start()
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        finish()
        super.onDestroy()
    }

    private fun finish() {
        main.removeCallbacksAndMessages(null)
        getSystemService(LocationManager::class.java).removeUpdates(listener)
        locating = false
        fix = null
        awake?.takeIf { it.isHeld }?.release()
        awake = null
        active = null
        follow = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Without this, the phone sleeps while the metro is below the ground, and the timetable cannot speak. */
    private fun stayAwake(outing: Outing) {
        awake?.takeIf { it.isHeld }?.release()
        val left = outing.journey.end - Stops.secondOf(outing.day, LocalDateTime.now(ISTANBUL)) + 2 * 3600
        awake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "f-maps:following")
            .apply { acquire(left.coerceIn(3600, 6 * 3600) * 1000L) }
    }

    @Suppress("MissingPermission") // the app asks before it starts this, and it is checked here again
    private fun locate() {
        if (locating) return
        val manager = getSystemService(LocationManager::class.java)
        val provider = whereabouts(manager) ?: return // it may be turned on later
        locating = true
        val request = LocationRequest.Builder(TICK_MS).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).build()
        runCatching { manager.requestLocationUpdates(provider, request, mainExecutor, listener) }
    }

    /** One look at the clock and the position. Returns false when the journey is over. */
    private fun step(): Boolean {
        val outing = active ?: return false
        val f = follow ?: return false
        val now = LocalDateTime.now(ISTANBUL)
        val second = Stops.secondOf(outing.day, now)
        val here = fix?.let { (spot, at) ->
            Fix(Point(spot.latitude, spot.longitude), second - ((SystemClock.elapsedRealtime() - at) / 1000).toInt(), if (spot.hasAccuracy()) spot.accuracy else 0f)
        }
        val state = f.at(second, here, liveLeave(outing, second, now))
        if (state.step == Follow.Step.ARRIVED) {
            state.alert?.let { Notices.alert(this, outing, getString(R.string.get_off_now), outing.to.name) }
            finish()
            return false
        }
        if (state.step != Follow.Step.BEFORE) locate()
        val (title, text) = describe(outing, state, second, now)
        if (title + text != shown) {
            shown = title + text
            getSystemService(NotificationManager::class.java).notify(Notices.ONGOING, ongoing(outing, title, text))
        }
        when (state.alert) {
            Follow.Alert.LEAVE -> Notices.alert(this, outing, getString(R.string.leave_now), "$title\n$text")
            Follow.Alert.GET_OFF, Follow.Alert.CHANGE -> Notices.alert(this, outing, title, text)
            null -> Unit
        }
        return true
    }

    private fun live(ride: Ride) = tables.net.line(ride.pattern).takeIf { it.mode == Mode.BUS }?.let { line ->
        LiveBuses.ask(listOf(line.name)) {}
        LiveBuses.of(line.name)
    }

    /** When to leave for the first ride, if its bus is on the way and can be seen. */
    private fun liveLeave(outing: Outing, second: Int, now: LocalDateTime): Int? {
        val ride = outing.journey.rides.firstOrNull() ?: return null
        if (second > outing.journey.start + 600) return null
        val bus = stops.due(ride, live(ride) ?: return null, outing.day, now) ?: return null
        val walk = outing.journey.legs.first().let { if (it is Walk) it.end - it.start else 0 }
        return second + bus.seconds - walk
    }

    private fun describe(outing: Outing, state: Follow.State, second: Int, now: LocalDateTime): Pair<String, String> {
        val net = tables.net
        val legs = outing.journey.legs
        val following = legs.drop(state.leg).filterIsInstance<Ride>().firstOrNull()
        /** "15SK at 19:20 from Köşk", or the next one if that is missed. */
        fun take(): String? {
            if (following == null) return null
            val next = state.next ?: return getString(R.string.follow_none)
            val about = if (next.line.approximate) "~" else ""
            return getString(R.string.follow_take, next.line.name, about + words.clock(next.time), net.stopName[net.patternStops[following.board]])
        }
        val leg = legs.getOrNull(state.leg)
        return when (state.step) {
            Follow.Step.BEFORE -> words.leaveIn(state.seconds) to take().orEmpty()
            Follow.Step.WALK -> {
                val change = legs.take(state.leg).any { it is Ride } && following != null
                val time = getString(R.string.follow_walk, words.minutes(state.seconds))
                words.walkTitle(leg as Walk, change, outing.to.name) to listOfNotNull(time, take()).joinToString("\n")
            }
            Follow.Step.WAIT -> {
                val ride = leg as Ride
                val lines = arrayListOf(getString(R.string.towards, net.patternHeadsign[ride.pattern]))
                live(ride)?.let { buses ->
                    val found = stops.catch(ride, buses, outing.day, now, 0)
                    if (found.mine != null) lines += words.approach(net.line(ride.pattern).name, found.mine, null, now)
                }
                take().orEmpty() to lines.joinToString("\n")
            }
            else -> {
                val ride = leg as Ride
                val title = if (state.stops <= 1) getString(R.string.get_off_next) else resources.getQuantityString(R.plurals.get_off_in, state.stops, state.stops)
                val time = getString(if (state.known) R.string.follow_ride else R.string.follow_ride_clock, words.minutes(state.seconds))
                title to net.stopName[net.patternStops[ride.alight]] + "\n" + time
            }
        }
    }

    private fun ongoing(outing: Outing, title: String, text: String) = Notices.build(this, Notices.QUIET, title, text)
        .setContentIntent(outing.openApp(this)).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
        .setForegroundServiceBehavior(android.app.Notification.FOREGROUND_SERVICE_IMMEDIATE)
        .addAction(android.app.Notification.Action.Builder(null, getString(R.string.follow_stop), PendingIntent.getService(
            this, 1, Intent(this, FollowService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)).build())
        .build()

    companion object {
        private const val STOP = "app.fmaps.STOP"
        private const val TICK_MS = 10_000L

        /** The journey that is being followed. */
        var active: Outing? = null
            private set

        /** Only while the app is open: Android does not let a hidden app start looking for the phone. */
        fun start(context: Context, outing: Outing) {
            context.startService(Intent(context, FollowService::class.java).putExtras(outing.toBundle()))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FollowService::class.java))
        }
    }
}

/** What can find the phone, the best first. */
val SOURCES = listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)

/** What finds the phone best, or null if location is turned off. */
fun whereabouts(manager: LocationManager): String? =
    SOURCES.firstOrNull { it in manager.allProviders && manager.isProviderEnabled(it) }
