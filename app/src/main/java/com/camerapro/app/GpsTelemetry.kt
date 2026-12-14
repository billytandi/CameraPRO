package com.camerapro.app

import android.content.ContentValues
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class TelemetrySample(
    val utcMillis: Long,
    val elapsedNanos: Long,
    val lat: Double,
    val lng: Double,
    val altitudeMeters: Double?,
    val speedMps: Float?,
    val bearingDeg: Float?,
    val accuracyMeters: Float?
)

data class TelemetryUiState(
    val hasFix: Boolean = false,
    val lat: Double = 0.0,
    val lng: Double = 0.0,
    val altitudeMeters: Double? = null,
    val speedKmh: Float? = null,
    val accuracyMeters: Float? = null,
    val distanceMeters: Double = 0.0,
    val sampleCount: Int = 0,
    val provider: String = "-"
) {
    fun recordingHud(): String {
        if (!hasFix) return "GPS: no fix"
        val spd = speedKmh?.let { String.format(Locale.US, "%.1f km/h", it) } ?: "-- km/h"
        val alt = altitudeMeters?.let { String.format(Locale.US, "%.0f m", it) } ?: "-- m"
        val acc = accuracyMeters?.let { String.format(Locale.US, "±%.0f m", it) } ?: ""
        return "GPS $spd · $alt · ${"%.0f".format(distanceMeters)} m · $acc"
    }
}

class GpsTelemetryTracker(
    private val context: Context,
    private val onUpdate: (TelemetryUiState) -> Unit,
    private val log: (String) -> Unit
) : LocationListener {

    private val locationManager =
        context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    val samples = mutableListOf<TelemetrySample>()
    var state = TelemetryUiState()
        private set

    private var lastLocation: Location? = null
    var activeRecordingStartElapsedNanos: Long? = null
        private set
    var recordingSamples = mutableListOf<TelemetrySample>()
        private set

    fun start() {
        try {
            val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                .filter { runCatching { locationManager.isProviderEnabled(it) }.getOrDefault(false) || it == LocationManager.GPS_PROVIDER }
            // Fused-ish: GPS primary. requestLocationUpdates throws SecurityException without permission (checked by caller).
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper()
            )
            log("GPS tracker started (GPS 1 Hz)")
            // Seed with last known if available
            runCatching { locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) }
                .getOrNull()?.let { onLocationChanged(it) }
        } catch (e: SecurityException) {
            log("GPS start denied (permission): ${e.message}")
        } catch (e: Exception) {
            log("GPS start failed: ${e.javaClass.simpleName}: ${e.message}")
            // Fallback to network provider
            runCatching {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER, 1000L, 0f, this, Looper.getMainLooper()
                )
                log("GPS tracker started (NETWORK fallback)")
            }
        }
    }

    fun stop() {
        runCatching { locationManager.removeUpdates(this) }
        log("GPS tracker stopped (${samples.size} samples total)")
    }

    fun markRecordingStart() {
        activeRecordingStartElapsedNanos = System.nanoTime()
        recordingSamples = mutableListOf()
    }

    fun finishRecording(): List<TelemetrySample> {
        val out = recordingSamples.toList()
        activeRecordingStartElapsedNanos = null
        return out
    }

    override fun onLocationChanged(location: Location) {
        val sample = TelemetrySample(
            utcMillis = location.time,
            elapsedNanos = location.elapsedRealtimeNanos,
            lat = location.latitude,
            lng = location.longitude,
            altitudeMeters = if (location.hasAltitude()) location.altitude else null,
            speedMps = if (location.hasSpeed()) location.speed else null,
            bearingDeg = if (location.hasBearing()) location.bearing else null,
            accuracyMeters = if (location.hasAccuracy()) location.accuracy else null
        )
        samples.add(sample)
        if (activeRecordingStartElapsedNanos != null) {
            recordingSamples.add(sample)
        }
        var dist = state.distanceMeters
        lastLocation?.let { prev ->
            if (prev.provider == location.provider || prev.time > 0) {
                dist += haversineMeters(prev.latitude, prev.longitude, location.latitude, location.longitude)
            }
        }
        lastLocation = location
        state = TelemetryUiState(
            hasFix = true,
            lat = location.latitude,
            lng = location.longitude,
            altitudeMeters = sample.altitudeMeters,
            speedKmh = sample.speedMps?.times(3.6f),
            accuracyMeters = sample.accuracyMeters,
            distanceMeters = dist,
            sampleCount = samples.size,
            provider = location.provider ?: "-"
        )
        onUpdate(state)
    }

    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) { log("GPS provider enabled: $provider") }
    override fun onProviderDisabled(provider: String) { log("GPS provider disabled: $provider") }

    fun writeGpx(baseName: String, recording: List<TelemetrySample>): String? {
        if (recording.isEmpty()) {
            log("GPX skipped: no recording samples")
            return null
        }
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<gpx version=\"1.1\" creator=\"CameraPRO\" xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
        sb.append("<trk><name>").append(baseName).append("</name><trkseg>\n")
        for (s in recording) {
            sb.append("<trkpt lat=\"").append(s.lat).append("\" lon=\"").append(s.lng).append("\">")
            s.altitudeMeters?.let { sb.append("<ele>").append(it).append("</ele>") }
            sb.append("<time>").append(iso.format(Date(s.utcMillis))).append("</time>")
            sb.append("<extensions>")
            sb.append("<elapsedNanos>").append(s.elapsedNanos).append("</elapsedNanos>")
            s.speedMps?.let { sb.append("<speed>").append(it).append("</speed>") }
            s.accuracyMeters?.let { sb.append("<accuracy>").append(it).append("</accuracy>") }
            sb.append("</extensions></trkpt>\n")
        }
        sb.append("</trkseg></trk></gpx>\n")

        return try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$baseName.gpx")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/gpx+xml")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/CameraPRO")
            }
            val uri = context.contentResolver.insert(
                MediaStore.Files.getContentUri("external"), values
            ) ?: run {
                log("GPX insert returned null uri")
                return null
            }
            context.contentResolver.openOutputStream(uri)?.use { it.write(sb.toString().toByteArray(Charsets.UTF_8)) }
            log("GPX saved: $baseName.gpx (${recording.size} pts) -> Download/CameraPRO")
            uri.toString()
        } catch (e: Exception) {
            log("GPX save failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    companion object {
        fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6371000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2) * sin(dLon / 2)
            return 2 * r * atan2(sqrt(a), sqrt(1 - a))
        }
    }
}
