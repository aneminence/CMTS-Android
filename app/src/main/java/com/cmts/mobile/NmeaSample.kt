package com.cmts.mobile

/** Keep the 8-column schema. v5 is motion over ground, not the dual-antenna baseline. */
internal fun NmeaFix.gpsSample(received: Long, board: Boolean): Sample {
    val provenance = buildString {
        append(if (board) quality.replaceFirst("um982_nmea", "a576_uart2_nmea") else quality)
        if (quality.endsWith("_gga_q8")) append(";SIMULATED")
        append(";pos=").append(if ("_gga_q" in quality) "gga" else "rmc")
        append(";tod_ns=").append(timeOfDayNanos ?: "-")
        append(";rmc=").append(when (rmcActive) { true -> "A"; false -> "void"; null -> "-" })
        append(";speed=").append(if (speedMps != null) "rmc" else "-")
        append(";course=").append(if (courseDeg != null) "rmc" else "-")
        append(";hpr_deg=").append(baselineDeg ?: "-")
        append(";hpr_q=").append(hprQuality ?: "-")
        append(";hpr_age_ns=").append(hprAgeNanos ?: "-")
    }
    return Sample("phone.gps", received, utcMillis,
        listOf(latitude, longitude, altitudeM, speedMps, courseDeg, null, null, null), provenance)
}

/** Rejecting motion can reduce distance to zero. The legacy zero-distance check
 * alone is not evidence that an external recording is safe to delete. */
internal class NmeaRecordingEvidence(var usedExternal: Boolean = false) {
    private var missing = false
    private var validSpeeds = 0
    val incomplete get() = usedExternal && (missing || validSpeeds < 2)

    fun observe(update: NmeaUpdate) {
        usedExternal = true
        if (update !is NmeaUpdate.Fix || update.fix.speedMps == null) missing = true
        else validSpeeds++
    }

    fun canDiscard(distanceMeters: Double) = !usedExternal && TripMetrics.isEmptyTrip(distanceMeters)
}

// GGA quality 8 denotes simulation on either transport. HPR QF 8 does not.
// Unknown is not "simulated"; preserve RMC data but don't certify it as real.
internal fun String.isSimulatedGnss() = contains("SIMULATED") || contains("MOCK") ||
    substringBefore(';').endsWith("_nmea_gga_q8")
internal fun String.missingNmeaQuality() = substringBefore(';').endsWith("_nmea")
internal fun String.gnssSummary() = when {
    isSimulatedGnss() -> "模拟定位"
    missingNmeaQuality() -> "仅 RMC，未确认定位质量，不计分"
    contains(";speed=-") -> "有定位，速度不可用"
    else -> substringBefore(';')
}

/** Freshness for display/replay is independent of the GPS card's longer timeout. */
internal fun Sample.freshBaseline(nowNanos: Long): Double? {
    val atAssembly = quality.substringAfter(";hpr_age_ns=", "").substringBefore(';').toLongOrNull() ?: return null
    val limit = NmeaFixAssembler.HPR_MAX_AGE_NANOS
    if (atAssembly !in 0..limit || nowNanos - nanos !in 0..(limit - atAssembly)) return null
    return quality.substringAfter(";hpr_deg=", "").substringBefore(';').toDoubleOrNull()?.takeIf { it in 0.0..360.0 }
}
