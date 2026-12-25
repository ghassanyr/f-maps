package app.fmaps

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import app.fmaps.core.Point
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

/** A small OpenStreetMap view: draggable tiles with lines and markers on top. */
class MapView(context: Context) : View(context) {
    class Track(val points: List<Point>, val color: Int, val dashed: Boolean = false)

    /** A ring, or a sign if it has a [label], which is written in [ink]. A [faded] one stands behind the others. */
    class Marker(
        val point: Point, val color: Int, val label: String = "", val small: Boolean = false, val icon: Drawable? = null,
        val ink: Int = Color.WHITE, val faded: Boolean = false, val onTap: (() -> Unit)? = null,
    )

    var tracks: List<Track> = emptyList()
        set(v) { field = v; invalidate() }
    var markers: List<Marker> = emptyList()
        set(v) { field = v; invalidate() }
    var vehicles: List<Marker> = emptyList()
        set(v) { field = v; invalidate() }

    /** Where the journey ends. */
    var goal: Point? = null
        set(v) { field = v; invalidate() }
    var me: Point? = null
        set(v) { field = v; invalidate() }
    var onLongPress: ((Point) -> Unit)? = null

    /** Shows the same tiles in dark colours. */
    var dark = false
        set(v) {
            field = v
            val filter = if (v) DARK else null
            bitmapPaint.colorFilter = filter
            background.colorFilter = filter
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val tiles = Tiles(File(context.cacheDir, "tiles"), OfflineMap.get(context)) { postInvalidate() }

    // The centre in world units (0 to 1 across the whole web map) and the zoom level.
    private var cx = 0.0
    private var cy = 0.0
    private var zoom = 11.0
    private var pendingFit: List<Point>? = null

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val background = Paint().apply { color = Color.rgb(0xE6, 0xE4, 0xDF) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12 * density
        isFakeBoldText = true
    }
    private val dash = DashPathEffect(floatArrayOf(2 * density, 8 * density), 0f)
    private val path = Path()
    private val source = Rect()
    private val target = RectF()

    private val scroller = OverScroller(context)
    private var flingX = 0
    private var flingY = 0

    init {
        centre(Point(41.02, 29.0), 11.0)
        contentDescription = context.getString(R.string.map)
    }

    /** Draw everything again, for example after the offline map was added. */
    fun reload() {
        tiles.clear()
        invalidate()
    }

    private fun worldPx() = 256.0 * density * 2.0.pow(zoom)
    private fun worldX(p: Point) = (p.lon + 180) / 360
    private fun worldY(p: Point) = (1 - ln(tan(p.lat * PI / 180) + 1 / cos(p.lat * PI / 180)) / PI) / 2
    private fun screenX(p: Point) = ((worldX(p) - cx) * worldPx() + width / 2).toFloat()
    private fun screenY(p: Point) = ((worldY(p) - cy) * worldPx() + height / 2).toFloat()
    private fun pointAt(x: Float, y: Float): Point {
        val wx = cx + (x - width / 2) / worldPx()
        val wy = cy + (y - height / 2) / worldPx()
        return Point(atan(sinh(PI * (1 - 2 * wy))) * 180 / PI, wx * 360 - 180)
    }

    fun centre(p: Point, level: Double = max(zoom, 15.0)) {
        pendingFit = null
        scroller.forceFinished(true)
        cx = worldX(p)
        cy = worldY(p)
        zoom = level
        invalidate()
    }

    /** Show all of these points. */
    fun fit(points: List<Point>) {
        if (points.isEmpty()) return
        if (width == 0 || height == 0) {
            pendingFit = points
            return
        }
        pendingFit = null
        scroller.forceFinished(true)
        val x0 = points.minOf(::worldX)
        val x1 = points.maxOf(::worldX)
        val y0 = points.minOf(::worldY)
        val y1 = points.maxOf(::worldY)
        val margin = 36 * density
        val sx = (width - 2 * margin) / max(x1 - x0, 1e-9)
        val covered = coveredTop()
        val sy = (height - 2 * margin - covered) / max(y1 - y0, 1e-9)
        zoom = (ln(min(sx, sy) / (256 * density)) / ln(2.0)).coerceIn(MIN_ZOOM, 16.0)
        cx = (x0 + x1) / 2
        cy = (y0 + y1) / 2 - covered / 2 / worldPx()
        invalidate()
    }

    /** How much of the map lies under the status bar. Before Android 15 it begins below the bar. */
    private fun coveredTop(): Int {
        val bar = rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: 0
        val place = IntArray(2).also(::getLocationInWindow)
        return max(0, bar - place[1])
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        pendingFit?.let(::fit)
    }

    private fun zoomBy(factor: Double, x: Float, y: Float) {
        val before = worldPx()
        zoom = (zoom + ln(factor) / ln(2.0)).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val after = worldPx()
        cx += (x - width / 2) * (1 / before - 1 / after)
        cy += (y - height / 2) * (1 / before - 1 / after)
        invalidate()
    }

    private val scales = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomBy(d.scaleFactor.toDouble(), d.focusX, d.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            move(dx, dy)
            return true
        }

        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            flingX = 0
            flingY = 0
            scroller.fling(0, 0, -vx.toInt(), -vy.toInt(), -20000, 20000, -20000, 20000)
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomBy(2.0, e.x, e.y)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val hit = (vehicles + markers).filter { it.onTap != null }
                .map { it to hypot(screenX(it.point) - e.x, screenY(it.point) - e.y) }
                .filter { it.second < 28 * density }.minByOrNull { it.second }
            hit?.first?.onTap?.invoke()
            performClick()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (!scales.isInProgress) onLongPress?.invoke(pointAt(e.x, e.y))
        }
    })

    private fun move(dx: Float, dy: Float) {
        cx = (cx + dx / worldPx()).coerceIn(0.0, 1.0)
        cy = (cy + dy / worldPx()).coerceIn(0.0, 1.0)
        invalidate()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scales.onTouchEvent(e)
        if (!scales.isInProgress) gestures.onTouchEvent(e)
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            move((scroller.currX - flingX).toFloat(), (scroller.currY - flingY).toFloat())
            flingX = scroller.currX
            flingY = scroller.currY
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawPaint(background)
        drawTiles(canvas)
        for (t in tracks) drawTrack(canvas, t)
        for (m in vehicles) if (m.faded) drawMarker(canvas, m)
        for (m in markers) drawMarker(canvas, m)
        for (m in vehicles) if (!m.faded) drawMarker(canvas, m)
        me?.let {
            fill.color = Color.WHITE
            canvas.drawCircle(screenX(it), screenY(it), 9 * density, fill)
            fill.color = Color.rgb(0x1A, 0x73, 0xE8)
            canvas.drawCircle(screenX(it), screenY(it), 6.5f * density, fill)
        }
        goal?.let { drawPin(canvas, screenX(it), screenY(it)) }
        drawCredit(canvas)
    }

    private fun drawTiles(canvas: Canvas) {
        val z = floor(zoom + 0.35).toInt().coerceIn(0, MAX_ZOOM.toInt())
        val count = 1 shl z
        val size = worldPx() / count
        val left = cx * count - width / 2 / size
        val top = cy * count - height / 2 / size
        for (ty in floor(top).toInt()..floor(top + height / size).toInt()) {
            for (tx in floor(left).toInt()..floor(left + width / size).toInt()) {
                if (tx !in 0 until count || ty !in 0 until count) continue
                target.set(
                    ((tx - left) * size).toFloat(), ((ty - top) * size).toFloat(),
                    ((tx + 1 - left) * size).toFloat(), ((ty + 1 - top) * size).toFloat(),
                )
                // Until a tile arrives, show the matching part of a coarser one.
                for (up in 0..min(4, z)) {
                    val bitmap = tiles.get(z - up, tx shr up, ty shr up, load = up == 0) ?: continue
                    val part = bitmap.width shr up
                    val px = (tx and ((1 shl up) - 1)) * part
                    val py = (ty and ((1 shl up) - 1)) * part
                    source.set(px, py, px + part, py + part)
                    canvas.drawBitmap(bitmap, source, target, bitmapPaint)
                    break
                }
            }
        }
    }

    private fun drawTrack(canvas: Canvas, t: Track) {
        path.rewind()
        t.points.forEachIndexed { i, p ->
            if (i == 0) path.moveTo(screenX(p), screenY(p)) else path.lineTo(screenX(p), screenY(p))
        }
        stroke.pathEffect = null
        if (!t.dashed) {
            stroke.color = Color.WHITE
            stroke.strokeWidth = 8 * density
            canvas.drawPath(path, stroke)
        } else {
            stroke.pathEffect = dash
        }
        stroke.color = t.color
        stroke.strokeWidth = 5 * density
        canvas.drawPath(path, stroke)
    }

    private fun drawMarker(canvas: Canvas, m: Marker) {
        val x = screenX(m.point)
        val y = screenY(m.point)
        if (x < -200 || y < -200 || x > width + 200 || y > height + 200) return
        if (m.label.isEmpty()) {
            val r = (if (m.small) 3.5f else 7f) * density
            fill.color = m.color
            canvas.drawCircle(x, y, r + 1.5f * density, fill)
            fill.color = Color.WHITE
            canvas.drawCircle(x, y, r - 0.5f * density, fill)
            return
        }
        val room = if (m.icon == null) 0f else 16 * density
        val half = (text.measureText(m.label) + room) / 2 + 7 * density
        target.set(x - half, y - 11 * density, x + half, y + 11 * density)
        val layer = if (m.faded) canvas.saveLayerAlpha(target, 130) else -1
        fill.color = Color.WHITE
        canvas.drawRoundRect(target, 11 * density, 11 * density, fill)
        target.inset(1.5f * density, 1.5f * density)
        fill.color = m.color
        canvas.drawRoundRect(target, 10 * density, 10 * density, fill)
        text.color = m.ink
        m.icon?.run {
            val left = (x - half + 6 * density).toInt()
            val size = (14 * density).toInt()
            setBounds(left, (y - size / 2f).toInt(), left + size, (y - size / 2f).toInt() + size)
            draw(canvas)
        }
        canvas.drawText(m.label, x - half + room + 7 * density, y + 4.3f * density, text)
        if (layer >= 0) canvas.restoreToCount(layer)
    }

    private val pin = context.getDrawable(R.drawable.place)!!.mutate()
    private val pinColor = context.getColor(R.color.pin)

    /** The tip of the pin is at the given place. In the picture of 24 by 24, the tip is at 12, 22 and the hole at 12, 9. */
    private fun drawPin(canvas: Canvas, x: Float, y: Float) {
        val unit = 34 * density / 24
        val hole = y - 13 * unit
        fun draw(color: Int, unit: Float) {
            pin.setTint(color)
            pin.setBounds((x - 12 * unit).toInt(), (hole - 9 * unit).toInt(), (x + 12 * unit).toInt(), (hole + 15 * unit).toInt())
            pin.draw(canvas)
        }
        draw(Color.WHITE, unit * 1.2f)
        fill.color = Color.WHITE
        canvas.drawCircle(x, hole, 4 * unit, fill)
        draw(pinColor, unit)
    }

    private val offline = OfflineMap.get(context)
    private val creditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10 * density }

    private fun drawCredit(canvas: Canvas) {
        val source = if (offline.installed && offline.working) R.string.credit_offline else R.string.credit_online
        val credit = context.getString(source)
        val w = creditPaint.measureText(credit) + 10 * density
        fill.color = if (dark) Color.argb(200, 0x10, 0x18, 0x1E) else Color.argb(200, 255, 255, 255)
        creditPaint.color = if (dark) Color.rgb(0xCC, 0xCC, 0xCC) else Color.rgb(0x33, 0x33, 0x33)
        canvas.drawRect(width - w, height - 16 * density, width.toFloat(), height.toFloat(), fill)
        canvas.drawText(credit, width - w + 5 * density, height - 4.5f * density, creditPaint)
    }

    private companion object {
        const val MIN_ZOOM = 8.0
        const val MAX_ZOOM = 18.0

        /** Turns light into dark but keeps each colour's hue: water stays blue, and main roads yellow. */
        val DARK = ColorMatrixColorFilter(ColorMatrix().apply {
            setScale(0.82f, 0.82f, 0.82f, 1f) // softer than pure black and white
            preConcat(ColorMatrix(floatArrayOf(
                0.574f, -1.430f, -0.144f, 0f, 255f,
                -0.426f, -0.430f, -0.144f, 0f, 255f,
                -0.426f, -1.430f, 0.856f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            )))
            postConcat(ColorMatrix(floatArrayOf(
                1f, 0f, 0f, 0f, 16f,
                0f, 1f, 0f, 0f, 22f,
                0f, 0f, 1f, 0f, 28f,
                0f, 0f, 0f, 1f, 0f,
            )))
        })
    }
}

