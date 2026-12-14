package com.cmts.mobile

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeNoException
import java.nio.file.Files
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

class RecordingFinalizationTest {
    @get:Rule val temp = TemporaryFolder()
    private val sec = 1_000_000_000L
    private val start = 20 * sec

    private fun classify(fixes: List<Pair<Long, Double?>>, seconds: Long, interrupted: Boolean = false): TripMetrics.Snapshot {
        val trip = TripMetrics.Accumulator()
        for ((relative, speed) in fixes) trip.onFix(start + relative * sec, speed)
        if (interrupted) trip.markDistanceIncomplete()
        return trip.snapshot(seconds * sec, start)
    }

    @Test fun retainsUnknownAndExportsRawBytesAfterRestart() {
        val examples = listOf(
            "GGA-only" to listOf(0L to null, 1L to null),
            "missing-speed" to listOf(0L to 0.0, 1L to null, 2L to 0.0),
            "long-gap" to listOf(0L to 0.0, 7L to 0.0),
            "untimed-imu-attitude" to emptyList(),
            "singleton" to listOf(1L to 0.0),
            "negative-speed" to listOf(0L to 0.0, 1L to -1.0, 2L to 0.0),
            "nonfinite-speed" to listOf(0L to 0.0, 1L to Double.NaN, 2L to 0.0),
            "late-first-fix" to listOf(5L to 0.0, 6L to 0.0, 7L to 0.0),
            "duplicate-time" to listOf(0L to 0.0, 1L to 0.0, 1L to 0.0, 2L to 0.0),
        )
        val root = temp.newFolder("sessions")
        for ((name, fixes) in examples) {
            val seconds = fixes.lastOrNull()?.first ?: 2L
            val dir = File(root, name).apply { mkdir() }
            val raw = File(dir, "samples.csv")
            val bytes = listOf("sequence,source,sample_elapsed_ns,callback_elapsed_ns,utc_ms,quality,v1,v2,v3,v4",
                "1,phone.accel,20000000000,20000000000,,ok,0,0,9.8,", "2,vehicle.attitude,21000000000,21000000000,,ok,0,0,0,")
                .plus(fixes.mapIndexed { i, (t, v) -> "${i + 3},phone.gps,${start + t * sec},${start + t * sec},,ok,39,117,5,${v ?: ""}" })
                .joinToString("\n", postfix = "\n").toByteArray()
            raw.writeBytes(bytes)
            val snap = classify(fixes, seconds)
            assertEquals(name, TripMetrics.DistanceStatus.INSUFFICIENT, snap.distanceStatus)
            assertEquals(RecordingFinalization.Outcome.SAVED_INSUFFICIENT,
                RecordingFinalization.close(root, dir, snap, 1_000L, fixes.size + 2L) {})
            val record = SessionCatalog.listAndEnsure(root).single { it.dir == dir }
            assertTrue(record.closed)
            assertNull(name, record.distanceMeters)
            assertEquals(TripMetrics.DistanceStatus.INSUFFICIENT, record.distanceStatus)
            assertFalse(SessionCatalog.needsMetrics(record))
            val exported = ByteArrayOutputStream()
            SessionCatalog.copyRawCsv(dir, exported)
            assertArrayEquals(name, bytes, exported.toByteArray())
            // A late duplicate Stop must not reopen, replace or delete an already-closed session.
            assertEquals(RecordingFinalization.Outcome.ALREADY_CLOSED,
                RecordingFinalization.close(root, dir, classify(listOf(0L to 0.0, 1L to 0.0), 1), 2_000L, 0L) { error("already closed") })
            assertEquals("1000", File(dir, "closed.marker").readText())
            assertArrayEquals(bytes, raw.readBytes())
        }
    }

