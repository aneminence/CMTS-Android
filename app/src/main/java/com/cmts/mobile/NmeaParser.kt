package com.cmts.mobile

import java.time.DateTimeException
import java.time.LocalDate

/**
 * Pure NMEA-0183 helpers. Invalid or empty sentences never become a fix.
 * Coordinates are only produced from checksum-valid GGA (quality > 0) or RMC (status A).
 */
object NmeaParser {
    data class Fields(val talker: String, val type: String, val fields: List<String>, val raw: String)

    data class Gga(
        val utcHms: String,
        val latitude: Double?,
        val longitude: Double?,
        val quality: Int,
        val satsUsed: Int?,
        val hdop: Double?,
        val altitudeM: Double?,
        val hasPosition: Boolean,
    )

    data class Rmc(
        val utcHms: String,
        val statusActive: Boolean,
        val latitude: Double?,
        val longitude: Double?,
        val speedMps: Double?,
        val headingDeg: Double?,
        val utcMillis: Long?,
        val hasPosition: Boolean,
    )

    data class Hpr(val utcNanos: Long, val headingDeg: Double?, val pitchDeg: Double?, val rollDeg: Double?, val quality: Int?)

    fun checksumValid(sentence: String): Boolean {
        val start = sentence.indexOf('$')
        val star = sentence.lastIndexOf('*')
        if (start < 0 || star <= start + 1 || star + 3 > sentence.length) return false
        val body = sentence.substring(start + 1, star)
        val given = sentence.substring(star + 1, star + 3)
        val expected = given.toIntOrNull(16) ?: return false
        var xor = 0
        for (ch in body) xor = xor xor ch.code
        return xor == expected
    }

    fun looksLikeNmea(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.startsWith('$') && trimmed.length >= 8 && checksumValid(trimmed)
    }

    fun split(line: String): Fields? {
        val trimmed = line.trim()
        if (!checksumValid(trimmed)) return null
        val body = trimmed.substring(1, trimmed.lastIndexOf('*'))
        val parts = body.split(',')
        val head = parts.firstOrNull() ?: return null
        if (head.length < 5) return null
        return Fields(head.substring(0, 2), head.substring(2), parts.drop(1), trimmed)
    }

    /** Packed ddmm.mmmm / dddmm.mmmm plus hemisphere to signed degrees; empty or out of range is null. */
    fun parseHemisphereDegrees(raw: String, hemi: String): Double? {
        if (raw.isBlank() || hemi.isBlank()) return null
        val h = hemi.uppercase()
        val sign = when (h) {
            "N", "E" -> 1.0
            "S", "W" -> -1.0
            else -> return null
        }
        val value = raw.toDoubleOrNull() ?: return null
        if (!value.isFinite() || value < 0.0) return null
        val intPart = raw.substringBefore('.')
        if (intPart.length < 3) return null
        val degrees = kotlin.math.floor(value / 100.0)
        val minutes = value - degrees * 100.0
        if (minutes >= 60.0) return null
        val result = sign * (degrees + minutes / 60.0)
        val abs = kotlin.math.abs(result)
        return when (h) {
            "N", "S" -> result.takeIf { abs <= 90.0 }
            else -> result.takeIf { abs <= 180.0 }
        }
    }

    fun knotsToMps(knots: Double): Double = knots * 1852.0 / 3600.0

    fun parseGga(fields: List<String>): Gga? {
        if (fields.size < 6) return null
        val quality = fields[5].toIntOrNull() ?: return null
        val lat = parseHemisphereDegrees(fields.getOrElse(1) { "" }, fields.getOrElse(2) { "" })
        val lon = parseHemisphereDegrees(fields.getOrElse(3) { "" }, fields.getOrElse(4) { "" })
        val sats = fields.getOrNull(6)?.takeIf { it.isNotBlank() }?.toIntOrNull()
        val hdop = fields.getOrNull(7)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val alt = fields.getOrNull(8)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        return Gga(fields[0], lat, lon, quality, sats, hdop, alt, quality > 0 && lat != null && lon != null)
    }

