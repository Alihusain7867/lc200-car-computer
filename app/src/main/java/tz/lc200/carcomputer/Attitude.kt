package tz.lc200.carcomputer

import android.content.SharedPreferences
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.sqrt

/**
 * The car's angle (nose up/down and leaning left/right) and the g-forces, from the phone's motion sensors.
 *
 * "Set level" remembers how the phone sits in its holder while the car stands on flat ground.
 * Speeding up, braking and cornering would fool a plain tilt sensor, so those are taken out using
 * the car's speed and the phone's gyroscope.
 */
class Attitude(private val prefs: SharedPreferences, private val rotation: () -> Int) : SensorEventListener {
    /** Degrees. Positive pitch = nose up. Positive roll = left side lower. */
    @Volatile var pitch = 0.0; private set
    @Volatile var roll = 0.0; private set
    /** In g. Positive = speeding up / turning right. */
    @Volatile var gForward = 0.0; private set
    @Volatile var gSide = 0.0; private set
    var maxPitch = 0.0; private set
    var maxRoll = 0.0; private set
    val calibrated get() = prefs.contains("lvl_ux")

    /** Car speed in m/s, set by the dashboard (from the OBD or GPS). */
    @Volatile var speedMps = 0.0

    private var up = DoubleArray(3)          // up direction in phone axes, while level
    private var right = DoubleArray(3)       // car's right in phone axes
    private var fwd = DoubleArray(3)         // car's front in phone axes
    private val grav = DoubleArray(3)
    private var haveGrav = false
    private var yawRate = 0.0
    private var lastSpeed = 0.0
    private var lastSpeedT = 0L
    private var accelFromSpeed = 0.0

    init { loadLevel() }

    fun register(sm: SensorManager) {
        sm.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
            ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun unregister(sm: SensorManager) = sm.unregisterListener(this)

    fun resetMax() { maxPitch = 0.0; maxRoll = 0.0 }

    /** Call with the car standing on flat ground. */
    fun setLevel() {
        if (!haveGrav) return
        val u = norm(grav)
        // The screen's right edge, in the phone's own axes, for how the screen is turned.
        val sr = when (rotation()) {
            Surface.ROTATION_90 -> doubleArrayOf(0.0, -1.0, 0.0)
            Surface.ROTATION_270 -> doubleArrayOf(0.0, 1.0, 0.0)
            Surface.ROTATION_180 -> doubleArrayOf(-1.0, 0.0, 0.0)
            else -> doubleArrayOf(1.0, 0.0, 0.0)
        }
        prefs.edit()
            .putFloat("lvl_ux", u[0].toFloat()).putFloat("lvl_uy", u[1].toFloat()).putFloat("lvl_uz", u[2].toFloat())
            .putFloat("lvl_rx", sr[0].toFloat()).putFloat("lvl_ry", sr[1].toFloat()).putFloat("lvl_rz", sr[2].toFloat())
            .apply()
        loadLevel()
        resetMax()
    }

    private fun loadLevel() {
        if (!calibrated) {
            // Until "Set level": assume the phone stands upright in landscape on the dash.
            up = doubleArrayOf(1.0, 0.0, 0.0)
            right = doubleArrayOf(0.0, -1.0, 0.0)
            if (rotation() == Surface.ROTATION_270) { up = doubleArrayOf(-1.0, 0.0, 0.0); right = doubleArrayOf(0.0, 1.0, 0.0) }
        } else {
            up = norm(doubleArrayOf(prefs.getFloat("lvl_ux", 0f).toDouble(), prefs.getFloat("lvl_uy", 0f).toDouble(), prefs.getFloat("lvl_uz", 1f).toDouble()))
            right = doubleArrayOf(prefs.getFloat("lvl_rx", 1f).toDouble(), prefs.getFloat("lvl_ry", 0f).toDouble(), prefs.getFloat("lvl_rz", 0f).toDouble())
        }
        // Make "right" level (at right angles to up), then front = up x right.
        val d = dot(right, up)
        right = norm(doubleArrayOf(right[0] - d * up[0], right[1] - d * up[1], right[2] - d * up[2]))
        fwd = cross(up, right)
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        when (e.sensor.type) {
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> {
                val k = if (e.sensor.type == Sensor.TYPE_GRAVITY) 0.2 else 0.05
                for (i in 0..2) grav[i] = if (haveGrav) grav[i] * (1 - k) + v[i] * k else v[i].toDouble()
                haveGrav = true
                update()
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val a = doubleArrayOf(v[0].toDouble(), v[1].toDouble(), v[2].toDouble())
                gForward = gForward * 0.9 + dot(a, fwd) / 9.81 * 0.1
                gSide = gSide * 0.9 + dot(a, right) / 9.81 * 0.1
            }
            Sensor.TYPE_GYROSCOPE -> {
                val w = doubleArrayOf(v[0].toDouble(), v[1].toDouble(), v[2].toDouble())
                yawRate = yawRate * 0.8 + dot(w, up) * 0.2 // turning left is positive
            }
        }
    }

    private fun update() {
        val now = System.currentTimeMillis()
        if (lastSpeedT > 0) {
            val dt = (now - lastSpeedT) / 1000.0
            if (dt > 0.2) {
                val a = (speedMps - lastSpeed) / dt
                accelFromSpeed = accelFromSpeed * 0.7 + a.coerceIn(-10.0, 10.0) * 0.3
                lastSpeed = speedMps
                lastSpeedT = now
            }
        } else {
            lastSpeed = speedMps
            lastSpeedT = now
        }
        val u = norm(grav)
        var p = Math.toDegrees(asin(dot(u, fwd).coerceIn(-1.0, 1.0)))
        var r = Math.toDegrees(asin(dot(u, right).coerceIn(-1.0, 1.0)))
        // Take out what speeding up / braking and cornering add to the reading.
        p -= Math.toDegrees(atan(accelFromSpeed / 9.81))
        r += Math.toDegrees(atan(speedMps * yawRate / 9.81))
        pitch = pitch * 0.8 + p * 0.2
        roll = roll * 0.8 + r * 0.2
        if (abs(pitch) > abs(maxPitch)) maxPitch = pitch
        if (abs(roll) > abs(maxRoll)) maxRoll = roll
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    private fun cross(a: DoubleArray, b: DoubleArray) =
        doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
    private fun norm(a: DoubleArray): DoubleArray {
        val l = sqrt(dot(a, a)).coerceAtLeast(1e-9)
        return doubleArrayOf(a[0] / l, a[1] / l, a[2] / l)
    }
}