/** Tiles from memory, then the offline map, then disk, then openstreetmap.org. */
private class Tiles(private val folder: File, private val offline: OfflineMap, private val onLoaded: () -> Unit) {
    private val memory = object : LruCache<Long, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }
    private val asked = HashSet<Long>()
    private val failed = HashMap<Long, Long>()
    @Volatile private var generation = 0

    // Newest request first, so that the part of the map on screen now comes before what was passed.
    private val queue = object : LinkedBlockingDeque<Runnable>() {
        override fun offer(e: Runnable) = offerFirst(e)
    }
    private val workers = ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS, queue).apply { allowCoreThreadTimeOut(true) }

    init {
        workers.execute(::prune)
    }

    fun clear() {
        generation++
        memory.evictAll()
        synchronized(asked) { failed.clear() }
    }

    fun get(z: Int, x: Int, y: Int, load: Boolean): Bitmap? {
        val key = (z.toLong() shl 48) or (x.toLong() shl 24) or y.toLong()
        memory.get(key)?.let { return it }
        if (!load) return null
        synchronized(asked) {
            val retryAt = failed[key]
            if (retryAt != null && System.currentTimeMillis() < retryAt) return null
            if (!asked.add(key)) return null
        }
        workers.execute {
            val asOf = generation
            val bitmap = runCatching { fetch(z, x, y) }.getOrNull()
            if (bitmap != null && asOf == generation) memory.put(key, bitmap)
            synchronized(asked) {
                asked -= key
                if (bitmap == null) failed[key] = System.currentTimeMillis() + 15_000 else failed -= key
            }
            if (bitmap != null) onLoaded()
        }
        return null
    }

    private fun fetch(z: Int, x: Int, y: Int): Bitmap? = when (offline.cover(z, x, y)) {
        OfflineMap.Cover.ALL -> offline.tile(z, x, y, null) ?: online(z, x, y)
        OfflineMap.Cover.PART -> online(z, x, y).let { offline.tile(z, x, y, it) ?: it }
        OfflineMap.Cover.NONE -> online(z, x, y)
    }

    private fun online(z: Int, x: Int, y: Int): Bitmap? {
        val file = File(folder, "$z-$x-$y.png")
        val fresh = file.exists() && System.currentTimeMillis() - file.lastModified() < TimeUnit.DAYS.toMillis(21)
        if (!fresh) {
            runCatching {
                val c = URL("https://tile.openstreetmap.org/$z/$x/$y.png").openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", OfflineMap.USER_AGENT)
                c.connectTimeout = 10_000
                c.readTimeout = 15_000
                try {
                    if (c.responseCode == 200) {
                        val part = File(folder, "$z-$x-$y.${System.nanoTime()}.part")
                        folder.mkdirs()
                        c.inputStream.use { i -> part.outputStream().use { i.copyTo(it) } }
                        part.renameTo(file)
                    }
                } finally {
                    c.disconnect()
                }
            }
        }
        // An outdated tile is better than none.
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        return if (file.exists()) BitmapFactory.decodeFile(file.path, options) else null
    }

    /** Keep the disk cache under 100 MB by dropping the oldest tiles. */
    private fun prune() {
        val files = folder.listFiles()?.sortedBy { it.lastModified() } ?: return
        var size = files.sumOf { it.length() }
        for (f in files) {
            if (size < 100_000_000) break
            size -= f.length()
            f.delete()
        }
    }
}
