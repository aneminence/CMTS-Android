package com.cmts.mobile

import org.junit.Assert.*
import org.junit.Test

internal fun nmea(body: String): String = "\$$body*%02X".format(body.fold(0) { a, b -> a xor b.code })
internal fun ggaAt(time: String) = nmea("GNGGA,$time,3000.0,N,12000.0,E,1,12,1.0,22.0,M,0,M,,")
internal fun rmcAt(time: String, status: String = "A", date: String = "141226", speed: String = "36", course: String = "44") =
    nmea("GNRMC,$time,$status,3000.1,N,12000.1,E,$speed,$course,$date,,,")
internal fun hprAt(time: String, heading: String = "25", q: Int = 4) = nmea("GNHPR,$time,$heading,1.0,0.0,$q")
internal fun NmeaFixAssembler.feed(vararg lines: String) =
    lines.flatMap { onLine(it) }.filterIsInstance<NmeaUpdate.Fix>().map { it.fix }

class NmeaValidityTest {
    @Test fun voidClockCannotAdvanceTrustedDayOrTime() {
        for (badTime in listOf("000000", "160000")) {
            for (bad in listOf(rmcAt(badTime, "V"), nmea("GNGGA,$badTime,,,,,0,00,99.99,,,,,,"))) {
                val a = NmeaFixAssembler()
                a.feed(ggaAt("150000"), rmcAt("150000")).single()
                assertTrue(a.onLine(bad).any { it is NmeaUpdate.NoFix })
                val recovered = a.feed(rmcAt("150001"), ggaAt("150001")).single()
                assertEquals(18.52, recovered.speedMps!!, 1e-9)
                assertEquals(22.0, recovered.altitudeM!!, 0.0)
            }
        }
    }

    @Test fun baselineExpiresFromHprArrivalEvenAfterWaitingForRmc() {
        for (delay in listOf(0L, 50_000_000L)) {
            var now = 0L
            val a = NmeaFixAssembler { now }
            a.onLine(ggaAt("150000"))
            now = delay
            a.onLine(hprAt("150000"))
            now = 250_000_000L
            val fix = (a.flush().single() as NmeaUpdate.Fix).fix
            val gps = fix.gpsSample(fix.receivedNanos, board = false)
            assertEquals(25.0, gps.freshBaseline(now + delay))
            assertNull(gps.freshBaseline(now + delay + 1))
        }
    }

    @Test fun duplicateRmcDoesNotBreakContinuousMotion() {
        val a = NmeaFixAssembler()
        val evidence = NmeaRecordingEvidence()
        for (time in listOf("150000", "150001")) {
            a.onLine(ggaAt(time)).forEach(evidence::observe)
            a.onLine(rmcAt(time)).forEach(evidence::observe)
            a.onLine(rmcAt(time)).forEach(evidence::observe)
        }
        assertFalse(evidence.incomplete)
        a.onLine(rmcAt("150002", "V")).forEach(evidence::observe)
        assertTrue(evidence.incomplete)
    }

    @Test fun exactMixedPrecisionInBothOrdersAndAcrossMidnight() {
        for (reverse in listOf(false, true)) {
            val a = NmeaFixAssembler()
            val fixes = mutableListOf<NmeaFix>()
            for (i in -1..19) {
                val time = if (i < 0) "235959.95" else if (i == 0) "000000" else "000000.%02d".format(i * 5)
                val other = if (i == 0) "000000.000" else time + "0"
                val pair = listOf(ggaAt(time), rmcAt(other, date = if (i < 0) "131226" else "141226"))
                fixes += a.feed(*(if (reverse) pair.reversed() else pair).toTypedArray())
            }
            fixes += a.flush().filterIsInstance<NmeaUpdate.Fix>().map { it.fix }
            assertEquals(21, fixes.size)
            assertTrue(fixes.all { it.altitudeM == 22.0 && it.speedMps != null })
            fixes.zipWithNext().forEach { (a, b) -> assertEquals(50L, b.utcMillis!! - a.utcMillis!!) }
        }
    }

    @Test fun zeroPaddedSubMillisecondClockDoesNotAliasNeighbours() {
        val a = NmeaFixAssembler()
        val times = listOf("000000.0001", "000000.0002")
        val fixes = times.flatMap { a.feed(ggaAt(it), rmcAt(it + "00")) } + a.flush().filterIsInstance<NmeaUpdate.Fix>().map { it.fix }
        assertEquals(2, fixes.size)
        assertTrue(fixes.all { it.speedMps != null && it.altitudeM != null })
    }

    @Test fun voidRmcKeepsGgaButNotCourseOrSpeedInEitherOrder() {
        val v = rmcAt("100000", "V")
        for (first in listOf(true, false)) {
            val a = NmeaFixAssembler()
            val g = ggaAt("100000")
            val result = if (first) a.feed(v, g) else a.feed(g, v)
            val fix = (result + a.flush().filterIsInstance<NmeaUpdate.Fix>().map { it.fix }).single()
            assertEquals(30.0, fix.latitude, 0.0)
            assertNull(fix.speedMps)
            assertNull(fix.headingDeg)
            assertTrue(a.flush().isEmpty())
            assertEquals(18.52, a.feed(ggaAt("100001"), rmcAt("100001")).single().speedMps!!, 1e-9)
        }
    }

    @Test fun hprMustMatchEpochQualityAndFreshness() {
        var now = 0L
        val a = NmeaFixAssembler { now }
        fun fix(t: String) = a.feed(ggaAt(t), rmcAt(t)).single()
        a.onLine(hprAt("092500.000"))
        assertEquals(25.0, fix("092500.00").headingDeg!!, 0.0)
        now += 3_600_000_000_000
        assertEquals(44.0, fix("102500").headingDeg!!, 0.0)
        a.onLine(hprAt("102502", "26"))
        assertEquals(44.0, fix("102501").headingDeg!!, 0.0)
        a.onLine(hprAt("102500", "27"))
        assertEquals(26.0, fix("102502").headingDeg!!, 0.0)
        a.onLine(hprAt("102503", "21", q = 0))
        assertEquals(44.0, fix("102503").headingDeg!!, 0.0)
        a.onLine(hprAt("102504", "23"))
        now += 3_600_000_000_000
        assertEquals(44.0, fix("102504").headingDeg!!, 0.0)
        a.onLine(hprAt("102505", "30"))
        assertEquals(30.0, fix("102505").headingDeg!!, 0.0)
    }

    @Test fun lateSentencesMustNotProduceDuplicateFixOrRollBackAtMidnight() {
        val a = NmeaFixAssembler()
        val fixes = a.feed(ggaAt("235959.95"), rmcAt("235959.95", date = "131226"),
            ggaAt("000000"), rmcAt("000000"), rmcAt("235959.95", date = "131226"),
            ggaAt("235959.95"), ggaAt("000000.05"), rmcAt("000000.05"))
        assertEquals(3, fixes.size)
    }

    @Test fun rejectMalformedTimeAndCalendarRollover() {
        assertNull(NmeaParser.parseUtc("123456.00", "310226"))
        assertNull(NmeaParser.parseUtc("123456e0", "141226"))
        assertNull(NmeaParser.parseUtc("1234NaN", "141226"))
        assertEquals(50L, NmeaParser.parseUtc("123456.050", "141226")!! - NmeaParser.parseUtc("123456", "141226")!!)
    }
}
