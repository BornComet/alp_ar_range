package com.alpvengers.alp_ar_range

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import io.flutter.plugin.common.EventChannel

/**
 * Streams where the back camera points, as `[x, y, z]` in a gravity-aligned frame
 * (z up, arbitrary heading), from the game rotation vector (gyroscope + accelerometer fusion,
 * no magnetometer). Only on devices with a real gyroscope.
 */
class LookStreamHandler(context: Context) : EventChannel.StreamHandler, SensorEventListener {

    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotation = FloatArray(9)
    private var events: EventChannel.EventSink? = null

    override fun onListen(arguments: Any?, events: EventChannel.EventSink) {
        stop()
        val manager = sensors
        // Without a real gyroscope some phones (e.g. MTK) still expose a virtual game rotation vector
        // built from the accelerometer and the compass: slow, laggy and pulled by magnets. Not usable.
        val sensor = manager
            ?.takeIf { it.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null }
            ?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (manager == null || sensor == null) {
            events.error("unavailable", "No gyroscope-based orientation on this device", null)
            return
        }
        this.events = events
        manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    override fun onCancel(arguments: Any?) = stop()

    fun stop() {
        sensors?.unregisterListener(this)
        events = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        val sink = events ?: return
        // Some older devices throw when given more than 4 values.
        val values = if (event.values.size > 4) event.values.copyOf(4) else event.values
        SensorManager.getRotationMatrixFromVector(rotation, values)
        // `rotation` maps device → world; the camera looks along the device's -Z axis.
        sink.success(listOf(-rotation[2].toDouble(), -rotation[5].toDouble(), -rotation[8].toDouble()))
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