    fun parseRmc(fields: List<String>): Rmc? {
        if (fields.size < 2) return null
        val active = fields[1].equals("A", ignoreCase = true)
        val lat = parseHemisphereDegrees(fields.getOrElse(2) { "" }, fields.getOrElse(3) { "" })
        val lon = parseHemisphereDegrees(fields.getOrElse(4) { "" }, fields.getOrElse(5) { "" })
        val speed = fields.getOrNull(6)?.takeIf { decimal.matches(it) }?.toDoubleOrNull()
            ?.takeIf { active && it.isFinite() && it >= 0.0 }
            ?.let { knotsToMps(it) }?.takeIf { it.isFinite() }
        val heading = fields.getOrNull(7)?.takeIf { decimal.matches(it) }?.toDoubleOrNull()?.takeIf { active && it in 0.0..360.0 }
        val utc = parseUtc(fields[0], fields.getOrElse(8) { "" })
        return Rmc(fields[0], active, lat, lon, speed, heading, utc, active && lat != null && lon != null)
    }

    fun parseHpr(fields: List<String>): Hpr? {
        // Unicore N4, GPHPR table: UTC, baseline azimuth, pitch, roll, solution quality.
        val time = timeOfDayNanos(fields.firstOrNull() ?: return null) ?: return null
        fun num(i: Int) = fields.getOrNull(i)?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val quality = fields.getOrNull(4)?.toIntOrNull()
        val heading = num(1)?.takeIf { it in 0.0..360.0 && quality in hprQualities }
        return Hpr(time, heading, num(2), num(3), quality)
    }

    private val hprQualities = setOf(1, 2, 4, 5, 6, 7, 8, 9)

    fun parseGsvVisible(fields: List<String>): Int? =
        fields.getOrNull(2)?.toIntOrNull()?.takeIf { it >= 0 }

    private val decimal = Regex("""[0-9]+(?:\.[0-9]+)?""")
    private val hmsFormat = Regex("""[0-9]{6}(?:\.[0-9]{1,9}0*)?""")
    private val dateFormat = Regex("""[0-9]{6}""")

    // Avoid binary fractional-second truncation; do not bucket adjacent observations.
    internal fun timeOfDayNanos(hms: String): Long? {
        if (!hmsFormat.matches(hms)) return null
        val hour = hms.substring(0, 2).toInt()
        val minute = hms.substring(2, 4).toInt()
        val second = hms.substring(4, 6).toInt()
        if (hour >= 24 || minute >= 60 || second >= 60) return null
        val fraction = hms.substringAfter('.', "").take(9).padEnd(9, '0').toLong()
        return (hour * 3600 + minute * 60 + second) * 1_000_000_000L + fraction
    }

    fun parseUtc(hms: String, dmy: String): Long? {
        val time = timeOfDayNanos(hms) ?: return null
        if (!dateFormat.matches(dmy)) return null
        val year = dmy.substring(4).toInt()
        val day = try {
            LocalDate.of(year + if (year >= 80) 1900 else 2000,
                dmy.substring(2, 4).toInt(), dmy.substring(0, 2).toInt())
        } catch (_: DateTimeException) {
            return null
        }
        return day.toEpochDay() * 86_400_000L + time / 1_000_000L
    }
}

data class NmeaFix(
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double?,
    val speedMps: Double?,
    val headingDeg: Double?,
    val utcMillis: Long?,
    val satsUsed: Int?,
    val satsVisible: Int?,
    val quality: String,
    val courseDeg: Double?,
    val baselineDeg: Double?,
    val timeOfDayNanos: Long?,
    val rmcActive: Boolean?,
    val hprQuality: Int?,
    val hprAgeNanos: Long?,
    val receivedNanos: Long,
    val hprOffsetNanos: Long? = null,
)

