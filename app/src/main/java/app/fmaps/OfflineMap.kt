package app.fmaps

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import org.mapsforge.core.model.Tile
import org.mapsforge.map.android.graphics.AndroidGraphicFactory
import org.mapsforge.map.android.rendertheme.AssetsRenderTheme
import org.mapsforge.map.layer.labels.MapDataStoreLabelStore
import org.mapsforge.map.layer.renderer.DatabaseRenderer
import org.mapsforge.map.layer.renderer.RendererJob
import org.mapsforge.map.model.DisplayModel
import org.mapsforge.map.reader.MapFile
import org.mapsforge.map.rendertheme.rule.RenderThemeFuture
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.tan

/** The map of central Istanbul that can be kept on the phone: its download, and drawing tiles from it. */
class OfflineMap private constructor(private val context: Context) {
    private val file = File(context.filesDir, "istanbul.map")
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private var source: Source? = null

    /** Called on the main thread when the map or the download changes. */
    var onChange: ((mapChanged: Boolean) -> Unit)? = null

    /** Percent done, or null when nothing is being downloaded. */
    @Volatile var progress: Int? = null
        private set
    var failed = false
        private set

    val installed get() = file.exists()
    val sizeMb get() = file.length() / 1_000_000

    /** When OpenStreetMap's data was taken for this map, or null if the map cannot be read. */
    fun date(): LocalDate? = synchronized(lock) { open() }?.let {
        Instant.ofEpochMilli(it.map.mapFileInfo.mapDate).atZone(ZoneId.of("Europe/Istanbul")).toLocalDate()
    }

    fun download() {
        if (progress != null) return
        progress = 0
        failed = false
        onChange?.invoke(false)
        Thread {
            val part = File(context.filesDir, "istanbul.part")
            val result = runCatching {
                fetch(part)
                MapFile(part).close() // refuses a file that is not a map
                synchronized(lock) {
                    close()
                    check(part.renameTo(file)) { "could not save the map" }
                }
            }
            part.delete()
            main.post {
                progress = null
                failed = result.isFailure
                onChange?.invoke(result.isSuccess)
            }
        }.start()
    }

    fun delete() {
        synchronized(lock) {
            close()
            file.delete()
        }
        failed = false
        onChange?.invoke(true)
    }

    /** Unpacks the map while it comes in, and compares it with the checksum that comes before it. */
    private fun fetch(part: File) {
        val c = URL(ADDRESS).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", USER_AGENT)
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        try {
            check(c.responseCode == 200) { "HTTP ${c.responseCode}" }
            val total = c.contentLengthLong
            val zip = ZipInputStream(Counted(c.inputStream) { done -> if (total > 0) report((done * 100 / total).toInt()) })
            var expected = ""
            while (true) {
                val entry = zip.nextEntry ?: error("no map in the download")
                if (entry.name.endsWith("CHECKSUM.txt")) expected = zip.readBytes().decodeToString()
                if (!entry.name.endsWith(".map")) continue
                val sum = MessageDigest.getInstance("MD5")
                part.outputStream().use { DigestInputStream(zip, sum).copyTo(it) }
                val found = sum.digest().joinToString("") { "%02x".format(it) }
                check(expected.isEmpty() || found in expected.lowercase()) { "the download is damaged" }
                return
            }
        } finally {
            c.disconnect()
        }
    }

    private fun report(percent: Int) {
        if (percent == progress) return
        progress = percent
        main.post { if (progress != null) onChange?.invoke(false) }
    }

    private class Counted(input: InputStream, val report: (Long) -> Unit) : FilterInputStream(input) {
        private var done = 0L
        override fun read(): Int = super.read().also { if (it >= 0) report(++done) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
            if (it > 0) {
                done += it
                report(done)
            }
        }
    }

    // ------------------------------------------------------------ drawing

    /** [plain] draws without names. */
    private class Source(val map: MapFile, val renderer: DatabaseRenderer, val plain: DatabaseRenderer, val theme: RenderThemeFuture, val display: DisplayModel, val dark: Boolean)

    /** Opens the map to be drawn in light or [dark] colours. If nobody cares which, it stays as it is. */
    private fun open(dark: Boolean? = null): Source? {
        source?.let { if (dark == null || it.dark == dark) return it }
        close()
        if (!file.exists()) return null
        return runCatching {
            AndroidGraphicFactory.createInstance(context)
            val density = context.resources.displayMetrics.density
            DisplayModel.setDeviceScaleFactor(density)
            val display = DisplayModel().apply { setFixedTileSize((256 * density / 16).toInt() * 16) }
            val factory = AndroidGraphicFactory.INSTANCE
            val map = MapFile(file)
            val theme = RenderThemeFuture(factory, AssetsRenderTheme(context.assets, "", if (dark == true) "quiet-dark.xml" else "quiet-light.xml"), display).apply { run() }
            val labels = MapDataStoreLabelStore(map, theme, 1f, display, factory)
            Source(map, DatabaseRenderer(map, factory, null, labels, true, false, null), DatabaseRenderer(map, factory, null, null, false, false, null), theme, display, dark == true)
        }.getOrNull().also { source = it }
    }

