package app.fmaps

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import app.fmaps.core.Camera
import app.fmaps.core.Coasting
import app.fmaps.core.Flight
import app.fmaps.core.Point
import app.fmaps.core.Room
import app.fmaps.core.Trail
import app.fmaps.core.cameraFor
import app.fmaps.core.easeBoth
import app.fmaps.core.pointAt
import app.fmaps.core.worldPixels
import app.fmaps.core.worldX
import app.fmaps.core.worldY
import java.io.File
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * A small OpenStreetMap view: draggable tiles with lines and markers on top. It fills the screen, and other things
 * lie over it, so it keeps what it shows in the middle of the part that is left free.
 */
class MapView(context: Context) : View(context) {
    class Track(val points: List<Point>, val color: Int, val dashed: Boolean = false) {
        val trail = Trail(points)
    }

    /** A ring, or a sign if it has an [icon] or a [label], which is written in [ink]. A [faded] one stands behind the others. */
    class Marker(
        val point: Point, val color: Int, val label: String = "", val small: Boolean = false, val icon: Drawable? = null,
        val ink: Int = Color.WHITE, val faded: Boolean = false, val name: String = "", val big: Boolean = false,
        val id: String = "", val onTap: (() -> Unit)? = null,
    ) {
        val x = worldX(point)
        val y = worldY(point)
    }

    /** Everything that a screen puts on the map. Two scenes with the same [key] show the same tracks, which are not drawn anew. */
    class Scene(val key: Any? = null, val tracks: List<Track> = emptyList(), val markers: List<Marker> = emptyList(), val goal: Point? = null) {
        /** Everything that the tracks pass. */
        val points get() = tracks.flatMap { it.points }
    }

    private val density = resources.displayMetrics.density

    private var scene = Scene()
    private var drawn = 1f
    private val drawing = Play()

    /** What is no longer part of the scene, while it fades, and how much of its tracks was there. */
    private var before: Scene? = null
    private var beforeDrawn = 1f
    private var beforeAlpha = 0f
    private val leaving = Play()

    private var markersAlpha = 1f
    private val arriving = Play()
    private var pinDrop = 1f
    private val dropping = Play()

    /** The track that someone chose to look at, or -1. The others stand back by [stress]. */
    private var chosen = -1
    private var stress = 0f
    private val stressing = Play()

    /** Every stop of the city, in cells, so that only those in sight have to be looked at. */
    private var stops: Map<Long, List<Marker>> = emptyMap()

    /** Where the open screen has a marker of its own, so that no stop is drawn twice. */
    private var marked = emptySet<Point>()

    /** Shows these [stops] on every screen, as soon as someone is close enough to tell them apart. */
    fun background(stops: Map<Long, List<Marker>>) {
        this.stops = stops
        invalidate()
    }

    /** Where the phone is. */
    private var me: Point? = null
    private var meOld = false
    private var meMetres = 0f

    /** Shows the phone: grey if that is [old], and with a circle if it is only right to some [metres]. */
    fun place(point: Point?, old: Boolean, metres: Float) {
        me = point
        meOld = old
        meMetres = metres
        invalidate()
    }