sealed class NmeaUpdate {
    data class Fix(val fix: NmeaFix) : NmeaUpdate() {
        val receivedNanos get() = fix.receivedNanos
    }
    data class NoFix(val reason: String) : NmeaUpdate()
    data object Ignored : NmeaUpdate()
}

/** Combines GGA / RMC / HPR / GSV into at most one fix per NMEA epoch. A void or empty sentence never reuses an older fix. */
class NmeaFixAssembler(private val elapsedNanos: () -> Long = { System.nanoTime() }) {
    companion object {
        const val MERGE_WINDOW_NANOS = 25_000_000L
        const val HPR_MAX_AGE_NANOS = 250_000_000L
        private const val HALF_DAY = 43_200_000_000_000L
    }

    private class Epoch(
        val time: Long?,
        val firstNanos: Long,
        var gga: NmeaParser.Gga? = null,
        var rmc: NmeaParser.Rmc? = null,
        var ggaVoid: Boolean = false,
        var emitted: Boolean = false,
        var provisional: Boolean = false,
    )

    private data class ReceivedHpr(val hpr: NmeaParser.Hpr, val nanos: Long)

    private var epoch: Epoch? = null
    private var latestTime: Long? = null
    private var latestDay: Long? = null
    private val headings = linkedMapOf<Long, ReceivedHpr>()
    private val visibleByTalker = mutableMapOf<String, Int>()

    // Capture may wait briefly for HPR when it follows GGA/RMC on the serial wire.
    val pendingSince: Long? get() = epoch?.takeUnless { it.emitted || it.ggaVoid }?.firstNanos

    internal val pendingDelayMs: Long? get() {
        val current = epoch ?: return null
        if (pendingSince == null) return null
        // Give a missing GGA/RMC counterpart more time than the optional HPR.
        // A different UTC always flushes the previous epoch immediately.
        val limit = if (current.gga != null && current.rmc != null) MERGE_WINDOW_NANOS else HPR_MAX_AGE_NANOS
        return (limit - (elapsedNanos() - current.firstNanos)).coerceAtLeast(0L) / 1_000_000L
    }

    fun onLine(line: String, waitForHpr: Boolean = false, receivedNanos: Long = elapsedNanos()): List<NmeaUpdate> {
        val parsed = NmeaParser.split(line) ?: return emptyList()
        val now = receivedNanos
        return when (parsed.type) {
            "GGA" -> {
                val gga = NmeaParser.parseGga(parsed.fields) ?: return emptyList()
                val out = mutableListOf<NmeaUpdate>()
                val current = enterEpoch(gga.utcHms, null, now, out, gga.hasPosition) ?: return out + NmeaUpdate.Ignored
                if (current.emitted) {
                    return out + if (gga.hasPosition) NmeaUpdate.Ignored else NmeaUpdate.NoFix("GGA 未锁定")
                }
                current.gga = gga
                if (!gga.hasPosition) {
                    current.ggaVoid = true
                    out += NmeaUpdate.NoFix(if (gga.quality <= 0) "GGA 未锁定" else "GGA 坐标为空")
                } else {
                    emitIfComplete(current, waitForHpr)?.let { out += it }
                }
                out
            }
            "RMC" -> {
                val rmc = NmeaParser.parseRmc(parsed.fields) ?: return emptyList()
                val out = mutableListOf<NmeaUpdate>()
                // Void motion never advances the trusted calendar date. A syntactically
                // valid UTC may still date the GGA if it agrees with the known day.
                val current = enterEpoch(rmc.utcHms, rmc.utcMillis?.takeIf { rmc.statusActive }, now, out, rmc.statusActive)
                    ?: return out + NmeaUpdate.Ignored
                if (current.emitted) {
                    return out + if (rmc.statusActive) NmeaUpdate.Ignored else NmeaUpdate.NoFix("RMC 状态无效")
                }
                current.rmc = if (!rmc.statusActive && rmc.utcMillis?.div(86_400_000L) != latestDay) {
                    rmc.copy(utcMillis = null)
                } else rmc
                if (waitForHpr && !rmc.statusActive && current.gga?.hasPosition == true && current.time !in headings) {
                    // Invalidate motion immediately even while awaiting independent HPR.
                    out += NmeaUpdate.NoFix("RMC 状态无效")
                } else if (!rmc.hasPosition && current.gga?.hasPosition != true) {
                    out += NmeaUpdate.NoFix(if (!rmc.statusActive) "RMC 状态无效" else "RMC 坐标为空")
                } else if (current.ggaVoid) {
                    out += NmeaUpdate.NoFix(
                        if (current.gga?.quality ?: 0 <= 0) "GGA 未锁定" else "GGA 坐标为空",
                    )
                } else {
                    emitIfComplete(current, waitForHpr)?.let { out += it }
                }
                out
            }
            "HPR" -> {
                val hpr = NmeaParser.parseHpr(parsed.fields) ?: return emptyList()
                // A matching UTC is required even when arrival times are very close.
                // A late heading cannot overwrite a newer one or cause a second fix.
                headings[hpr.utcNanos] = ReceivedHpr(hpr, now)
                if (headings.size > 8) headings.remove(headings.keys.first())
                val current = epoch
                if (current != null && current.time == hpr.utcNanos) {
                    listOfNotNull(emitIfComplete(current, waitForHpr))
                } else emptyList()
            }
            "GSV" -> {
                NmeaParser.parseGsvVisible(parsed.fields)?.let { visibleByTalker[parsed.talker] = it }
                emptyList()
            }
            else -> emptyList()
        }
    }