    @Test fun discardsOnlyConfirmedStationaryAndResetsForNextSession() {
        val root = temp.newFolder("sessions")
        val zero = listOf(0L to 0.0, 1L to 0.0, 2L to 0.0)
        val stationary = classify(zero, 2L)
        assertEquals(TripMetrics.DistanceStatus.STATIONARY, stationary.distanceStatus)
        val parked = File(root, "parked").apply { mkdir() }
        File(parked, "metadata.json").writeText(JSONObject().put("status", "incomplete").toString())
        File(parked, "samples.csv").writeText(SessionCsvWriter.HEADER + "\n" + zero.mapIndexed { i, (t, v) ->
            Sample("phone.gps", start + t * sec, null, listOf(39.0, 117.0, null, v, null, null, null, null))
                .csv(i + 1L, start + t * sec)
        }.joinToString("\n", postfix = "\n"))
        assertEquals(RecordingFinalization.Outcome.DISCARDED_STATIONARY,
            RecordingFinalization.close(root, parked, stationary, 1_000L, 3L) {})
        assertFalse(parked.exists())
        assertEquals(RecordingFinalization.Outcome.NO_SESSION,
            RecordingFinalization.close(root, parked, stationary, 2_000L, 3L) { error("already absent") })
        assertEquals(TripMetrics.DistanceStatus.INSUFFICIENT, classify(zero, 2L, interrupted = true).distanceStatus)
        val outside = temp.newFolder("unrelated")
        assertThrows(IllegalArgumentException::class.java) {
            RecordingFinalization.close(root, outside, stationary, 1_000L, 3L) { error("outside session root") }
        }
        assertTrue(outside.isDirectory)
        val trip = TripMetrics.Accumulator()
        trip.markDistanceIncomplete()
        trip.reset()
        zero.forEach { (t, v) -> trip.onFix(start + t * sec, v) }
        assertEquals(TripMetrics.DistanceStatus.STATIONARY, trip.snapshot(2 * sec, start).distanceStatus)
    }

    @Test fun measuredMotionKeepsDistanceAndPersistsQuality() {
        val root = temp.newFolder("sessions")
        val dir = File(root, "moving").apply { mkdir() }
        File(dir, "samples.csv").writeText("synthetic moving file")
        val snap = classify(listOf(0L to 10.0, 1L to 10.0, 2L to 10.0), 2)
        assertEquals(20.0, snap.distanceMeters, 1e-9)
        assertEquals(TripMetrics.DistanceStatus.MEASURED, snap.distanceStatus)
        assertEquals(RecordingFinalization.Outcome.SAVED_MEASURED,
            RecordingFinalization.close(root, dir, snap, 1_000L, 3L) { it.put("displayName", "Synthetic record") })
        val record = SessionCatalog.readRecord(dir)
        assertEquals(20.0, record.distanceMeters!!, 1e-9)
        assertEquals(TripMetrics.DistanceStatus.MEASURED, record.distanceStatus)
        assertEquals("Synthetic record", record.displayName)
    }

    @Test fun partialDistanceDoesNotQualifyAsComplete() {
        val snap = classify(listOf(0L to 10.0, 1L to 10.0, 7L to 10.0), 7)
        assertEquals(10.0, snap.distanceMeters, 1e-9)
        assertEquals(TripMetrics.DistanceStatus.INSUFFICIENT, snap.distanceStatus)
    }

    @Test fun incompleteFolderIsPreservedButNotExportableUntilClosed() {
        val root = temp.newFolder("sessions")
        val dir = File(root, "interrupted").apply { mkdir() }
        val csv = File(dir, "samples.csv").apply { writeText("synthetic fixture") }
        assertFalse(SessionCatalog.readRecord(dir).closed)
        assertThrows(IllegalArgumentException::class.java) { SessionCatalog.copyRawCsv(dir, ByteArrayOutputStream()) }
        val snap = classify(listOf(0L to null), 1)
        assertThrows(IllegalStateException::class.java) {
            RecordingFinalization.close(root, dir, snap, 1_000L, 3L) { error("synthetic failure before sealing") }
        }
        assertFalse(File(dir, "closed.marker").exists())
        assertTrue(csv.isFile)
        assertEquals("synthetic fixture", csv.readText())
        assertFalse(SessionCatalog.list(root).single().closed)
    }
    @Test fun stationaryCandidateWithDamagedRawIsNotDeleted() {
        val root = temp.newFolder("sessions")
        val stationary = classify(listOf(0L to 0.0, 1L to 0.0), 1)
        val dir = File(root, "damaged").apply { mkdir() }
        File(dir, "metadata.json").writeText(JSONObject().put("status", "incomplete").toString())
        val raw = File(dir, "samples.csv")
        assertThrows(IllegalStateException::class.java) {
            RecordingFinalization.close(root, dir, stationary, 1_000L, 2L) {}
        }
        assertTrue(dir.isDirectory)
        assertFalse(File(dir, "closed.marker").exists())
        raw.writeText(SessionCsvWriter.HEADER + "\ncorrupt-row\n")
        assertEquals(RecordingFinalization.Outcome.SAVED_INSUFFICIENT,
            RecordingFinalization.close(root, dir, stationary, 1_000L, 2L) {})
        assertTrue(raw.readText().endsWith("corrupt-row\n"))
    }

