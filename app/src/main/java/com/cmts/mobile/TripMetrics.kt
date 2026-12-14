package com.cmts.mobile

/**
 * VBOX-style trip bookkeeping: integrate GNSS speed over time, never polyline length.
 *
 * Distance and moving time only include intervals whose mean speed is at or above
 * [MOVING_SPEED_THRESHOLD_MPS] (0.5 km/h, same operational stop threshold as the
 * performance engine). Recording duration is wall-clock and includes stops.
 *
 * Intervals longer than [MAX_INTERVAL_NS] are skipped so a recording pause or
 * GNSS dropout cannot invent distance.
 */
object TripMetrics {
    const val MOVING_SPEED_THRESHOLD_KMH = 0.5
    const val MOVING_SPEED_THRESHOLD_MPS = MOVING_SPEED_THRESHOLD_KMH / 3.6
    const val MAX_INTERVAL_NS = 5_000_000_000L
    const val VERSION = 1
    // At most one nominal 1 Hz fix at either recording edge may fall outside the window.
    private const val STATIONARY_EDGE_TOLERANCE_NS = 1_000_000_000L

    enum class DistanceStatus { STATIONARY, MEASURED, INSUFFICIENT }

    data class Snapshot(
        val recordingDurationNs: Long,
        val movingDurationNs: Long,
        val distanceMeters: Double,
        val distanceStatus: DistanceStatus = if (distanceMeters > 0) DistanceStatus.MEASURED else DistanceStatus.INSUFFICIENT,
    )

    data class SpeedFix(val timeNs: Long, val speedMps: Double?)

    fun integrate(fixes: List<SpeedFix>, recordingDurationNs: Long): Snapshot {

        var moving = 0L
        var distance = 0.0
        var previous: SpeedFix? = null
        for (fix in fixes) {
            val last = previous
            previous = fix
            if (last == null) continue
            val dt = fix.timeNs - last.timeNs
            if (dt <= 0L || dt > MAX_INTERVAL_NS) continue
            val v0 = last.speedMps
            val v1 = fix.speedMps
            if (v0 == null || v1 == null || !v0.isFinite() || !v1.isFinite()) continue
            val mean = 0.5 * (v0 + v1)
            if (mean < MOVING_SPEED_THRESHOLD_MPS) continue
            moving += dt
            distance += mean * (dt / 1e9)
        }
        return Snapshot(recordingDurationNs.coerceAtLeast(0L), moving, distance.coerceAtLeast(0.0))
    }

    class Accumulator {
        private var previous: SpeedFix? = null
        private var movingDurationNs = 0L
        private var distanceMeters = 0.0
        private var firstFixNs: Long? = null
        private var evidenceComplete = true
        private var allBelowThreshold = true

        fun markDistanceIncomplete() {
            evidenceComplete = false
            previous = null
        }

        fun reset() {
            previous = null
            movingDurationNs = 0L
            distanceMeters = 0.0
            firstFixNs = null
            evidenceComplete = true
            allBelowThreshold = true
        }

        fun onFix(timeNs: Long, speedMps: Double?, positionValid: Boolean = true) {
            if (!positionValid || speedMps == null || !speedMps.isFinite() || speedMps < 0.0) {
                markDistanceIncomplete()
                return
            }
            val previousTime = previous?.timeNs
            if (previousTime != null && timeNs <= previousTime) {
                evidenceComplete = false
                return
            }
            if (previousTime != null && timeNs - previousTime > MAX_INTERVAL_NS) markDistanceIncomplete()
            if (firstFixNs == null) firstFixNs = timeNs
            if (speedMps >= MOVING_SPEED_THRESHOLD_MPS) allBelowThreshold = false
            val fix = SpeedFix(timeNs, speedMps)
            val added = integrate(listOfNotNull(previous, fix), 0L)
            movingDurationNs += added.movingDurationNs
            distanceMeters += added.distanceMeters
            previous = fix
        }

        fun snapshot(recordingDurationNs: Long, recordingStartNs: Long? = null): Snapshot {
            val duration = recordingDurationNs.coerceAtLeast(0L)
            val first = firstFixNs
            val last = previous?.timeNs
            val complete = evidenceComplete && recordingStartNs != null && first != null && last != null &&
                last > first && first - recordingStartNs in 0..STATIONARY_EDGE_TOLERANCE_NS &&
                duration - (last - recordingStartNs) in 0..STATIONARY_EDGE_TOLERANCE_NS
            val status = when {
                !distanceMeters.isFinite() -> DistanceStatus.INSUFFICIENT
                !complete -> DistanceStatus.INSUFFICIENT
                distanceMeters > 0 -> DistanceStatus.MEASURED
                allBelowThreshold -> DistanceStatus.STATIONARY
                else -> DistanceStatus.INSUFFICIENT
            }
            return Snapshot(duration, movingDurationNs, distanceMeters, status)
        }
    }
}
