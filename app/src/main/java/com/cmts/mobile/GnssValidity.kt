package com.cmts.mobile

/** Event channel, not a position observation. No UTC, coordinates or speed. */
internal const val GNSS_GAP = "gnss.gap"

internal fun gnssGap(nanos: Long, source: GnssSource, reason: String) =
    Sample(GNSS_GAP, nanos, null, listOf(null), source.recordingSource + ";" + reason)

/** Elapsed-realtime deadlines. Only a newly accepted fix can renew a lease;
 * never IMU/serial activity or an untrusted receiver calendar. */
internal object GnssValidity {
    // Allow one missed 1 Hz observation plus 0.5 s scheduling / serial jitter.
    const val USB_NS = 2_500_000_000L
    const val UART_NS = 3_000_000_000L

    fun expired(gps: Sample, now: Long): Boolean {
        val timeout = when {
            gps.quality.contains("um982_nmea") -> USB_NS
            gps.quality.contains("a576_uart2_nmea") -> UART_NS
            else -> return false // Phone provider owns its own policy.
        }
        return now - gps.nanos >= timeout
    }
}
