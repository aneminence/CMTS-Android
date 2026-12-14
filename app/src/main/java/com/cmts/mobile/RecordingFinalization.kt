package com.cmts.mobile

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Finalizes only the current, successfully drained recording, never historical interrupted sessions. */
internal object RecordingFinalization {
    // Deliberately conservative discard gate, not a mileage or GNSS accuracy claim.
    private const val STATIONARY_RADIUS_METERS = 2.0
    private const val STATIONARY_MAX_INTERVAL_NS = 1_500_000_000L
    private const val EARTH_RADIUS_METERS = 6_371_008.8

    enum class Outcome {
        NO_SESSION, ALREADY_CLOSED, DISCARDED_STATIONARY, SAVED_MEASURED, SAVED_INSUFFICIENT
    }

    fun close(
        sessionsRoot: File,
        session: File,
        trip: TripMetrics.Snapshot,
        endedUtcMs: Long,
        recordedRows: Long,
        updateMetadata: (JSONObject) -> Unit,
    ): Outcome {
        require(!Files.isSymbolicLink(session.toPath()) && session.canonicalFile.parentFile == sessionsRoot.canonicalFile)
        if (!session.isDirectory) return Outcome.NO_SESSION
        val marker = File(session, "closed.marker")
        val metadata = File(session, "metadata.json")
        val raw = File(session, "samples.csv")
        require(listOf(marker, metadata, raw).none { Files.isSymbolicLink(it.toPath()) })
        if (marker.exists()) return Outcome.ALREADY_CLOSED
        val meta = if (metadata.isFile) JSONObject(metadata.readText()) else JSONObject()
        check(raw.isFile) { "找不到原始采样文件，已保留记录目录" }

        val stationary = trip.distanceStatus == TripMetrics.DistanceStatus.STATIONARY
        val onlyKnownFiles = session.list()?.toSet() == setOf("samples.csv", "metadata.json")
        val intact = stationary && onlyKnownFiles && meta.optString("status") == "incomplete" &&
            intactStationaryCsv(raw, recordedRows)
        if (intact) {
            // Never recursively enter an unrecognized file or a linked subdirectory.
            Files.delete(raw.toPath())
            Files.delete(metadata.toPath())
            Files.delete(session.toPath())
            return Outcome.DISCARDED_STATIONARY
        }

        val measured = trip.distanceStatus == TripMetrics.DistanceStatus.MEASURED
        updateMetadata(meta)
        meta.put("endedUtcMs", endedUtcMs)
        meta.put("recordingDurationNs", trip.recordingDurationNs)
        meta.put("movingDurationNs", trip.movingDurationNs)
        val observed = trip.distanceMeters.takeIf { it.isFinite() && it > 0.0 }
        meta.put("distanceMeters", observed ?: JSONObject.NULL)
        meta.put("distanceStatus", if (measured) "measured" else "insufficient")
        meta.put("tripMetricsVersion", TripMetrics.VERSION)
        meta.put("movingSpeedThresholdKmh", TripMetrics.MOVING_SPEED_THRESHOLD_KMH)
        meta.put("status", "closed")
        metadata.writeText(meta.toString(2))
        marker.writeText(endedUtcMs.toString())
        return if (measured) Outcome.SAVED_MEASURED else Outcome.SAVED_INSUFFICIENT
    }

    // Defensive check performed only before deletion, not on normal moving recordings.
    // Validate the drained writer's row count, sequence and speed/position evidence.
    private fun intactStationaryCsv(raw: File, recordedRows: Long): Boolean = runCatching {
        var count = 0L
        var gps = 0
        var firstLat = 0.0
        var firstLon = 0.0
        var previousFixNs = 0L
        raw.bufferedReader().use { input ->
            if (input.readLine() != SessionCsvWriter.HEADER) return false
            while (true) {
                val row = input.readLine() ?: break
                val fields = row.split(',', limit = 11)
                if (fields.getOrNull(0)?.toLongOrNull() != ++count ||
                    fields.getOrNull(1).isNullOrBlank() ||
                    fields.getOrNull(2)?.toLongOrNull() == null ||
                    fields.getOrNull(3)?.toLongOrNull() == null ||
                    fields.size < 7) return false
                if (fields[1] == "phone.gps") {
                    val lat = fields.getOrNull(6)?.toDoubleOrNull()
                    val lon = fields.getOrNull(7)?.toDoubleOrNull()
                    val speed = fields.getOrNull(9)?.toDoubleOrNull()
                    if (lat == null || lat !in -90.0..90.0 || lon == null || lon !in -180.0..180.0 ||
                        speed == null || !speed.isFinite() || speed < 0 || speed >= TripMetrics.MOVING_SPEED_THRESHOLD_MPS) return false
                    val timestamp = fields[2].toLong()
                    if (gps == 0) {
                        firstLat = lat
                        firstLon = lon
                    } else if (timestamp <= previousFixNs ||
                        timestamp - previousFixNs > STATIONARY_MAX_INTERVAL_NS ||
                        distanceFromFirstFix(firstLat, firstLon, lat, lon) > STATIONARY_RADIUS_METERS) {
                        return false
                    }
                    previousFixNs = timestamp
                    gps++
                }
            }
        }
        gps >= 2 && count == recordedRows
    }.getOrDefault(false)

    private fun distanceFromFirstFix(lat0: Double, lon0: Double, lat: Double, lon: Double): Double {
        val latDelta = Math.toRadians(lat - lat0) / 2
        val lonDelta = Math.toRadians(lon - lon0) / 2
        val a = sin(latDelta) * sin(latDelta) + cos(Math.toRadians(lat0)) * cos(Math.toRadians(lat)) *
            sin(lonDelta) * sin(lonDelta)
        return 2 * EARTH_RADIUS_METERS * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }
}
