package com.cmts.mobile

import com.cmts.mobile.performance.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.StringWriter

class NmeaSampleTest {
    @Test fun stopSnapshotPreservesBaselineForLiveEpoch() {
        val parser = NmeaFixAssembler { 123L }
        parser.onLine(rmcAt("120000"), waitForHpr = true)
        parser.onLine(hprAt("120000"))
        val tail = checkNotNull(parser.pendingFix()).fix
        val sample = tail.gpsSample(tail.receivedNanos, board = true)
        assertEquals(44.0, sample.values[4])
        assertEquals(25.0, sample.freshBaseline(123L))
        val live = parser.onLine(ggaAt("120000"), waitForHpr = true).single() as NmeaUpdate.Fix
        assertEquals(25.0, live.fix.baselineDeg)
        assertTrue(parser.flush().isEmpty())
    }

    private val stopped = TripMetrics.Snapshot(1_000_000_000L, 0L, 0.0, TripMetrics.DistanceStatus.STATIONARY)

    @get:Rule val temp = TemporaryFolder()

    @Test fun singleVoidSpikeCannotFinishZeroToSixtyOrEnterExport() {
        for (status in listOf("V", "A")) {
            val a = NmeaFixAssembler()
            val session = temp.newFolder()
            val csv = File(session, "samples.csv")
            val writer = SessionCsvWriter(csv.bufferedWriter(), { 100_000_000L }, { throw it })
            val raw = (0..26).map { i ->
                val t = "1200%02d.%03d".format(i / 20, i % 20 * 50)
                val knots = when (i) { in 0..21 -> "0"; 24 -> "36"; else -> "10" }
                val n = i * 50_000_000L
                val fix = a.feed(ggaAt(t), rmcAt(t, if (i == 24) status else "A", speed = knots)).single()
                val gps = fix.gpsSample(n, false)
                writer.append(gps, i.toLong(), n)
                val v = gps.values[3]
                SpeedSample(gps.source, "gnss", i.toLong(), "test", n, n, gps.utcMillis, v, valid = v != null)
            }
            writer.close()
            File(session, "closed.marker").writeText("1")
            val out = StringWriter()
            assertEquals(27, Vbo.export(session, out))
            val data = Vbo.read(out.toString().reader())
            val v = data.rows[24][data.columns.indexOf("velocity")]
            val cfg = PerformanceConfig(PerformanceMode.ACCEL_0_TO_X, 0.0, 60.0)
            val result = PerformanceEngine().recompute(cfg, raw)
            if (status == "V") {
                assertTrue(v.isNaN())
                assertNotEquals(PerformancePhase.Completed, result.phase)
                assertTrue(QualityReason.INVALID_SPEED in result.reasons)
            } else {
                assertEquals(66.672, v, 1e-9)
                assertEquals(PerformancePhase.Completed, result.phase)
            }
        }
    }

    @Test fun reverseAndStopNeverInjectAntennaAzimuthAsCourse() {
        val a = NmeaFixAssembler { 123L }
        for ((time, speed) in listOf("100000" to "36", "100001" to "0")) {
            val fix = a.feed(hprAt(time, "25"), rmcAt(time, speed = speed, course = "205"), ggaAt(time)).single()
            for (board in listOf(false, true)) {
                val gps = fix.gpsSample(555, board)
                assertEquals(if (speed == "0") null else 205.0, gps.values[4])
                assertTrue(gps.quality.contains("hpr_deg=25.0"))
                assertTrue(gps.quality.contains("hpr_age_ns=0"))
                assertEquals(25.0, gps.freshBaseline(555L)!!, 0.0)
                assertNull(gps.freshBaseline(250_000_556L))
                assertTrue(gps.quality.startsWith(if (board) "a576_uart2_nmea" else "um982_nmea"))
                assertEquals(14, gps.csv(1, 555).split(',').size)
            }
        }
    }

