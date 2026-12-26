package app.fmaps.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/** Places on the whole web map, from 0 to 1 to the east and to the south. */
fun worldX(p: Point) = (p.lon + 180) / 360
fun worldY(p: Point) = (1 - ln(tan(p.lat * PI / 180) + 1 / cos(p.lat * PI / 180)) / PI) / 2
fun pointAt(x: Double, y: Double) = Point(atan(sinh(PI * (1 - 2 * y))) * 180 / PI, x * 360 - 180)

/** Pulls [at] to [target], and keeps the [speed] that it already has. Units are pixels and seconds. */
class Spring(var at: Double = 0.0) {
    var target = at
    var speed = 0.0
    val resting get() = at == target && speed == 0.0

    fun step(seconds: Double) {
        // Small steps, so that a slow phone gets the same movement.
        val part = min(seconds, 0.05) / STEPS
        repeat(STEPS) {
            speed += (PULL * (target - at) - BRAKE * speed) * part
            at += speed * part
        }
        if (abs(target - at) < 0.5 && abs(speed) < 12) rest()
    }

    fun rest() {
        at = target
        speed = 0.0
    }

    private companion object {
        const val STEPS = 8
        const val PULL = 330.0
        const val BRAKE = 33.0
    }
}

/**
 * Which of [heights], lowest first, something comes to rest at that was let go at [at]. A quick movement goes to
 * the next one in its direction, a slow one to the nearest. [quick] is the speed from which on it counts as quick.
 */
fun restingPlace(heights: List<Int>, at: Double, speed: Double, quick: Double): Int = when {
    speed > quick -> heights.indexOfFirst { it > at }.let { if (it < 0) heights.size - 1 else it }
    speed < -quick -> heights.indexOfLast { it < at }.coerceAtLeast(0)
    else -> (at + speed * 0.18).let { aim -> heights.indices.minBy { abs(heights[it] - aim) } }
}

/** How far a movement of [speed] still goes after [seconds], and how fast it is then. It loses its force quickly. */
class Coasting(private val speed: Double) {
    fun gone(seconds: Double) = speed * HOLD * (1 - exp(-seconds / HOLD))
    fun speed(seconds: Double) = speed * exp(-seconds / HOLD)

    private companion object {
        const val HOLD = 0.13
    }
}

/** What a map shows: the place in the middle of its free part in world units, and the zoom level. */
class Camera(val x: Double, val y: Double, val zoom: Double)

/** The part of the map that nothing covers, in pixels from the top. */
class Room(val width: Int, val top: Int, val bottom: Int) {
    val middle get() = (top + bottom) / 2.0
}

/** Pixels across the whole web map at a zoom level, where one tile is [tile] pixels wide. */
fun worldPixels(tile: Double, zoom: Double) = tile * 2.0.pow(zoom)

/**
 * The view that shows all of [points] in the free part of the map, no closer than [closest]. The lower right
 * [corner] of it, in pixels, belongs to a button, so nothing that matters may end up there.
 */
fun cameraFor(points: List<Point>, room: Room, tile: Double, side: Double, corner: Double, farthest: Double, closest: Double): Camera {
    val xs = points.map(::worldX)
    val ys = points.map(::worldY)
    val x0 = xs.min()
    val x1 = xs.max()
    val y0 = ys.min()
    val y1 = ys.max()
    fun view(foot: Double): Camera {
        val across = (room.width - 2 * side) / max(x1 - x0, 1e-12)
        val down = max(room.bottom - room.top - 1.5 * side - foot, side) / max(y1 - y0, 1e-12)
        val zoom = (ln(min(across, down) / tile) / ln(2.0)).coerceIn(farthest, closest)
        return Camera((x0 + x1) / 2, (y0 + y1) / 2 + foot / 2 / worldPixels(tile, zoom), zoom)
    }
    val plain = view(0.0)
    val scale = worldPixels(tile, plain.zoom)
    val hidden = points.indices.any {
        (xs[it] - plain.x) * scale + room.width / 2.0 > room.width - corner && (ys[it] - plain.y) * scale + room.middle > room.bottom - corner
    }
    return if (hidden) view(corner * 0.7) else plain
}