    private fun close() {
        source?.map?.close()
        source = null
    }

    /** Whether the last tile came out well, so that the map can say what it shows. */
    @Volatile var working = false
        private set

    /** How much of a tile this map covers. */
    enum class Cover { NONE, PART, ALL }

    fun cover(z: Int, x: Int, y: Int): Cover = synchronized(lock) {
        val s = open() ?: return Cover.NONE
        val box = Tile(x, y, z.toByte(), s.display.tileSize).boundingBox
        val area = s.map.boundingBox()
        when {
            z < MIN_ZOOM || !box.intersects(area) -> Cover.NONE
            box.minLatitude >= area.minLatitude && box.maxLatitude <= area.maxLatitude &&
                box.minLongitude >= area.minLongitude && box.maxLongitude <= area.maxLongitude -> Cover.ALL
            else -> Cover.PART
        }
    }

    /** Draws one tile. Where the map ends, [around] shows instead: the online tile, if there is one. A [plain] one has no names. */
    fun tile(z: Int, x: Int, y: Int, around: Bitmap?, dark: Boolean, plain: Boolean): Bitmap? = synchronized(lock) {
        val s = open(dark) ?: return null
        val tile = Tile(x, y, z.toByte(), s.display.tileSize)
        val drawn = (if (plain) s.plain else s.renderer).executeJob(RendererJob(tile, s.map, s.theme, s.display, 1f, true, false))
        working = drawn != null
        if (drawn == null) return null
        val size = s.display.tileSize
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        val area = s.map.boundingBox().getPositionRelativeToTile(tile)
        Canvas(out).apply {
            drawColor(if (dark) NOTHING_DARK else NOTHING)
            if (around != null) drawBitmap(around, null, Rect(0, 0, size, size), Paint(Paint.FILTER_BITMAP_FLAG))
            clipRect(area.left.toFloat(), area.top.toFloat(), area.right.toFloat(), area.bottom.toFloat())
            drawColor(if (dark) LAND_DARK else LAND)
            seaPaint.color = if (dark) SEA_DARK else SEA
            drawPath(sea.over(z, x, y, size), seaPaint)
            drawBitmap(AndroidGraphicFactory.getBitmap(drawn), 0f, 0f, null)
        }
        drawn.decrementRefCount() // lets the library use its picture again
        out
    }

    private val sea by lazy { Sea(context.assets.open("sea.bin").use { it.readBytes() }) }
    private val seaPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** The outlines written by tools/sea.py: the map itself has coastlines, but no water between them. */
    private class Sea(data: ByteArray) {
        /** x and y in turn, from 0 to 1 across the whole web map. */
        private val rings: List<DoubleArray>

        init {
            val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            require(b.int == 0x41455346 && b.int == 1) { "not a sea file" }
            val count = b.int
            val south = b.double
            val west = b.double
            val north = b.double
            val east = b.double
            fun part() = (b.short.toInt() and 0xFFFF) / 65535.0
            rings = List(count) {
                val ring = DoubleArray(b.int * 2)
                for (i in ring.indices step 2) {
                    val lat = (south + part() * (north - south)) * PI / 180
                    ring[i] = (west + part() * (east - west) + 180) / 360
                    ring[i + 1] = (1 - ln(tan(lat) + 1 / cos(lat)) / PI) / 2
                }
                ring
            }
        }

        fun over(z: Int, x: Int, y: Int, size: Int) = Path().apply {
            fillType = Path.FillType.EVEN_ODD
            val scale = (1 shl z).toDouble()
            for (r in rings) {
                for (i in r.indices step 2) {
                    val px = ((r[i] * scale - x) * size).toFloat()
                    val py = ((r[i + 1] * scale - y) * size).toFloat()
                    if (i == 0) moveTo(px, py) else lineTo(px, py)
                }
                close()
            }
        }
    }

    companion object {
        /** Further out, the covered area is only a small part of the screen. */
        private const val MIN_ZOOM = 10

        // The same colours as in assets/quiet-light.xml and quiet-dark.xml.
        private val NOTHING = Color.rgb(0xE0, 0xE4, 0xE3)
        private val NOTHING_DARK = Color.rgb(0x12, 0x1A, 0x20)
        val LAND = Color.rgb(0xED, 0xF0, 0xEE)
        val LAND_DARK = Color.rgb(0x18, 0x22, 0x2A)
        private val SEA = Color.rgb(0xB9, 0xD6, 0xE4)
        private val SEA_DARK = Color.rgb(0x0C, 0x28, 0x38)
        const val DOWNLOAD_MB = 26
        const val USER_AGENT = "f-maps/1.0 (personal Android app)"
        private const val ADDRESS = "https://download.bbbike.org/osm/bbbike/Istanbul/Istanbul.osm.mapsforge-osm.zip"

        @Volatile private var only: OfflineMap? = null

        /** One for the whole app, so that a download survives when the screen is rebuilt. */
        fun get(context: Context): OfflineMap =
            only ?: synchronized(this) { only ?: OfflineMap(context.applicationContext).also { only = it } }
    }
}
