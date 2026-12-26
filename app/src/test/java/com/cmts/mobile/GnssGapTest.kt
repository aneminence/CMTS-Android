package com.cmts.mobile

import com.cmts.mobile.performance.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.StringWriter

class GnssGapTest {
    @get:Rule val temp = TemporaryFolder()

    private val second = 1_000_000_000L
    private fun fix(t: Long) = Sample("phone.gps", t, 1700000000000L + t / 1_000_000,
        listOf(30.0, 120.0, 22.0, 10.0, 44.0, null, null, null), "um982_nmea_gga_q1")
    private fun gap(t: Long) = Sample("gnss.gap", t, null, listOf(null), "um982_usb;timeout")

    private fun recording(): File {
        val dir = temp.newFolder()
        val writer = SessionCsvWriter(File(dir, "samples.csv").bufferedWriter(), { 100_000_000L }, { throw it })
        listOf(fix(0), fix(second), Sample("phone.satellites", second, null, listOf(11.0, 10.0)),
            gap(3 * second), Sample("vehicle.accel", 4 * second, null, listOf(0.3, 0.0, 9.8)),
            fix(5 * second), fix(6 * second)).forEachIndexed { i, s -> writer.append(s, i + 1L, s.nanos) }
        writer.close()
        File(dir, "closed.marker").writeText("1")
        return dir
    }

    @Test fun replayClearsAllPositionChannelsButKeepsImuAndTheFirstRecoveryFix() {
        val session = recording()
        val frames = Replay.read(session).frames
        val missing = frames.single { it.nanos == 4 * second }.samples
        assertEquals(0.3, missing["vehicle.accel"]!!.values[0])
        assertNull(missing["phone.gps"])
        assertNull(missing["phone.satellites"])
        assertEquals(10.0, frames.single { it.nanos == 5 * second }.samples["phone.gps"]!!.values[3])
        val out = StringWriter()
        assertEquals(4, Vbo.export(session, out))
        val data = Vbo.read(out.toString().reader())
        val column = data.columns.indexOf("CMTS_remote_distance")
        assertTrue(column >= 0)
        assertEquals(listOf(1.0, 1.0, 2.0, 1.0), data.rows.map { it[column] })
        assertEquals(listOf(36.0, 36.0, 36.0, 36.0), data.rows.map { it[data.columns.indexOf("velocity")] })
    }

    @Test fun catalogRebuildNeverIntegratesAcrossTheFourSecondGap() {
        val record = SessionCatalog.ensureMetrics(recording())
        assertEquals(20.0, record.distanceMeters!!, 1e-9)
        assertEquals(2 * second, record.movingDurationNs)
    }

    @Test fun closedSessionScoringDistinguishesGapFromZero() {
        val raw = readSessionScoreInput(recording()).value
        assertEquals(5, raw.size)
        assertTrue(raw[1].valid && raw[3].valid)
        assertFalse(raw[2].valid)
        assertNull(raw[2].speedMps)
        assertNull(raw[2].utcMillis)
        assertEquals("gnss.gap", raw[2].rawReference)
    }

    @Test fun shortExplicitLossCannotBridgeAnActivePerformanceRun() {
        val cfg = PerformanceConfig(PerformanceMode.ACCEL_0_TO_X, 0.0, 60.0)
        val raw = (0L..26L).map { i ->
            val n = 50_000_000L * i
            val speed = if (i < 22) 0.0 else if (i < 25) 5.0 else 20.0
            SpeedSample("phone.gps", "gnss", i, "test", n, n, speedMps = speed)
        }
        assertEquals(PerformancePhase.Completed, PerformanceEngine().recompute(cfg, raw).phase)
        val interrupted = raw.toMutableList()
        interrupted[24] = raw[24].copy(speedMps = null, valid = false, rawReference = "gnss.gap")
        val result = PerformanceEngine().recompute(cfg, interrupted)
        assertEquals(PerformancePhase.Invalid, result.phase)
        assertTrue(QualityReason.SAMPLE_GAP in result.reasons)
    }

    @Test fun explicitLossOnFrozenUtcRevokesButReplayedOldLossDoesNot() {
        for (line in listOf(rmcAt("120002", "V"), nmea("GNGGA,120002,,,,,0,00,99.99,,,,,,"))) {
            val a = NmeaFixAssembler()
            a.feed(ggaAt("120002"), rmcAt("120002")).single()
            assertTrue(a.onLine(rmcAt("120001", "V")).none { it is NmeaUpdate.NoFix })
            assertTrue(a.onLine(line).any { it is NmeaUpdate.NoFix })
            assertTrue(a.feed(ggaAt("120002"), rmcAt("120002")).isEmpty())
            assertEquals(18.52, a.feed(ggaAt("120003"), rmcAt("120003")).single().speedMps!!, 1e-9)
        }
    }