    @Test fun datedVoidCannotPoisonRecoveryOrProduceFictitiousUtc() {
        val a = NmeaFixAssembler()
        assertNotNull(a.feed(ggaAt("100000"), rmcAt("100000")).single().utcMillis)
        val gap = a.feed(ggaAt("100001"), rmcAt("100001", "V", "151226")).single()
        assertNull(gap.utcMillis)
        assertNull(gap.speedMps)
        assertEquals(18.52, a.feed(ggaAt("100002"), rmcAt("100002")).single().speedMps!!, 1e-9)
        assertTrue(a.feed(rmcAt("100003", "A", "131226")).isEmpty())
        assertEquals(18.52, a.feed(ggaAt("100003"), rmcAt("100003")).single().speedMps!!, 1e-9)
    }

    @Test fun overflowCannotCrashCaptureOrLeakIntoGps() {
        val fix = NmeaFixAssembler().feed(ggaAt("100000"), rmcAt("100000", speed = "1e308")).single()
        assertNull(fix.gpsSample(5L, false).values[3])
    }

    @Test fun deferredHeadingDoesNotLosePrecedingImuOrAcceptFutureImu() {
        val session = temp.newFolder()
        File(session, "closed.marker").writeText("1")
        val lines = listOf(
            Sample("vehicle.accel", 1_000_000_000L, null, listOf(1.0, 2.0, 3.0)),
            Sample("vehicle.accel", 1_010_000_000L, null, listOf(4.0, 5.0, 6.0)),
            Sample("vehicle.accel", 1_020_000_000L, null, listOf(7.0, 8.0, 9.0)),
            Sample("vehicle.gyro", 1_010_000_000L, null, listOf(0.0, 0.0, 1.0)),
            Sample("phone.gps", 1_000_000_000L, 1000L, listOf(30.0, 120.0)),
            Sample("phone.gps", 1_220_000_000L, 1220L, listOf(30.0, 120.0)),
            Sample("phone.gps", 1_220_000_001L, 1221L, listOf(30.0, 120.0)),
        )
        File(session, "samples.csv").writeText("header\n" + lines.mapIndexed { i, s ->
            s.csv(i.toLong(), maxOf(1_025_000_000L, s.nanos))
        }.joinToString("\n"))
        val out = StringWriter()
        assertEquals(3, Vbo.export(session, out))
        val data = Vbo.read(out.toString().reader())
        val accel = data.columns.indexOf("Vehicle_Acc_X")
        assertEquals(1.0, data.rows[0][accel], 0.0)
        assertTrue(data.rows[0][data.columns.indexOf("Vehicle_Gyro_Z")].isNaN())
        assertEquals(7.0, data.rows[1][accel], 0.0)
        assertTrue(data.rows[2][accel].isNaN())
    }

    @Test fun productionDelayAndStopStillEmitEachFixOnceAndRetainIncompleteRecording() {
        var now = 1_000_000_000L
        val a = NmeaFixAssembler { now }
        fun capture(s: String) = a.onLine(s, waitForHpr = true)
        assertTrue(capture(ggaAt("100000.00")).isEmpty())
        now += 5_000_000L
        assertTrue(capture(rmcAt("100000.000")).isEmpty())
        now += 5_000_000L
        val fix = (capture(hprAt("100000")).single() as NmeaUpdate.Fix).fix
        assertEquals(1_000_000_000L, fix.receivedNanos)
        assertEquals(25.0, fix.baselineDeg!!, 0.0)
        assertTrue(a.flush().isEmpty())
        assertNull(a.pendingSince)
        val evidence = NmeaRecordingEvidence()
        assertEquals(TripMetrics.DistanceStatus.STATIONARY, evidence.protectRecording(stopped).distanceStatus)
        repeat(4) { i ->
            now += 50_000_000L
            val t = "10000${i + 1}"
            val updates = capture(ggaAt(t)) + capture(rmcAt(t, "V")) + a.flush()
            assertNull(updates.filterIsInstance<NmeaUpdate.Fix>().single().fix.speedMps)
            updates.forEach(evidence::observe)
        }
        assertEquals(TripMetrics.DistanceStatus.INSUFFICIENT, evidence.protectRecording(stopped).distanceStatus)
        assertTrue(evidence.incomplete)
        assertTrue(a.flush().isEmpty())
    }