    /** Reads the current fix while leaving it available to the live stream. */
    fun pendingFix(): NmeaUpdate.Fix? {
        val current = epoch ?: return null
        if (current.emitted) return null
        val fix = buildFix(current, consumeHeading = false) ?: return null
        return NmeaUpdate.Fix(fix)
    }

    /** Emits a pending GGA-only or RMC-only epoch. Safe to call at stream end. */
    fun flush(): List<NmeaUpdate> {
        val current = epoch ?: return emptyList()
        if (current.emitted) return emptyList()
        current.emitted = true
        val fix = buildFix(current) ?: return emptyList()
        return listOf(NmeaUpdate.Fix(fix))
    }

    // GGA has no date. Anchor its nearest-day rollover to the last dated RMC, but
    // never synthesize a date on an undated fix. Keep the watermark after flush.
    private fun enterEpoch(hms: String, utcMillis: Long?, now: Long, out: MutableList<NmeaUpdate>, trusted: Boolean): Epoch? {
        val current = epoch
        val time = NmeaParser.timeOfDayNanos(hms)
        if (time == null) {
            if (hms.isNotBlank()) return null
            if (current != null && current.time == null && now - current.firstNanos in 0..MERGE_WINDOW_NANOS) {
                return current
            }
        } else {
            val prev = latestTime
            val date = utcMillis?.div(86_400_000L)
            val anchor = latestDay
            val delta = if (prev == null) 0L else time - prev
            val rollover = when {
                delta < -HALF_DAY -> 1L
                delta > HALF_DAY -> -1L
                else -> 0L
            }
            val days = if (date != null && anchor != null) date - anchor else rollover
            // Unlocked receivers can reset their time to zero before noon as well.
            // Let that explicit invalidation through without advancing the watermark.
            val resetClock = !trusted && time == 0L
            if (!resetClock && (days < 0 || (days == 0L && delta < 0L))) return null
            val same = prev != null && days == 0L && delta == 0L
            // A void sentence can join its counterpart but cannot move the watermark.
            if (trusted) {
                latestDay = date ?: anchor?.plus(days)
                latestTime = time
            }
            if (same) return current?.takeIf { it.time == time }
            if (current?.time == time && current.provisional) {
                if (trusted) current.provisional = false
                return current
            }
        }
        out += flush()
        return Epoch(time, now, provisional = !trusted).also { epoch = it }
    }