    @Test fun usbTimeoutIsBasedOnLocalArrivalNotReceiverClockAndDoesNotReplaceBoardTimeout() {
        for (q in listOf("um982_nmea_gga_q1", "SIMULATED_um982_nmea", "a576_uart2_nmea_gga_q8")) {
            val gps = fix(second).copy(utcMillis = null, quality = q)
            val deadline = if (q.startsWith("a576")) 3 * second else 2_500_000_000L
            assertFalse(GnssValidity.expired(gps, second + 2_100_000_000L))
            assertFalse(GnssValidity.expired(gps, second + deadline - 1))
            assertTrue(GnssValidity.expired(gps, second + deadline))
        }
        assertFalse(GnssValidity.expired(fix(0).copy(quality = "provider_reported"), 60 * second))
    }

    @Test fun sealedShortLossCannotTurnIntoACompletionOnRecompute() {
        val repo = PerformanceRepository(temp.newFolder())
        val cfg = PerformanceConfig(PerformanceMode.ACCEL_0_TO_X, 0.0, 60.0)
        val h = repo.createAttempt(cfg)
        val engine = PerformanceEngine()
        engine.onEvent(EngineEvent.Arm(cfg))
        for (i in 0L..24L) {
            val n = 50_000_000L * i
            val speed = if (i < 22) 0.0 else if (i == 24L) null else 5.0
            val row = SpeedSample("phone.gps", "gnss", i, "test", n, n, speedMps = speed,
                valid = speed != null, rawReference = if (speed == null) "gnss.gap" else null)
            repo.appendSample(h, row)
            engine.onEvent(EngineEvent.Sample(row))
        }
        val original = engine.snapshot().result!!
        assertEquals(PerformancePhase.Invalid, original.phase)
        repo.writeResult(h, original)
        val (version, replayed) = repo.recompute(h.dir)
        assertEquals(2, version)
        assertEquals(original.phase, replayed.phase)
        assertTrue(QualityReason.SAMPLE_GAP in replayed.reasons)
    }

    @Test fun invalidClockResetInMorningCannotLeaveLastSpeedLive() {
        for (line in listOf(rmcAt("000000", "V"), nmea("GNGGA,000000,,,,,0,00,99.99,,,,,,"))) {
            val a = NmeaFixAssembler()
            a.feed(ggaAt("100000"), rmcAt("100000")).single()
            assertTrue(a.onLine(line).any { it is NmeaUpdate.NoFix })
            assertEquals(18.52, a.feed(ggaAt("100001"), rmcAt("100001")).single().speedMps!!, 1e-9)
        }
    }

    @Test fun untimedPositionMustNotBridgeAdjacentExportedFixes() {
        for (timed in listOf(true, false)) {
            val dir = temp.newFolder()
            val missing = fix(second * 2).copy(utcMillis = if (timed) 1700000002000L else null,
                values = listOf(30.0, 120.0, 22.0, null, null, null, null, null))
            val rows = listOf(fix(0L), fix(second), missing, fix(5 * second), fix(6 * second))
            File(dir, "samples.csv").writeText(SessionCsvWriter.HEADER + "\n" +
                rows.mapIndexed { i, s -> s.csv(i + 1L, s.nanos) }.joinToString("\n"))
            File(dir, "closed.marker").writeText("1")
            val out = StringWriter()
            assertEquals(if (timed) 5 else 4, Vbo.export(dir, out))
            val data = Vbo.read(out.toString().reader())
            val column = data.columns.indexOf("CMTS_remote_distance")
            assertTrue(column >= 0)
            val markers = data.rows.map { it[column] }
            assertEquals(if (timed) listOf(1.0, 1.0, 3.0, 2.0, 1.0) else listOf(1.0, 1.0, 2.0, 1.0), markers)
        }
    }

    @Test fun isolatedFixesAcrossExplicitLossCannotProveStationarityWhenRebuilding() {
        val dir = temp.newFolder()
        val rows = listOf(fix(0), gap(second), fix(2 * second))
        File(dir, "samples.csv").writeText(SessionCsvWriter.HEADER + "\n" +
            rows.mapIndexed { i, s -> s.csv(i + 1L, s.nanos) }.joinToString("\n"))
        File(dir, "closed.marker").writeText("1")
        val record = SessionCatalog.ensureMetrics(dir)
        assertNull(record.distanceMeters)
        assertEquals(TripMetrics.DistanceStatus.INSUFFICIENT, record.distanceStatus)
        assertFalse(SessionCatalog.needsMetrics(record))
    }
}
