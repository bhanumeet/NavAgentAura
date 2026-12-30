package com.navagent.aura.map

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the latest reading of each IMU sensor the Aura exposes, so a snapshot can be stamped
 * with raw accelerometer / gyroscope / magnetometer / rotation-vector values at the moment of
 * the tap. (Position and heading come from XR head tracking, not from these.)
 */
class ImuRecorder(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val types = listOf(
        Sensor.TYPE_ACCELEROMETER to "accelerometer",
        Sensor.TYPE_GYROSCOPE to "gyroscope",
        Sensor.TYPE_MAGNETIC_FIELD to "magnetometer",
        Sensor.TYPE_GRAVITY to "gravity",
        Sensor.TYPE_LINEAR_ACCELERATION to "linear_acceleration",
        Sensor.TYPE_ROTATION_VECTOR to "rotation_vector",
        Sensor.TYPE_GAME_ROTATION_VECTOR to "game_rotation_vector",
    )
    private val names = types.toMap()
    private val latest = HashMap<String, Pair<FloatArray, Long>>()

    fun start() {
        for ((type, name) in types) {
            val s = sm.getDefaultSensor(type)
            if (s == null) {
                Log.i(TAG, "IMU: no $name sensor")
            } else {
                sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
                Log.i(TAG, "IMU: $name = ${s.name} (${s.vendor})")
            }
        }
    }

    fun stop() = sm.unregisterListener(this)

    override fun onSensorChanged(e: SensorEvent) {
        val name = names[e.sensor.type] ?: return
        synchronized(latest) { latest[name] = e.values.clone() to e.timestamp }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** {"accelerometer": {"values": [...], "timestamp_ns": ...}, ...} */
    fun snapshot(): JSONObject {
        val out = JSONObject()
        synchronized(latest) {
            for ((name, v) in latest) {
                val arr = JSONArray()
                v.first.forEach { arr.put(it.toDouble()) }
                out.put(name, JSONObject().put("values", arr).put("timestamp_ns", v.second))
            }
        }
        return out
    }

    companion object { const val TAG = "NavAgentAura" }
}
