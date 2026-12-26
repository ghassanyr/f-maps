package app.fmaps

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.SystemClock
import android.util.LruCache
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Tiles from memory, then the offline map, then disk, then openstreetmap.org. */
class Tiles(private val folder: File, private val offline: OfflineMap, private val onLoaded: () -> Unit) {
    class Tile(val bitmap: Bitmap) {
        /** When it came, to let it appear softly. */
        val born = SystemClock.uptimeMillis()
    }

    private val memory = object : LruCache<Long, Tile>(64 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Tile) = value.bitmap.byteCount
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

    /** Dark tiles are other pictures, so the old ones have to go. */
    @Volatile var dark = false
        set(v) {
            if (v == field) return
            field = v
            clear()
        }

    fun clear() {
        generation++
        memory.evictAll()
        synchronized(asked) { failed.clear() }
    }

    /** A tile, if it is there. Otherwise it is made ready, if [load]. A [plain] one has no names, which would be huge when it is enlarged. */
    fun get(z: Int, x: Int, y: Int, load: Boolean, plain: Boolean = false): Tile? {
        val key = (if (plain) 1L shl 56 else 0L) or (z.toLong() shl 48) or (x.toLong() shl 24) or y.toLong()
        memory.get(key)?.let { return it }
        if (!load) return null
        synchronized(asked) {
            val retryAt = failed[key]
            if (retryAt != null && System.currentTimeMillis() < retryAt) return null
            if (!asked.add(key)) return null
        }
        workers.execute {
            val asOf = generation
            val bitmap = runCatching { fetch(z, x, y, plain) }.getOrNull()
            if (bitmap != null && asOf == generation) memory.put(key, Tile(bitmap))
            synchronized(asked) {
                asked -= key
                if (bitmap == null) failed[key] = System.currentTimeMillis() + 15_000 else failed -= key
            }
            if (bitmap != null) onLoaded()
        }
        return null
    }

    private fun fetch(z: Int, x: Int, y: Int, plain: Boolean): Bitmap? = when (offline.cover(z, x, y)) {
        OfflineMap.Cover.ALL -> offline.tile(z, x, y, null, dark, plain) ?: online(z, x, y)
        OfflineMap.Cover.PART -> online(z, x, y).let { offline.tile(z, x, y, it, dark, plain) ?: it }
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
        val light = (if (file.exists()) BitmapFactory.decodeFile(file.path, options) else null) ?: return null
        if (!dark) return light
        val out = Bitmap.createBitmap(light.width, light.height, Bitmap.Config.RGB_565)
        Canvas(out).drawBitmap(light, 0f, 0f, Paint().apply { colorFilter = NIGHT })
        return out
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

    private companion object {
        /** Turns light into dark but keeps each colour's hue: water stays blue, and main roads yellow. */
        val NIGHT = ColorMatrixColorFilter(ColorMatrix().apply {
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