    private fun emitIfComplete(epoch: Epoch, waitForHpr: Boolean): NmeaUpdate? {
        if (epoch.emitted) return null
        if (epoch.gga == null || epoch.rmc == null) return null
        if (waitForHpr && epoch.time != null && epoch.time !in headings) return null
        val fix = buildFix(epoch) ?: return null
        epoch.emitted = true
        return NmeaUpdate.Fix(fix)
    }

    private fun visibleCount(): Int? {
        if (visibleByTalker.isEmpty()) return null
        visibleByTalker["GN"]?.let { return it }
        return visibleByTalker.values.sum()
    }

    private fun buildFix(epoch: Epoch, consumeHeading: Boolean = true): NmeaFix? {
        if (epoch.ggaVoid) return null
        val gga = epoch.gga
        val rmc = epoch.rmc
        val lat = when {
            gga?.hasPosition == true -> gga.latitude
            rmc?.hasPosition == true -> rmc.latitude
            else -> null
        }
        val lon = when {
            gga?.hasPosition == true -> gga.longitude
            rmc?.hasPosition == true -> rmc.longitude
            else -> null
        }
        if (lat == null || lon == null) return null
        val timed = epoch.time?.let { if (consumeHeading) headings.remove(it) else headings[it] }
        val age = timed?.let { elapsedNanos() - it.nanos }
        val baseline = timed?.hpr?.headingDeg?.takeIf { age != null && age in 0..HPR_MAX_AGE_NANOS }
        // Zero-speed COG is not an orientation measurement, even if a receiver repeats it.
        val course = rmc?.headingDeg?.takeIf { (rmc.speedMps ?: 0.0) > 0.0 }
        val quality = buildString {
            append("um982_nmea")
            if (gga != null) append("_gga_q").append(gga.quality)
        }
        return NmeaFix(
            latitude = lat,
            longitude = lon,
            altitudeM = gga?.altitudeM,
            speedMps = rmc?.speedMps,
            // Legacy preferred display angle; never feed this mixed field into motion consumers.
            headingDeg = baseline ?: course,
            courseDeg = course,
            baselineDeg = baseline,
            timeOfDayNanos = epoch.time,
            rmcActive = rmc?.statusActive,
            hprQuality = timed?.hpr?.quality,
            hprAgeNanos = age,
            hprOffsetNanos = timed?.let { it.nanos - epoch.firstNanos },
            receivedNanos = epoch.firstNanos,
            utcMillis = rmc?.utcMillis,
            satsUsed = gga?.satsUsed,
            satsVisible = visibleCount(),
            quality = quality,
        )
    }
}

object NmeaPortSelector {
    const val PREFERRED_PORT = 3

    fun choose(portsWithNmea: Set<Int>, preferred: Int = PREFERRED_PORT): Int? {
        if (preferred in portsWithNmea) return preferred
        return portsWithNmea.filter { it >= 0 }.minOrNull()
    }
}

/** Accumulates raw UART bytes into complete NMEA lines. */
class NmeaLineBuffer(private val limit: Int = 8192) {
    private val buffer = StringBuilder()

    fun append(data: ByteArray): List<String> {
        buffer.append(data.toString(Charsets.US_ASCII))
        if (buffer.length > limit) buffer.delete(0, buffer.length - limit)
        val text = buffer.toString()
        val lines = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\n' || ch == '\r') {
                val line = text.substring(start, i).trim()
                if (line.isNotEmpty()) lines += line
                while (i < text.length && (text[i] == '\n' || text[i] == '\r')) i++
                start = i
            } else {
                i++
            }
        }
        buffer.setLength(0)
        if (start < text.length) buffer.append(text.substring(start))
        return lines
    }
}
