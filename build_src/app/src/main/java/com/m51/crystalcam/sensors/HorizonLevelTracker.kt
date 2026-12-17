package com.m51.crystalcam.sensors

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2

class HorizonLevelTracker(
    context: Context,
    private val onTiltDegreesChanged: (Float) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val fallbackSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private val activeSensor: Sensor? = rotationSensor ?: fallbackSensor
    private val rotMatrix = FloatArray(9)
    private val orientation = FloatArray(3)
    private var smoothedDegrees = 0f
    private var lastEmitMs = 0L

    fun start() {
        activeSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return
        val rawDeg = if (event.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
            SensorManager.getOrientation(rotMatrix, orientation)
            // Roll angle in portrait orientation (0 deg = level horizon)
            Math.toDegrees(orientation[2].toDouble()).toFloat().coerceIn(-45f, 45f)
        } else {
            val ax = event.values[0]
            val ay = event.values[1]
            Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat().coerceIn(-45f, 45f)
        }

        smoothedDegrees += (rawDeg - smoothedDegrees) * 0.22f

        val now = System.currentTimeMillis()
        if (now - lastEmitMs >= 33L) {
            lastEmitMs = now
            onTiltDegreesChanged(smoothedDegrees)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