/**
 * The way from one view to another that people can follow: it zooms out for long distances and in again at the end
 * (van Wijk and Nuij, "Smooth and efficient zooming and panning"). [across] is the width of the screen in tiles.
 */
class Flight(private val from: Camera, private val to: Camera, private val across: Double) {
    private val w0 = across / 2.0.pow(from.zoom)
    private val w1 = across / 2.0.pow(to.zoom)
    private val dx = to.x - from.x
    private val dy = to.y - from.y
    private val far = hypot(dx, dy)
    private val straight = far < w0 * 0.02
    private val r0: Double
    private val length: Double

    init {
        if (straight) {
            r0 = 0.0
            length = ln(w1 / w0) / RHO
        } else {
            val b0 = (w1 * w1 - w0 * w0 + 4 * far * far) / (4 * w0 * far)
            val b1 = (w1 * w1 - w0 * w0 - 4 * far * far) / (4 * w1 * far)
            r0 = ln(sqrt(b0 * b0 + 1) - b0)
            length = (ln(sqrt(b1 * b1 + 1) - b1) - r0) / RHO
        }
    }

    /** Longer for longer ways, but never so long that someone waits for it. */
    val millis = (abs(length) * 560).coerceIn(380.0, 900.0).toLong()

    /** The view after a part of the way, from 0 to 1. */
    fun at(part: Double): Camera {
        if (part <= 0) return from
        if (part >= 1) return to
        val s = part * length
        if (straight) return Camera(from.x + dx * part, from.y + dy * part, zoom(w0 * exp(RHO * s)))
        val gone = w0 / (2 * far) * (cosh(r0) * tanh(RHO * s + r0) - sinh(r0))
        return Camera(from.x + gone * dx, from.y + gone * dy, zoom(w0 * cosh(r0) / cosh(RHO * s + r0)))
    }

    private fun zoom(width: Double) = ln(across / width) / ln(2.0)

    private companion object {
        val RHO = sqrt(2.0)
    }
}

/** Slow at both ends. */
fun easeBoth(t: Double) = if (t < 0.5) 4 * t * t * t else 1 - (2 - 2 * t).pow(3) / 2

/** A line on the map in world units, on which a distance is a place. */
class Trail(points: List<Point>) {
    val x = DoubleArray(points.size) { worldX(points[it]) }
    val y = DoubleArray(points.size) { worldY(points[it]) }

    /** How far each point is along the line. */
    val along = DoubleArray(points.size)
    val length get() = along.lastOrNull() ?: 0.0

    init {
        for (i in 1 until points.size) along[i] = along[i - 1] + hypot(x[i] - x[i - 1], y[i] - y[i - 1])
    }

    /** The distance along the line at which it comes closest to a place, or null if that is more than [within] away. */
    fun find(px: Double, py: Double, within: Double): Double? {
        var best = within
        var found: Double? = null
        for (i in 1 until x.size) {
            val dx = x[i] - x[i - 1]
            val dy = y[i] - y[i - 1]
            val square = dx * dx + dy * dy
            val t = if (square == 0.0) 0.0 else (((px - x[i - 1]) * dx + (py - y[i - 1]) * dy) / square).coerceIn(0.0, 1.0)
            val off = hypot(x[i - 1] + t * dx - px, y[i - 1] + t * dy - py)
            if (off <= best) {
                best = off
                found = along[i - 1] + t * (along[i] - along[i - 1])
            }
        }
        return found
    }

    /** The place at a distance along the line. */
    fun at(distance: Double, put: (Double, Double) -> Unit) {
        val i = (1 until x.size).firstOrNull { along[it] >= distance } ?: return put(x.last(), y.last())
        val span = along[i] - along[i - 1]
        val t = if (span == 0.0) 0.0 else ((distance - along[i - 1]) / span).coerceIn(0.0, 1.0)
        put(x[i - 1] + t * (x[i] - x[i - 1]), y[i - 1] + t * (y[i] - y[i - 1]))
    }
}
