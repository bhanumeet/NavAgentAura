package com.navagent.aura.xr

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.navagent.aura.core.Vec3
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.sqrt

/**
 * RayNeo X3 head tracking without Unity/OpenXR: orientation from the fused rotation-vector sensor
 * (gyro + accelerometer + magnetometer, so heading is relative to magnetic north) and position by
 * pedestrian dead reckoning (one step detected from the head's vertical bounce = STEP_M along the
 * direction the head faces).
 *
 * World frame matches the Aura build: +Y up, x = east, z = south (-Z = north). Device axes assume
 * the display convention: +X right, +Y up, -Z forward (out of the wearer's eyes).
 */
class HeadTracker(private val activity: ComponentActivity) : SensorEventListener {
    private val _latest = MutableStateFlow<HeadSample?>(null)
    val latest: StateFlow<HeadSample?> = _latest
    private val _status = MutableStateFlow("Starting head tracking…")
    val status: StateFlow<String> = _status

    private val sm = activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotSensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val accSensor = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val r = FloatArray(9)
    private val q = FloatArray(4)
    private var forward = Vec3(0f, 0f, -1f)
    private var right = Vec3(1f, 0f, 0f)
    private var position = Vec3.ZERO
    private var hasRotation = false
    private var started = false

    /** Steps since start (dead reckoning). */
    var steps = 0
        private set

    // step detector state
    private var smooth = SensorManager.GRAVITY_EARTH
    private var armed = false
    private var lastStepMs = 0L

    fun start() {
        if (started) return
        started = true
        if (rotSensor == null) { _status.value = "No rotation sensor"; return }
        sm.registerListener(this, rotSensor, SensorManager.SENSOR_DELAY_GAME)
        accSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        _status.value = "Head tracking: compass + steps"
        Log.i(TAG, "RayNeo tracker: rotation=${rotSensor.name} (type ${rotSensor.type}) acc=${accSensor?.name}")
        activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) = stop()
        })
    }

    fun stop() {
        if (!started) return
        started = false
        sm.unregisterListener(this)
    }

    /** Start position counting again from the origin (heading stays compass-based). */
    fun resetPosition() { position = Vec3.ZERO; steps = 0; publish() }

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(r, e.values)
                SensorManager.getQuaternionFromVector(q, e.values) // w, x, y, z (device -> ENU)
                // device -> world ENU columns; app world = (east, up, -north)
                forward = Vec3(-r[2], -r[8], r[5])
                right = Vec3(r[0], r[6], -r[3])
                hasRotation = true
                publish()
            }
            Sensor.TYPE_ACCELEROMETER -> detectStep(e)
        }
    }

    private fun detectStep(e: SensorEvent) {
        val (x, y, z) = Triple(e.values[0], e.values[1], e.values[2])
        val mag = sqrt(x * x + y * y + z * z)
        smooth = smooth * 0.75f + mag * 0.25f
        val now = SystemClock.elapsedRealtime()
        if (smooth < LOW) armed = true
        if (armed && smooth > HIGH && now - lastStepMs > MIN_STEP_INTERVAL_MS) {
            armed = false
            lastStepMs = now
            val flat = Vec3(forward.x, 0f, forward.z)
            val len = flat.length
            if (len > 0.3f) {
                position += flat * (STEP_M / len)
                steps++
                publish()
            }
        }
    }

    private fun publish() {
        if (!hasRotation) return
        _latest.value = HeadSample(
            position = position,
            forward = forward,
            tracking = true,
            timeMs = SystemClock.elapsedRealtime(),
            right = right,
            rotation = floatArrayOf(q[1], q[2], q[3], q[0]),
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_ROTATION_VECTOR) Log.i(TAG, "compass accuracy $accuracy")
    }

    companion object {
        const val TAG = "NavAgentAura"
        /** Average step length (m). */
        const val STEP_M = 0.68f
        private const val HIGH = 10.6f
        private const val LOW = 9.3f
        private const val MIN_STEP_INTERVAL_MS = 280L
    }
}