    @Test fun stationaryCandidateWithTruncatedLastSampleRetainsRawBytes() {
        val root = temp.newFolder("sessions")
        val stationary = classify(listOf(0L to 0.0, 1L to 0.0), 1)
        val completeGpsRows = (0L..1L).joinToString("\n", postfix = "\n") { offset ->
            val time = start + offset * sec
            Sample("phone.gps", time, null, listOf(39.0, 117.0, null, 0.0, null, null, null, null))
                .csv(offset + 1L, time)
        }
        val incompleteRows = listOf(
            "3,phone.accel,21000000000,21000000000,,ok,1.2\n",
            "3,phone.accel,21000000000,21000000000,,ok,1.2,0.0,9.8",
        )
        incompleteRows.forEachIndexed { i, lastRow ->
            val dir = File(root, "truncated-$i").apply { mkdir() }
            File(dir, "metadata.json").writeText(JSONObject().put("status", "incomplete").toString())
            val csv = File(dir, "samples.csv")
            val original = "${SessionCsvWriter.HEADER}\n$completeGpsRows$lastRow".toByteArray()
            csv.writeBytes(original)

            assertEquals(RecordingFinalization.Outcome.SAVED_INSUFFICIENT,
                RecordingFinalization.close(root, dir, stationary, 1_000L, 3L) {})
            assertArrayEquals(original, csv.readBytes())
        }
    }

    @Test fun finalRmcIsAvailableAtStopWithoutConsumingTheLiveEpoch() {
        fun sentence(body: String) = "$" + body + "*" + "%02X".format(body.fold(0) { crc, c -> crc xor c.code })
        var now = start
        val parser = NmeaFixAssembler { now }
        fun rmc(index: Int, knots: String) = parser.onLine(
            sentence("GNRMC,12000$index.0,A,3900.0000,N,11700.0000,E,$knots,90.0,121226,,,A"),
        )

        assertTrue(rmc(0, "0").isEmpty())
        now += sec
        val first = rmc(1, "0").filterIsInstance<NmeaUpdate.Fix>().single()
        assertEquals(start, first.receivedNanos)
        now += sec
        val second = rmc(2, "19.44").filterIsInstance<NmeaUpdate.Fix>().single()
        val stopped = now + 400_000_000L
        now = stopped
        val tail = checkNotNull(parser.pendingFix())
        assertEquals(start + 2 * sec, tail.receivedNanos)
        val trip = TripMetrics.Accumulator()
        listOf(first, second, tail).forEach { trip.onFix(it.receivedNanos, it.fix.speedMps) }
        assertEquals(TripMetrics.DistanceStatus.MEASURED, trip.snapshot(stopped - start, start).distanceStatus)

        val merged = parser.onLine(sentence("GNGGA,120002.0,3900.0000,N,11700.0000,E,4,15,0.5,5.0,M,0.0,M,,"))
            .filterIsInstance<NmeaUpdate.Fix>().single()
        assertEquals(5.0, merged.fix.altitudeM!!, 0.0)
        assertEquals(tail.fix.speedMps, merged.fix.speedMps)
        assertNull(parser.pendingFix())
    }