    @Test fun simulatorIsRecognisedOnBothInputsAndRmcOnlyIsNotProofOfRealFix() {
        for (board in listOf(false, true)) {
            var now = 1_000_000_000L
            val assembler = NmeaFixAssembler { now }
            val time = "120000.0"
            assembler.onLine(rmcAt(time), waitForHpr = true)
            now += 30_000_000L
            assertTrue(assembler.pendingDelayMs!! > 0L)
            val q8 = nmea("GNGGA,$time,3000.0,N,12000.0,E,8,12,1.0,22.0,M,0,M,,")
            val sim = (assembler.onLine(q8, waitForHpr = true) + assembler.flush()).single() as NmeaUpdate.Fix
            val gps = sim.fix.gpsSample(now, board)
            assertTrue(gps.quality.isSimulatedGnss())
            assertFalse(gps.quality.missingNmeaQuality())
            val only = NmeaFixAssembler()
            only.onLine(rmcAt(time))
            val rmc = (only.flush().single() as NmeaUpdate.Fix).fix.gpsSample(now, board)
            assertNotNull(rmc.values[3])
            assertTrue(rmc.quality.missingNmeaQuality())
            assertFalse(rmc.quality.isSimulatedGnss())
            val good = NmeaFixAssembler().feed(hprAt(time, q = 8), ggaAt(time), rmcAt(time)).single().gpsSample(now, board)
            assertFalse(good.quality.isSimulatedGnss())
            assertFalse(good.quality.missingNmeaQuality())
        }
    }

    @Test fun arrivalOrderAndVoidDoNotAddDistanceBeforeRecovery() {
        for (reverse in listOf(true, false)) {
            val a = NmeaFixAssembler()
            val trip = TripMetrics.Accumulator()
            val evidence = NmeaRecordingEvidence()
            for (i in 0..3) {
                val t = "100000.%03d".format(i * 50)
                val pair = listOf(ggaAt(t), rmcAt(t, if (i == 1) "V" else "A"))
                val updates = (if (reverse) pair.reversed() else pair).flatMap { a.onLine(it, waitForHpr = true) } + a.flush()
                assertEquals(1, updates.filterIsInstance<NmeaUpdate.Fix>().size)
                for (u in updates) {
                    evidence.observe(u)
                    if (u is NmeaUpdate.Fix) trip.onFix(i * 50_000_000L, u.fix.speedMps)
                }
            }
            assertTrue(evidence.incomplete)
            assertEquals(0.926, trip.snapshot(0).distanceMeters, 1e-9)
        }
    }

    @Test fun invalidMotionCannotSuppressAnIndependentDelayedHpr() {
        var now = 0L
        val a = NmeaFixAssembler { now }
        a.onLine(ggaAt("123456"), waitForHpr = true)
        assertTrue(a.onLine(rmcAt("123456", "V"), waitForHpr = true).any { it is NmeaUpdate.NoFix })
        now += 10_000_000L
        val gps = (a.onLine(hprAt("123456.000"), waitForHpr = true).single() as NmeaUpdate.Fix).fix
        assertNull(gps.speedMps)
        assertNull(gps.courseDeg)
        assertEquals(25.0, gps.baselineDeg!!, 0.0)
        assertTrue(a.flush().isEmpty())
    }

    @Test fun nonzeroExternalMotionWithNoIntegrablePairIsNotProofOfStationary() {
        val a = NmeaFixAssembler()
        val evidence = NmeaRecordingEvidence()
        a.onLine(ggaAt("120000"))
        evidence.observe(a.onLine(rmcAt("120000")).single())
        assertEquals(TripMetrics.DistanceStatus.INSUFFICIENT, evidence.protectRecording(stopped).distanceStatus)
        val stationary = NmeaRecordingEvidence()
        repeat(3) {
            a.onLine(ggaAt("12000${it + 1}"))
            stationary.observe(a.onLine(rmcAt("12000${it + 1}", speed = "0")).single())
        }
        // This branch never infers stationarity solely from an external zero.
        assertEquals(TripMetrics.DistanceStatus.INSUFFICIENT, stationary.protectRecording(stopped).distanceStatus)
        assertEquals(TripMetrics.DistanceStatus.INSUFFICIENT, NmeaRecordingEvidence(usedExternal = true).protectRecording(stopped).distanceStatus)
        assertEquals(TripMetrics.DistanceStatus.STATIONARY, NmeaRecordingEvidence().protectRecording(stopped).distanceStatus)
    }
}
