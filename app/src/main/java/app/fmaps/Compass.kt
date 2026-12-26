package app.fmaps

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import app.fmaps.core.Needle
import app.fmaps.core.Point
import app.fmaps.core.headingOf

/** Tells which way the phone points, in degrees from true north. It says nothing on a phone without a compass. */
class Compass(context: Context, private val onTurn: (Float) -> Unit) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor = manager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: manager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)
    private val needle = Needle()
    private val turn = FloatArray(9)
    private var on = false

    /** How far the compass is off to the east where the phone is. In Istanbul that is about six degrees. */
    private var off = 0f

    fun start(at: Point) {
        off = GeomagneticField(at.lat.toFloat(), at.lon.toFloat(), 0f, System.currentTimeMillis()).declination
        if (!on && sensor != null) on = manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    fun stop() {
        if (on) manager.unregisterListener(this)
        on = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        SensorManager.getRotationMatrixFromVector(turn, if (v.size > 4) v.copyOf(4) else v) // some phones send more than Android takes
        headingOf(turn)?.let { needle.turn(it + off) }?.let { onTurn(it.toFloat()) }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
}