    @Test fun finalizationWaitsForWriterOnWorkerAndUsesTheStopSnapshot() {
        val root = temp.newFolder("sessions")
        val dir = File(root, "parked").apply { mkdir() }
        val csv = File(dir, "samples.csv")
        File(dir, "metadata.json").writeText(JSONObject().put("status", "incomplete").toString())
        val writerStarted = CountDownLatch(1)
        val allowWrite = CountDownLatch(1)
        val writer = SessionCsvWriter(csv.bufferedWriter(), {
            writerStarted.countDown()
            check(allowWrite.await(5, SECONDS))
            32L * 1024 * 1024
        }, {})
        val finished = CompletableFuture<RecordingFinalization.Outcome>()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val trip = TripMetrics.Accumulator()
            repeat(2) { i ->
                val time = start + i * sec
                val sample = Sample("phone.gps", time, null, listOf(39.0, 117.0, null, 0.0, null, null, null, null))
                writer.append(sample, i + 1L, time)
                trip.onFix(time, 0.0)
            }
            writer.append(Sample("phone.accel", start + sec, null, listOf(0.0, 0.0, 9.80665)), 3L, start + sec)
            assertTrue(writerStarted.await(5, SECONDS))
            val stopSnapshot = trip.snapshot(sec + 400_000_000L, start)
            RecordingFinalization.closeAsync(worker, root, dir, writer, stopSnapshot, 1_000L, 3L, {}) { result ->
                result.fold({ finished.complete(it) }, { finished.completeExceptionally(it) })
            }
            assertFalse(finished.isDone)
            assertTrue(csv.isFile)
            allowWrite.countDown()
            assertEquals(RecordingFinalization.Outcome.DISCARDED_STATIONARY, finished.get(5, SECONDS))
            assertFalse(dir.exists())
        } finally {
            allowWrite.countDown()
            worker.shutdown()
            writer.close()
        }
    }

    @Test fun failedWriterDrainsWithoutSealingTheSession() {
        val root = temp.newFolder("sessions")
        val dir = File(root, "writer-error").apply { mkdir() }
        val csv = File(dir, "samples.csv")
        val metadata = File(dir, "metadata.json")
        metadata.writeText(JSONObject().put("status", "incomplete").toString())
        val writer = SessionCsvWriter(csv.bufferedWriter(), { 0L }, {})
        val finished = CompletableFuture<Result<RecordingFinalization.Outcome>>()
        val worker = Executors.newSingleThreadExecutor()
        try {
            writer.append(Sample("phone.accel", start, null, listOf(0.0, 0.0, 9.80665)), 1L, start)
            val trip = classify(listOf(0L to 0.0, 1L to 0.0), 1)
            RecordingFinalization.closeAsync(worker, root, dir, writer, trip, 1_000L, 1L, {}) { finished.complete(it) }

            assertTrue(finished.get(5, SECONDS).exceptionOrNull() is java.io.IOException)
            assertEquals("incomplete", JSONObject(metadata.readText()).getString("status"))
            assertFalse(File(dir, "closed.marker").exists())
            assertTrue(csv.isFile)
        } finally {
            worker.shutdown()
            runCatching { writer.close() }
        }
    }

    @Test fun equivalentFractionNmeaExportsMeasuredDistance() = checkNmeaExport(sameEpoch = true)

    @Test fun distinctFractionNmeaPreservesMissingSpeedRows() = checkNmeaExport(sameEpoch = false)

    private fun checkNmeaExport(sameEpoch: Boolean) {
        fun sentence(body: String) = "$" + body + "*" + "%02X".format(body.fold(0) { x, c -> x xor c.code })
        val root = temp.newFolder("sessions")
        val dir = File(root, "mixed-epoch").apply { mkdir() }
        val trip = TripMetrics.Accumulator()
        var now = start
        val parser = NmeaFixAssembler { now }
        val fixes = mutableListOf<NmeaFix>()
        val fraction = if (sameEpoch) "000" else "500"
        for (i in 0..5) {
            now = start + i * sec
            fixes += parser.onLine(sentence("GNGGA,12000$i.00,3900.0000,N,11700.0000,E,4,15,0.5,5.0,M,0.0,M,,"))
                .filterIsInstance<NmeaUpdate.Fix>().map { it.fix }
            if (!sameEpoch) now += sec / 2
            fixes += parser.onLine(sentence("GNRMC,12000$i.$fraction,A,3900.0000,N,11700.0000,E,19.44,90.0,121226,,,A"))
                .filterIsInstance<NmeaUpdate.Fix>().map { it.fix }
        }
        fixes += parser.flush().filterIsInstance<NmeaUpdate.Fix>().map { it.fix }
        assertEquals(if (sameEpoch) 6 else 12, fixes.size)
        assertEquals(6, fixes.count { it.speedMps != null })
        val csv = File(dir, "samples.csv")
        val writer = SessionCsvWriter(csv.bufferedWriter(), { 32L * 1024 * 1024 }, { throw AssertionError(it) })
        fixes.forEachIndexed { i, fix ->
            val t = fix.receivedNanos
            val sample = fix.gpsSample(t, board = false)
            writer.append(sample, i + 1L, t)
            trip.onFix(t, fix.speedMps)
        }
        writer.close()
        val snap = trip.snapshot(6 * sec, start)
        assertEquals(if (sameEpoch) 50.004 else 0.0, snap.distanceMeters, 1e-9)
        assertEquals(if (sameEpoch) TripMetrics.DistanceStatus.MEASURED else TripMetrics.DistanceStatus.INSUFFICIENT, snap.distanceStatus)
        assertEquals(if (sameEpoch) RecordingFinalization.Outcome.SAVED_MEASURED else RecordingFinalization.Outcome.SAVED_INSUFFICIENT,
            RecordingFinalization.close(root, dir, snap, 1_000L, fixes.size.toLong()) {})
        val exported = ByteArrayOutputStream()
        SessionCatalog.copyRawCsv(dir, exported)
        assertArrayEquals(csv.readBytes(), exported.toByteArray())
    }

    @Test fun zeroSpeedWithMovingCoordinatesOrWideFixSpacingIsRetained() {
        val root = temp.newFolder("sessions")
        val fixtures = mapOf(
            "motion-contradiction" to listOf(0L to 39.0, 1L to 39.0005),
            "undersampled" to listOf(0L to 39.0, 2L to 39.0),
        )
        for ((name, points) in fixtures) {
            val dir = File(root, name).apply { mkdir() }
            val raw = File(dir, "samples.csv")
            File(dir, "metadata.json").writeText(JSONObject().put("status", "incomplete").toString())
            val writer = SessionCsvWriter(raw.bufferedWriter(), { 32L * 1024 * 1024 }, { throw AssertionError(it) })
            points.forEachIndexed { i, (offset, lat) ->
                val t = start + offset * sec
                val sample = Sample("phone.gps", t, null, listOf(lat, 117.0, 5.0, 0.0, null, null, null, null))
                writer.append(sample, i + 1L, t)
            }
            writer.close()
            val snap = classify(points.map { (time, _) -> time to 0.0 }, points.last().first)
            val rawBefore = raw.readBytes()
            assertEquals(RecordingFinalization.Outcome.SAVED_INSUFFICIENT,
                RecordingFinalization.close(root, dir, snap, 1_000L, 2L) {})
            assertNull(SessionCatalog.readRecord(dir).distanceMeters)
            val exported = ByteArrayOutputStream()
            SessionCatalog.copyRawCsv(dir, exported)
            assertArrayEquals(rawBefore, exported.toByteArray())
        }
    }

    @Test fun aliasAncestorIsAcceptedButSessionLeafLinkIsRejected() {
        val root = temp.newFolder("sessions")
        val parent = temp.newFolder("links")
        val realSession = File(root, "real").apply { mkdir() }
        File(realSession, "samples.csv").writeText("synthetic raw data")
        val rootAlias = File(parent, "root-alias")
        val leafAlias = File(root, "leaf-alias")
        try {
            Files.createSymbolicLink(rootAlias.toPath(), root.toPath())
            Files.createSymbolicLink(leafAlias.toPath(), realSession.toPath())
        } catch (e: Exception) {
            // Windows workers may not have symlink privileges.
            assumeNoException(e)
        }
        val snap = classify(listOf(0L to null), 1)
        assertThrows(IllegalArgumentException::class.java) {
            RecordingFinalization.close(root, leafAlias, snap, 1_000L, 1L) {}
        }
        assertEquals(RecordingFinalization.Outcome.SAVED_INSUFFICIENT,
            RecordingFinalization.close(rootAlias, File(rootAlias, "real"), snap, 1_000L, 1L) {})
        assertTrue(File(realSession, "closed.marker").isFile)
    }

}
