package app.fmaps.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Which way someone faces who looks at the phone, in degrees from north to the east. [turn] is Android's rotation
 * matrix, 3 by 3. A phone that lies flat points with its upper edge, and one that is held upright with its back.
 * Both together work for everything in between. Null if the phone points neither way, but up or down.
 */
fun headingOf(turn: FloatArray): Double? {
    val east = (turn[1] - turn[2]).toDouble()
    val north = (turn[4] - turn[5]).toDouble()
    if (hypot(east, north) < 0.3) return null
    return (atan2(east, north) * 180 / PI + 360) % 360
}

/** Calms a compass, which trembles even when the phone lies still. */
class Needle {
    private var x = 0.0
    private var y = 0.0
    private var told: Double? = null

    /** Takes a new direction in degrees. Returns the calm one if it has moved enough to be worth drawing. */
    fun turn(degrees: Double): Double? {
        val a = degrees * PI / 180
        val part = if (told == null) 1.0 else 0.25
        x += (sin(a) - x) * part
        y += (cos(a) - y) * part
        val now = (atan2(x, y) * 180 / PI + 360) % 360
        val old = told
        if (old != null && abs((now - old + 540) % 360 - 180) < 2) return null
        told = now
        return now
    }
}
