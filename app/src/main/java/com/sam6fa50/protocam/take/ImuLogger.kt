package com.sam6fa50.protocam.take

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.BufferedWriter
import java.io.File

/**
 * Logs gyroscope, accelerometer and rotation-vector samples at the fastest
 * rate the device allows, for the duration of a take, into a CSV. Sensor
 * timestamps are `SensorEvent.timestamp`, on the `elapsedRealtimeNanos`
 * (boot-time) clock. Uses: frame alignment, the motion spectrum behind the
 * detector's clutter, and rolling-shutter correction (3f). Events arrive on
 * a private thread, so the camera threads never wait on file I/O.
 */
internal class ImuLogger(context: Context, private val file: File) {
    data class SensorInfo(val label: String, val name: String, val vendor: String, val minDelayUs: Int, val samples: Long)

    data class Result(val file: File, val sensors: List<SensorInfo>, val firstNs: Long?, val lastNs: Long?) {
        val samples: Long get() = sensors.sumOf { it.samples }
    }

    companion object {
        private const val TAG = "ProtoCam"
        const val HEADER = "sensor,timestamp_ns,x,y,z,w,accuracy"

        /** Logged sensor types and their CSV labels. */
        val TYPES = listOf(
            Sensor.TYPE_GYROSCOPE to "gyro",
            Sensor.TYPE_ACCELEROMETER to "accel",
            Sensor.TYPE_GAME_ROTATION_VECTOR to "game_rotation",
            Sensor.TYPE_ROTATION_VECTOR to "rotation"
        )
    }

    private val manager = context.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("ProtoCam-imu").apply { start() }
    private val handler = Handler(thread.looper)
    private val sensors = TYPES.mapNotNull { (type, label) ->
        manager?.getDefaultSensor(type)?.let { sensor -> label to sensor }
    }
    private val counts = LongArray(sensors.size)
    private var writer: BufferedWriter? = null
    private var firstNs: Long? = null
    private var lastNs: Long? = null

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val out = writer ?: return
            val index = sensors.indexOfFirst { it.second === event.sensor }
            if (index < 0) return
            counts[index]++
            if (firstNs == null) firstNs = event.timestamp
            lastNs = event.timestamp
            val v = event.values
            out.append(sensors[index].first).append(',').append(event.timestamp.toString())
            for (axis in 0 until 4) {
                out.append(',')
                if (axis < v.size) out.append(v[axis].toString())
            }
            out.append(',').append(event.accuracy.toString()).append('\n')
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    fun start() {
        handler.post {
            writer = file.bufferedWriter().apply { append(HEADER).append('\n') }
            sensors.forEach { (_, sensor) ->
                // Rate 0 asks for the sensor's fastest; above 200 Hz needs
                // HIGH_SAMPLING_RATE_SENSORS (declared in the manifest).
                manager?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST, handler)
            }
        }
    }

    /** Stops logging and closes the file. Blocks until the sensor thread has flushed. */
    fun stop(): Result {
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post {
            manager?.unregisterListener(listener)
            runCatching { writer?.close() }.onFailure { Log.w(TAG, "> IMU log close failed", it) }
            writer = null
            done.countDown()
        }
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        thread.quitSafely()
        val info = sensors.mapIndexed { index, (label, sensor) ->
            SensorInfo(label, sensor.name, sensor.vendor, sensor.minDelay, counts[index])
        }
        return Result(file, info, firstNs, lastNs)
    }
}
