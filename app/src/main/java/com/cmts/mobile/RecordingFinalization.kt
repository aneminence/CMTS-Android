package com.cmts.mobile

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.Executor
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

    fun closeAsync(
        executor: Executor,
        sessionsRoot: File,
        session: File,
        writer: SessionCsvWriter,
        trip: TripMetrics.Snapshot,
        endedUtcMs: Long,
        recordedRows: Long,
        updateMetadata: (JSONObject) -> Unit,
        onComplete: (Result<Outcome>) -> Unit,
    ) {
        executor.execute {
            val result = runCatching {
                writer.close()
                close(sessionsRoot, session, trip, endedUtcMs, recordedRows, updateMetadata)
            }.onFailure { markIncomplete(sessionsRoot, session, it) }
            onComplete(result)
        }
    }

    fun markIncomplete(sessionsRoot: File, session: File, error: Throwable) {
        runCatching {
            requireSessionPath(sessionsRoot, session)
            if (!session.isDirectory) return
            val marker = File(session, "closed.marker")
            val metadata = File(session, "metadata.json")
            require(!Files.isSymbolicLink(marker.toPath()) && !Files.isSymbolicLink(metadata.toPath()))
            Files.deleteIfExists(marker.toPath())
            val meta = if (metadata.isFile) JSONObject(metadata.readText()) else JSONObject()
            meta.put("status", "incomplete").put("error", "${error.javaClass.simpleName}: ${error.message}")
            metadata.writeText(meta.toString(2))
        }
    }

    fun close(
        sessionsRoot: File,
        session: File,
        trip: TripMetrics.Snapshot,
        endedUtcMs: Long,
        recordedRows: Long,
        updateMetadata: (JSONObject) -> Unit,
    ): Outcome {
        requireSessionPath(sessionsRoot, session)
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

    private fun requireSessionPath(sessionsRoot: File, session: File) {
        require(!Files.isSymbolicLink(session.toPath()) && session.canonicalFile.parentFile == sessionsRoot.canonicalFile)
    }

    // Defensive check performed only before deletion, not on normal moving recordings.
    // Validate complete writer rows as well as speed and position evidence.
    private fun intactStationaryCsv(raw: File, recordedRows: Long): Boolean = runCatching {
        RandomAccessFile(raw, "r").use { bytes ->
            if (bytes.length() == 0L) return false
            bytes.seek(bytes.length() - 1L)
            if (bytes.read() != '\n'.code) return false
        }
        var count = 0L
        var gps = 0
        var firstLat = 0.0
        var firstLon = 0.0
        var previousFixNs = 0L
        raw.bufferedReader().use { input ->
            if (input.readLine() != SessionCsvWriter.HEADER) return false
            while (true) {
                val row = input.readLine() ?: break
                val fields = row.split(',', limit = 16)
                if (fields.size < 7 || fields[0].toLongOrNull() != ++count ||
                    fields[2].toLongOrNull() == null || fields[3].toLongOrNull() == null ||
                    (fields[4].isNotEmpty() && fields[4].toLongOrNull() == null) ||
                    fields[5].isBlank() || !completeSampleValues(fields)) return false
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

    internal fun completeSampleValues(fields: List<String>): Boolean {
        val values = fields.subList(6, fields.size)
        val widthMatches = when (fields[1]) {
            "phone.pressure" -> values.size == 1
            "phone.satellites", "estimate.context" -> values.size == 2
            "phone.accel", "phone.gyro", "vehicle.accel", "vehicle.gyro", "vehicle.attitude",
            "estimate.attitude", "estimate.bias" -> values.size == 3
            "phone.attitude", "estimate.quaternion", "estimate.initial" -> values.size == 4
            "estimate.status" -> values.size == 1 || values.size == 4
            "phone.rotation_vector" -> values.size in 3..5
            GNSS_GAP -> values.size == 1 && values[0].isEmpty() && fields[4].isEmpty()
            "phone.gps" -> values.size in 8..9
            else -> false
        }
        return widthMatches && values.all { it.isEmpty() || it.toDoubleOrNull()?.isFinite() == true }
    }

    private fun distanceFromFirstFix(lat0: Double, lon0: Double, lat: Double, lon: Double): Double {
        val latDelta = Math.toRadians(lat - lat0) / 2
        val lonDelta = Math.toRadians(lon - lon0) / 2
        val a = sin(latDelta) * sin(latDelta) + cos(Math.toRadians(lat0)) * cos(Math.toRadians(lat)) *
            sin(lonDelta) * sin(lonDelta)
        return 2 * EARTH_RADIUS_METERS * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }
}
