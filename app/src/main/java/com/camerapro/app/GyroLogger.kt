package com.camerapro.app

import android.content.ContentValues
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.provider.MediaStore

data class GyroSample(
    val elapsedNanos: Long,
    val x: Float, val y: Float, val z: Float
)

/**
 * Records gyroscope (+accelerometer) samples synchronized with video recording.
 * Sensor timestamps are in SystemClock.elapsedRealtimeNanos() domain, the same
 * clock used for recording start/stop markers written into the files.
 * Output: Movies/CameraPRO/<basename>_gyro.csv and <basename>_accel.csv
 */
class GyroLogger(
    private val context: Context,
    private val log: (String) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    val gyroSamples = mutableListOf<GyroSample>()
    val accelSamples = mutableListOf<GyroSample>()

    var recordStartElapsedNanos: Long? = null
        private set
    var recordStopElapsedNanos: Long? = null
        private set
    var isLogging = false
        private set

    fun startRecording() {
        gyroSamples.clear()
        accelSamples.clear()
        recordStartElapsedNanos = SystemClock.elapsedRealtimeNanos()
        recordStopElapsedNanos = null
        val gyroOk = runCatching {
            gyroSensor?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
            } ?: false
        }.onFailure { log("GYRO register failed (will retry at GAME rate): ${it.message}") }
            .getOrElse {
                runCatching {
                    gyroSensor?.let { s ->
                        sensorManager.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
                    } ?: false
                }.getOrDefault(false)
            }
        val accelOk = runCatching {
            accelSensor?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST)
            } ?: false
        }.onFailure { log("ACCEL register failed (will retry at GAME rate): ${it.message}") }
            .getOrElse {
                runCatching {
                    accelSensor?.let { s ->
                        sensorManager.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
                    } ?: false
                }.getOrDefault(false)
            }
        isLogging = gyroOk || accelOk
        log("GYRO logging start (gyro=$gyroOk accel=$accelOk, delay=FASTEST) startNs=$recordStartElapsedNanos")
    }

    fun stopRecording(): Pair<Int, Int> {
        recordStopElapsedNanos = SystemClock.elapsedRealtimeNanos()
        sensorManager.unregisterListener(this)
        isLogging = false
        val g = gyroSamples.size
        val a = accelSamples.size
        log("GYRO logging stop: gyro=$g accel=$a samples (startNs=$recordStartElapsedNanos stopNs=$recordStopElapsedNanos)")
        return g to a
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!isLogging) return
        val s = GyroSample(
            elapsedNanos = event.timestamp,
            x = event.values[0], y = event.values[1], z = event.values[2]
        )
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> gyroSamples.add(s)
            Sensor.TYPE_ACCELEROMETER -> accelSamples.add(s)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun writeCsvFiles(baseName: String) {
        writeCsv("${baseName}_gyro.csv", "gyro", gyroSamples)
        writeCsv("${baseName}_accel.csv", "accel", accelSamples)
    }

    private fun writeCsv(fileName: String, kind: String, data: List<GyroSample>) {
        if (data.isEmpty()) {
            log("GYRO $kind csv skipped: no samples")
            return
        }
        try {
            val sb = StringBuilder()
            sb.append("# CameraPRO $kind log\n")
            sb.append("# record_start_elapsed_nanos=").append(recordStartElapsedNanos ?: -1).append('\n')
            sb.append("# record_stop_elapsed_nanos=").append(recordStopElapsedNanos ?: -1).append('\n')
            sb.append("# sample_count=").append(data.size).append('\n')
            sb.append("elapsed_nanos,x,y,z\n")
            for (s in data) {
                sb.append(s.elapsedNanos).append(',').append(s.x).append(',').append(s.y).append(',').append(s.z).append('\n')
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/CameraPRO")
            }
            val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
            if (uri == null) {
                log("GYRO $kind csv insert null uri")
                return
            }
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(sb.toString().toByteArray(Charsets.UTF_8))
            }
            val durSec = if (data.size > 1) (data.last().elapsedNanos - data.first().elapsedNanos) / 1e9 else 0.0
            val rate = if (durSec > 0) data.size / durSec else 0.0
            log("GYRO $kind saved: $fileName (${data.size} samples, ~${"%.0f".format(rate)} Hz)")
        } catch (e: Exception) {
            log("GYRO $kind csv failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