    /** Which way it points, in degrees from north, or null if that is not known. */
    var heading: Float? = null
        set(v) { field = v; if (me != null) invalidate() }
    private val beam = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(0f, 0f, BEAM * density, intArrayOf(BLUE, BLUE and 0xFFFFFF or (0xA0 shl 24), BLUE and 0xFFFFFF), floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP)
    }
    private var ring = 0f
    private val ringing = Play()

    var onLongPress: ((Point) -> Unit)? = null

    /** Called when someone starts to drag the map. Says whether the panel makes room now. */
    var onDrag: (() -> Boolean)? = null

    var dark = false
        set(v) {
            field = v
            look = if (v) Look.DARK else Look.LIGHT
            background.color = look.land
            tiles.dark = v
            invalidate()
        }
    private var look = Look.LIGHT

    private val offline = OfflineMap.get(context)
    private val tiles = Tiles(File(context.cacheDir, "tiles"), offline) { postInvalidate() }
    private val tile = 256.0 * density

    // The place in the middle of the free part in world units (0 to 1 across the whole web map), and the zoom level.
    private var cx = worldX(START)
    private var cy = worldY(START)
    private var zoom = 11.0

    /** How much is covered from above, and up to which height the panel pushes the map up. */
    private var top = 0.0
    private var limit = 0.0

    /** How much the panel covers now. */
    private var panel = 0
    private var glued = false

    private var placed = false

    /** Someone has moved the map with their fingers since it last went somewhere by itself. */
    var byHand = false
        private set
    private var pending: (() -> Unit)? = null
    private val flying = Play()

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val background = Paint().apply { color = look.land }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12.5f * density
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val names = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13 * density
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        strokeWidth = 3.5f * density
        strokeJoin = Paint.Join.ROUND
    }
    private val dash = DashPathEffect(floatArrayOf(0.1f, 8 * density), 0f)
    private val path = Path()
    private val source = Rect()
    private val target = RectF()
    private val small = RectF()

    init {
        contentDescription = context.getString(R.string.map)
    }

    /** Draw everything again, for example after the offline map was added. */
    fun reload() {
        tiles.clear()
        invalidate()
    }

    // ------------------------------------------------------------ what is on the map

    fun show(new: Scene) {
        val old = scene
        scene = new
        marked = new.markers.mapTo(HashSet()) { it.point }
        val same = new.key == old.key
        // Markers that stay are left alone. If none do, the old ones fade out and the new ones in.
        val others = old.markers.none { o -> new.markers.any { it.point == o.point } }
        if (!same) {
            chosen = -1
            stress = 0f
        }
        val leftovers = Scene(old.key, if (same) emptyList() else old.tracks, if (others) old.markers else emptyList())
        if (leftovers.tracks.isNotEmpty() || leftovers.markers.isNotEmpty()) {
            before = leftovers
            beforeDrawn = drawn
            leaving.start(120, curve = Pace.EVEN, then = { before = null }) { beforeAlpha = 1 - it; invalidate() }
        }
        if (!same && new.tracks.isNotEmpty()) {
            if (Pace.moving) drawn = 0f
            drawing.start(Pace.DRAW, 220, { easeBoth(it.toDouble()).toFloat() }) { drawn = it; invalidate() }
        }
        if (others && new.markers.isNotEmpty()) {
            if (Pace.moving) markersAlpha = 0f
            arriving.start(300, 150) { markersAlpha = it; invalidate() }
        }
        if (new.goal != null && new.goal != old.goal) {
            if (Pace.moving) pinDrop = 0f
            dropping.start(320, 120) { pinDrop = it; invalidate() }
        }
        invalidate()
    }

    /** Lets one track stand out, or none if [index] is -1. */
    fun stress(index: Int) {
        val from = if (chosen < 0) 0f else stress
        if (index >= 0) {
            chosen = index
            stressing.start(200) { stress = from + (1 - from) * it; invalidate() }
        } else stressing.start(200, then = { chosen = -1 }) { stress = from * (1 - it); invalidate() }
    }

    /** A vehicle on the map, on its way from where it was seen before to where it is now. */
    private class Rolling(val marker: Marker, val fromX: Double, val fromY: Double, val trail: Trail?, val a: Double, val b: Double, val new: Boolean) {
        fun place(t: Double, put: (Double, Double) -> Unit) =
            if (trail != null) trail.at(a + (b - a) * t, put) else put(fromX + (marker.x - fromX) * t, fromY + (marker.y - fromY) * t)
    }

    private var rolling = emptyList<Rolling>()
    private var rolled = 1f
    private val roll = Play()

    /** Puts live vehicles on the map. Those with an id that is there already glide along the line to their new place. */
    fun vehicles(markers: List<Marker>) {
        val old = HashMap<String, Rolling>()
        for (r in rolling) if (r.marker.id != "") old[r.marker.id] = r
        val metre = 1 / (40_075_000.0 * 0.754) // at the latitude of Istanbul
        var moves = false
        val new = markers.map { m ->
            val last = old[m.id]
            var x = m.x
            var y = m.y
            last?.place(rolled.toDouble()) { a, b -> x = a; y = b }
            val far = hypot(m.x - x, m.y - y)
            if (last == null || far > metre) moves = true
            val trail = if (far <= metre) null else scene.tracks.map { it.trail }.firstOrNull { it.find(x, y, 60 * metre) != null && it.find(m.x, m.y, 60 * metre) != null }
            if (far > 3000 * metre) Rolling(m, m.x, m.y, null, 0.0, 0.0, false)
            else Rolling(m, x, y, trail, trail?.find(x, y, 60 * metre) ?: 0.0, trail?.find(m.x, m.y, 60 * metre) ?: 0.0, last == null)
        }
        // The same buses in the same places: whatever is under way goes on.
        if (!moves && roll.on && new.size == rolling.size) {
            invalidate()
            return
        }
        rolling = new
        if (moves) {
            if (Pace.moving) rolled = 0f
            roll.start(Pace.GLIDE, curve = { easeBoth(it.toDouble()).toFloat() }) { rolled = it; invalidate() }
        } else {
            roll.stop()
            rolled = 1f
        }
        invalidate()
    }

    /** Sends a ring out from the phone's place, to catch the eye. */
    fun ping() {
        if (Pace.moving) ringing.start(900, 350, Pace.EVEN, then = { ring = 0f }) { ring = it; invalidate() }
    }

    // ------------------------------------------------------------ where the map is

    private fun worldPx() = worldPixels(tile, zoom)
    private fun middle() = (top + height - min(panel.toDouble(), limit)) / 2
    private fun toX(x: Double) = ((x - cx) * worldPx() + width / 2.0).toFloat()
    private fun toY(y: Double) = ((y - cy) * worldPx() + middle()).toFloat()

    /** The panel has moved. Under a finger on the map, the map must not move along. */
    fun cover(height: Int, resting: Boolean) {
        if (glued) {
            val old = middle()
            panel = height
            cy += (middle() - old) / worldPx()
            if (resting) glued = false
        } else panel = height
        invalidate()
    }

    /**
     * Moves the map so that all of these points are in its free part: below [over] pixels from the top, and above
     * the panel, which is on its way to a height of [under] and pushes the map up to at most [most].
     */
    fun fit(points: List<Point>, over: Int, under: Int, most: Int, closest: Double = 16.8) {
        if (width == 0 || height == 0) {
            pending = { fit(points, over, under, most, closest) }
            return
        }
        pending = null
        val aim = if (points.isEmpty()) Camera(cx, cy, zoom) else
            cameraFor(points, Room(width, over, height - min(under, most)), tile, 42.0 * density, 76.0 * density, MIN_ZOOM, closest)
        fly(aim, over.toDouble(), most.toDouble())
    }

    private fun fly(aim: Camera, over: Double, most: Double) {
        stopMoving()
        glued = false
        byHand = false
        val start = Camera(cx, cy, zoom)
        val top0 = top
        val limit0 = limit
        if (!placed || !Pace.moving) {
            placed = true
            cx = aim.x; cy = aim.y; zoom = aim.zoom; top = over; limit = most
            invalidate()
            return
        }
        val flight = Flight(start, aim, width / tile)
        prepare(aim, over, most)
        flying.start(flight.millis, curve = Pace.EVEN) {
            val t = easeBoth(it.toDouble())
            val c = flight.at(t)
            cx = c.x; cy = c.y; zoom = c.zoom
            top = top0 + (over - top0) * t
            limit = limit0 + (most - limit0) * t
            invalidate()
        }
    }

    /** The map is held or sent somewhere else. */
    private fun stopMoving() {
        flying.stop()
        coasting.stop()
        zooming.stop()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        pending?.invoke()
    }

    // ------------------------------------------------------------ fingers

    private fun zoomTo(level: Double, x: Float, y: Float) {
        val old = worldPx()
        zoom = level.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val new = worldPx()
        cx += (x - width / 2) * (1 / old - 1 / new)
        cy += (y - middle()) * (1 / old - 1 / new)
        placed = true
        invalidate()
    }

    private val zooming = Play()
    private var push: Coasting? = null
    private var pushX = 0.0
    private var pushY = 0.0
    private var pushed = 0.0
    private val coasting = Frames { seconds ->
        val c = push ?: return@Frames false
        val old = c.gone(pushed)
        pushed += seconds
        val far = c.gone(pushed) - old
        move(-pushX * far, -pushY * far)
        c.speed(pushed) > 12 * density
    }

    private val scales = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            stopMoving()
            byHand = true
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomTo(zoom + ln(d.scaleFactor.toDouble()) / ln(2.0), d.focusX, d.focusY)
            return true
        }
    })

    private var dragging = false
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!dragging) {
                dragging = true
                placed = true
                byHand = true
                glued = onDrag?.invoke() == true
            }
            move(dx.toDouble(), dy.toDouble())
            return true
        }

        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            val speed = hypot(vx, vy).toDouble()
            if (!Pace.moving || speed < 60 * density) return true
            push = Coasting(speed)
            pushX = vx / speed
            pushY = vy / speed
            pushed = 0.0
            coasting.start()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val from = zoom
            byHand = true
            zooming.start(260) { zoomTo(from + it, e.x, e.y) }
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            fun gap(x: Double, y: Double) = hypot(toX(x) - e.x, toY(y) - e.y)
            val near = scene.markers.map { it to gap(it.x, it.y) } +
                rolling.map { r -> var d = 0f; r.place(rolled.toDouble()) { x, y -> d = gap(x, y) }; r.marker to d }
            val signs = scene.markers.filter { it.icon != null }.mapTo(HashSet()) { it.point }
            val others = ArrayList<Pair<Marker, Float>>()
            if (zoom >= STOPS) stopsInSight { if (it.point !in signs) others += it to gap(it.x, it.y) + 6 * density } // what belongs to the screen goes first
            (near + others).filter { it.first.onTap != null && it.second < 28 * density }.minByOrNull { it.second }?.first?.onTap?.invoke()
            performClick()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (scales.isInProgress) return
            onLongPress?.invoke(pointAt(cx + (e.x - width / 2) / worldPx(), cy + (e.y - middle()) / worldPx()))
        }
    })

    private fun move(dx: Double, dy: Double) {
        cx = (cx + dx / worldPx()).coerceIn(0.0, 1.0)
        cy = (cy + dy / worldPx()).coerceIn(0.0, 1.0)
        invalidate()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) { // not in onDown, which comes after onDoubleTap and would stop its zoom
            stopMoving()
            dragging = false
        }
        scales.onTouchEvent(e)
        if (!scales.isInProgress) gestures.onTouchEvent(e)
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    // ------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        canvas.drawPaint(background)
        drawTiles(canvas)
        before?.let {
            drawTracks(canvas, it, beforeDrawn, beforeAlpha)
            drawMarkers(canvas, it, 1f, beforeAlpha)
        }
        drawTracks(canvas, scene, drawn, 1f)
        drawStops(canvas)
        for (r in rolling) if (r.marker.faded) drawVehicle(canvas, r)
        drawMarkers(canvas, scene, markersAlpha, min(1f, markersAlpha * 1.5f))
        me?.let {
            val x = toX(worldX(it))
            val y = toY(worldY(it))
            val color = if (meOld) GREY else BLUE
            fill.color = color
            if (meMetres > 0) {
                fill.alpha = 34
                canvas.drawCircle(x, y, (toX(worldX(it) + meMetres / (111_195 * cos(Math.toRadians(it.lat))) / 360) - x), fill)
            }
            if (ring > 0) {
                fill.alpha = (90 * (1 - ring)).toInt()
                canvas.drawCircle(x, y, (10 + 34 * ring) * density, fill)
            }
            fill.alpha = 40
            canvas.drawCircle(x, y, 20 * density, fill)
            heading?.takeIf { !meOld }?.let { h -> // like the light of a torch
                val r = BEAM * density
                canvas.save()
                canvas.translate(x, y)
                canvas.rotate(h)
                canvas.drawArc(-r, -r, r, r, -90 - BEAM_WIDTH / 2, BEAM_WIDTH, true, beam)
                canvas.restore()
            }
            fill.color = Color.WHITE
            canvas.drawCircle(x, y, 9 * density, fill)
            fill.color = color
            canvas.drawCircle(x, y, 6.5f * density, fill)
        }
        scene.goal?.let { drawPin(canvas, toX(worldX(it)), toY(worldY(it))) }
        for (r in rolling) if (!r.marker.faded) drawVehicle(canvas, r)
    }

    /** Calls [each] for all tiles of a level that are in sight. */
    private inline fun inSight(z: Int, cx: Double, cy: Double, zoom: Double, middle: Double, each: (x: Int, y: Int, left: Double, top: Double, size: Double) -> Unit) {
        val count = 1 shl z
        val size = worldPixels(tile, zoom) / count
        val left = cx * count - width / 2 / size
        val top = cy * count - middle / size
        for (ty in floor(top).toInt()..floor(top + height / size).toInt()) for (tx in floor(left).toInt()..floor(left + width / size).toInt()) {
            if (tx in 0 until count && ty in 0 until count) each(tx, ty, (tx - left) * size, (ty - top) * size, size)
        }
    }

    private fun level(zoom: Double) = floor(zoom + 0.5).toInt().coerceIn(0, MAX_ZOOM.toInt())

    /** Asks for the tiles at the end of a flight, and not for those that it only passes. */
    private fun prepare(aim: Camera, over: Double, most: Double) {
        val z = level(aim.zoom)
        val middle = (over + height - min(panel.toDouble(), most)) / 2
        inSight(z, aim.x, aim.y, aim.zoom, middle) { x, y, _, _, _ -> tiles.get(z, x, y, load = true) }
        overview(z, aim.x, aim.y, aim.zoom, middle)
    }

    /** Asks for a few coarse tiles, so that there is something to show right away. What is asked for last comes first. */
    private fun overview(z: Int, cx: Double, cy: Double, zoom: Double, middle: Double) {
        if (z > OVERVIEW) inSight(z - OVERVIEW, cx, cy, zoom, middle) { x, y, _, _, _ -> tiles.get(z - OVERVIEW, x, y, load = true, plain = true) }
    }

    private fun drawTiles(canvas: Canvas) {
        val z = level(zoom)
        val load = !flying.on
        val now = SystemClock.uptimeMillis()
        var young = false
        inSight(z, cx, cy, zoom, middle()) { tx, ty, left, top, size ->
            target.set(left.toFloat(), top.toFloat(), (left + size).toFloat(), (top + size).toFloat())
            val own = tiles.get(z, tx, ty, load)
            val age = if (own == null) 0f else if (Pace.moving) ((now - own.born) / FADE).coerceIn(0f, 1f) else 1f
            if (age < 1) {
                if (own != null) young = true
                drawStandIn(canvas, z, tx, ty)
            }
            if (own != null) {
                bitmapPaint.alpha = (255 * age).toInt()
                canvas.drawBitmap(own.bitmap, null, target, bitmapPaint)
                bitmapPaint.alpha = 255
            }
        }
        if (load) overview(z, cx, cy, zoom, middle())
        if (young) postInvalidateOnAnimation()
    }

    /** Until a tile arrives: the matching part of a coarser one, and over it whatever there is of finer ones. */
    private fun drawStandIn(canvas: Canvas, z: Int, tx: Int, ty: Int) {
        for (up in 1..min(6, z)) {
            fun old(plain: Boolean) = tiles.get(z - up, tx shr up, ty shr up, load = false, plain)
            val bitmap = (if (up == 1) old(false) ?: old(true) else old(true) ?: old(false))?.bitmap ?: continue
            val part = max(1, bitmap.width shr up)
            val px = (tx and ((1 shl up) - 1)) * part
            val py = (ty and ((1 shl up) - 1)) * part
            source.set(px, py, px + part, py + part)
            canvas.drawBitmap(bitmap, source, target, bitmapPaint)
            break
        }
        val left = target.left
        val top = target.top
        val size = target.width() / 2
        if (z < MAX_ZOOM) for (y in 0..1) for (x in 0..1) {
            val bitmap = tiles.get(z + 1, tx * 2 + x, ty * 2 + y, load = false)?.bitmap ?: continue
            small.set(left + x * size, top + y * size, left + (x + 1) * size, top + (y + 1) * size)
            canvas.drawBitmap(bitmap, null, small, bitmapPaint)
        }
    }

    /** Draws the tracks of a scene one after the other, up to a [part] of their whole length. */
    private fun drawTracks(canvas: Canvas, s: Scene, part: Float, alpha: Float) {
        var left = s.tracks.sumOf { it.trail.length } * part
        val ends = ArrayList<Pair<Int, Boolean>>() // which tracks have begun, and whether they are complete
        s.tracks.forEachIndexed { i, t ->
            if (left <= 0 && part < 1 || t.trail.x.size < 2) return@forEachIndexed
            val whole = left >= t.trail.length * 0.9999
            trace(t.trail, if (whole) Double.MAX_VALUE else left)
            left -= t.trail.length
            val a = (255 * alpha * strength(s, i)).toInt()
            if (t.dashed) {
                stroke.pathEffect = dash
                stroke.color = t.color
                stroke.alpha = a
                stroke.strokeWidth = 5 * density
                canvas.drawPath(path, stroke)
                stroke.pathEffect = null
            } else {
                stroke.color = look.edge
                stroke.alpha = a
                stroke.strokeWidth = 9 * density
                canvas.drawPath(path, stroke)
                stroke.color = t.color
                stroke.alpha = a
                stroke.strokeWidth = 5.5f * density
                canvas.drawPath(path, stroke)
                ends += i to whole
            }
        }
        if (s.key == null) return
        for ((i, whole) in ends) {
            val t = s.tracks[i]
            val a = (255 * alpha * strength(s, i)).toInt()
            drawRing(canvas, toX(t.trail.x.first()), toY(t.trail.y.first()), t.color, a)
            if (whole) drawRing(canvas, toX(t.trail.x.last()), toY(t.trail.y.last()), t.color, a)
        }
    }

    private fun strength(s: Scene, i: Int) = if (s === scene && chosen >= 0 && i != chosen) 1 - 0.7f * stress else 1f

    /** Puts a line into [path], up to a distance along it. */
    private fun trace(t: Trail, until: Double) {
        path.rewind()
        path.moveTo(toX(t.x[0]), toY(t.y[0]))
        for (i in 1 until t.x.size) {
            if (t.along[i] > until) {
                t.at(until) { x, y -> path.lineTo(toX(x), toY(y)) }
                return
            }
            path.lineTo(toX(t.x[i]), toY(t.y[i]))
        }
    }

    private fun drawRing(canvas: Canvas, x: Float, y: Float, color: Int, alpha: Int, radius: Float = 6.5f) {
        fill.color = color
        fill.alpha = alpha
        canvas.drawCircle(x, y, radius * density, fill)
        fill.color = Color.WHITE
        fill.alpha = alpha
        canvas.drawCircle(x, y, radius * 0.55f * density, fill)
    }

    private fun away(x: Float, y: Float) = x < -200 || y < -200 || x > width + 200 || y > height + 200

    /** Rings, and the signs of stops with their names where there is room for them. New ones grow to their full [size]. */
    private inline fun stopsInSight(each: (Marker) -> Unit) {
        val across = width / 2 / worldPx()
        val middle = middle()
        val up = middle / worldPx()
        val down = (height - middle) / worldPx()
        for (y in cell(cy - up)..cell(cy + down)) for (x in cell(cx - across)..cell(cx + across)) stops[key(x, y)]?.forEach(each)
    }

    /** All stops in sight, smaller than those that the open screen is about. */
    private fun drawStops(canvas: Canvas) {
        val near = (zoom - STOPS).toFloat()
        if (near <= 0 || stops.isEmpty()) return
        val alpha = (230 * min(1f, near / 0.4f)).toInt()
        val r = (6.5f + 1.7f * near).coerceAtMost(10f) * density
        val half = (r * 0.68f).toInt()
        stopsInSight { m ->
            if (m.point in marked) return@stopsInSight
            val x = toX(m.x)
            val y = toY(m.y)
            fill.color = look.edge
            fill.alpha = alpha
            canvas.drawCircle(x, y, r + 1.2f * density, fill)
            fill.color = m.color
            fill.alpha = alpha
            canvas.drawCircle(x, y, r, fill)
            m.icon?.run {
                setBounds(x.toInt() - half, y.toInt() - half, x.toInt() + half, y.toInt() + half)
                this.alpha = alpha
                draw(canvas)
            }
        }
    }

    private fun drawMarkers(canvas: Canvas, s: Scene, size: Float, alpha: Float) {
        val (rings, signs) = s.markers.partition { it.icon == null }
        val solid = (255 * alpha).toInt()
        for (m in rings) {
            val x = toX(m.x)
            val y = toY(m.y)
            if (!away(x, y)) drawRing(canvas, x, y, m.color, solid, if (m.small) (3 + (zoom - 12.5).toFloat()).coerceIn(3f, 4.5f) else 7.5f)
        }
        for (m in signs) {
            val x = toX(m.x)
            val y = toY(m.y)
            if (away(x, y)) continue
            val r = (if (m.big) 16.5f else 13f) * density * size
            fill.color = look.edge
            fill.alpha = solid
            canvas.drawCircle(x, y, r + 2 * density, fill)
            fill.color = m.color
            fill.alpha = solid
            canvas.drawCircle(x, y, r, fill)
            val half = (r * 0.65f).toInt()
            m.icon!!.setBounds(x.toInt() - half, y.toInt() - half, x.toInt() + half, y.toInt() + half)
            m.icon.alpha = solid
            m.icon.draw(canvas)
        }
        if (signs.isEmpty() || zoom < NAMES || size < 0.6f) return
        fun around(m: Marker, r: Float) = RectF(toX(m.x) - r, toY(m.y) - r, toX(m.x) + r, toY(m.y) + r)
        val taken = signs.mapTo(ArrayList()) { around(it, 17 * density) }
        scene.goal?.let { taken += RectF(toX(worldX(it)) - 16 * density, toY(worldY(it)) - 38 * density, toX(worldX(it)) + 16 * density, toY(worldY(it))) }
        val written = HashSet<String>()
        for (m in signs.sortedByDescending { it.big }) {
            if (m.name == "" || m.name in written) continue
            val w = names.measureText(m.name)
            val x = toX(m.x)
            val y = toY(m.y)
            val off = (if (m.big) 24 else 20) * density
            val spot = listOf(x + off to y + 5 * density, x - off - w to y + 5 * density, x - w / 2 to y + off + 12 * density, x - w / 2 to y - off - 3 * density)
                .map { (a, b) -> RectF(a, b - 12 * density, a + w, b + 4 * density) }
                .firstOrNull { r -> r.left > 8 * density && r.right < width - 8 * density && taken.none { RectF.intersects(it, r) } } ?: continue
            written += m.name
            taken += spot
            write(canvas, m.name, spot.left, spot.bottom - 4 * density, names, look.ink, (solid * (size - 0.6f) / 0.4f).toInt())
        }
    }

    /** Text with an edge in the colour of the land, so that it can be read over streets. */
    private fun write(canvas: Canvas, words: String, x: Float, y: Float, paint: Paint, color: Int, alpha: Int) {
        paint.style = Paint.Style.STROKE
        paint.color = look.land
        paint.alpha = alpha
        canvas.drawText(words, x, y, paint)
        paint.style = Paint.Style.FILL
        paint.color = color
        paint.alpha = alpha
        canvas.drawText(words, x, y, paint)
    }

    private fun drawVehicle(canvas: Canvas, r: Rolling) {
        var x = 0f
        var y = 0f
        r.place(rolled.toDouble()) { a, b -> x = toX(a); y = toY(b) }
        if (away(x, y)) return
        val m = r.marker
        val room = if (m.icon == null) 0f else 17 * density
        val half = (text.measureText(m.label) + room) / 2 + 7 * density
        val alpha = (255 * (if (m.faded) 0.5f else 1f) * (if (r.new) min(1f, rolled * 4) else 1f)).toInt()
        target.set(x - half - 1.5f * density, y - 13 * density, x + half + 1.5f * density, y + 13 * density)
        val layer = if (alpha < 255) canvas.saveLayerAlpha(target, alpha) else -1
        fill.color = look.edge
        canvas.drawRoundRect(target, 13 * density, 13 * density, fill)
        target.inset(1.5f * density, 1.5f * density)
        fill.color = m.color
        canvas.drawRoundRect(target, 11.5f * density, 11.5f * density, fill)
        text.color = m.ink
        m.icon?.run {
            val left = (x - half + 6 * density).toInt()
            val size = (15 * density).toInt()
            setBounds(left, (y - size / 2f).toInt(), left + size, (y - size / 2f).toInt() + size)
            draw(canvas)
        }
        canvas.drawText(m.label, x - half + room + 7 * density, y + 4.5f * density, text)
        if (layer >= 0) canvas.restoreToCount(layer)
    }

    private val pin = context.getDrawable(R.drawable.place)!!.mutate()

    /** The tip of the pin is at the given place. In the picture of 24 by 24, the tip is at 12, 22 and the hole at 12, 9. */
    private fun drawPin(canvas: Canvas, x: Float, y: Float) {
        val unit = 38 * density / 24
        val hole = y - 13 * unit - (1 - pinDrop) * 26 * density
        val alpha = (255 * min(1f, pinDrop * 2)).toInt()
        fun draw(color: Int, unit: Float) {
            pin.setTint(color)
            pin.alpha = alpha
            pin.setBounds((x - 12 * unit).toInt(), (hole - 9 * unit).toInt(), (x + 12 * unit).toInt(), (hole + 15 * unit).toInt())
            pin.draw(canvas)
        }
        draw(look.edge, unit * 1.2f)
        fill.color = Color.WHITE
        fill.alpha = alpha
        canvas.drawCircle(x, hole, 4 * unit, fill)
        draw(look.pin, unit)
    }

    /** The colours of what is drawn over the tiles. They belong to the map, which can be dark while the rest of the app is light. */
    private class Look(val land: Int, val edge: Int, val ink: Int, val pin: Int) {
        companion object {
            val LIGHT = Look(OfflineMap.LAND, Color.WHITE, rgb(0x14212B), rgb(0x0A6480))
            val DARK = Look(OfflineMap.LAND_DARK, rgb(0x0B1217), rgb(0xEAF0F3), rgb(0x6CC5E0))
            private fun rgb(v: Int) = v or (0xFF shl 24)
        }
    }

    companion object {
        private val START = Point(41.02, 29.0)
        private const val MIN_ZOOM = 8.0
        private const val MAX_ZOOM = 18.0

        /** How far the light reaches that shows where the phone points, and how wide it is in degrees. */
        private const val BEAM = 58f
        private const val BEAM_WIDTH = 56f

        /** From this level on, the signs of stops have their names. */
        private const val NAMES = 15.4

        /** From this level on, all stops are on the map. */
        private const val STOPS = 14.9

        /** The stops are kept in cells as large as the tiles of this level. */
        private const val CELLS = 32768

        private fun cell(world: Double) = floor(world * CELLS).toInt()
        private fun key(x: Int, y: Int) = (x.toLong() shl 32) or y.toLong()

        /** Sorts stops into cells for [background]. This takes a moment, so it is not for the main thread. */
        fun sorted(stops: List<Marker>): Map<Long, List<Marker>> = stops.groupBy { key(cell(it.x), cell(it.y)) }

        /** How many levels lie between the tiles and their overview. */
        private const val OVERVIEW = 3

        /** Milliseconds in which a tile appears. */
        private const val FADE = 160f
        val BLUE = Color.rgb(0x1A, 0x73, 0xE8)
        val GREY = 0xFF7A868F.toInt()
    }
}
