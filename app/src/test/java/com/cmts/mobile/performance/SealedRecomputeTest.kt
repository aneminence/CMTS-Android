package com.cmts.mobile.performance

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SealedRecomputeTest {
    @get:Rule val temp = TemporaryFolder()
    private val config = PerformanceConfig(
        PerformanceMode.ACCEL_0_TO_X, 0.0, 10.0,
        zero = ZeroSpeedConfig(accelLaunchSpeedKmh = 1.0),
    )
    private val samples = listOf(0, 0, 0, 2, 10).mapIndexed { i, kph ->
        val t = 1_000_000_000L + i * 500_000_000L
        SpeedSample("phone.gps", "gnss", i + 1L, "test", t, t, speedMps = kph / 3.6, speedAccuracyMps = 0.1)
    }

    private fun start(repo: PerformanceRepository, cfg: PerformanceConfig = config, count: Int = 5): AttemptHandle {
        val h = repo.createAttempt(cfg)
        samples.take(count).forEach { repo.appendSample(h, it) }
        return h
    }

    private fun hashes(dir: File) = dir.listFiles()!!.filter { it.isFile }.associate {
        it.name to MessageDigest.getInstance("SHA-256").digest(it.readBytes()).joinToString("") { b -> "%02x".format(b) }
    }

    private fun blocked(repo: PerformanceRepository, dir: File) {
        val before = hashes(dir)
        val result = runCatching { repo.recompute(dir) }
        assertTrue("Unexpected: ${result.getOrNull()}", result.isFailure)
        assertEquals(before, hashes(dir))
    }

    @Test fun openFivePointAttemptAndInterruptedCloseCannotBePublished() {
        val repo = PerformanceRepository(temp.newFolder())
        val handle = start(repo)
        try { blocked(repo, handle.dir) } finally { repo.closeSamples(handle) }
        blocked(repo, handle.dir)
    }

    @Test fun customThresholdAndVersionsRoundTrip() {
        val repo = PerformanceRepository(temp.newFolder())
        for (version in listOf("perf-engine-1.0.0", "perf-engine-1.1.0")) {
            val cfg = config.copy(algorithmVersion = version)
            val h = start(repo, cfg)
            val original = PerformanceEngine().recompute(cfg, samples)
            assertEquals(750_000_000L, original.durationNs)
            repo.writeResult(h, original)
            val before = hashes(h.dir)
            val (n, result) = repo.recompute(h.dir)
            assertEquals(750_000_000L, result.durationNs)
            assertEquals(PERFORMANCE_ENGINE_VERSION, result.algorithmVersion)
            assertEquals(cfg, repo.loadConfig(h.dir))
            assertEquals(2, n)
            val json = JSONObject(File(h.dir, "result-v2.json").readText())
            assertEquals(before.getValue("speed_samples.csv"), json.getString("samplesSha256"))
            assertEquals(before.getValue("config.json"), json.getString("configSha256"))
            assertEquals(version, json.getString("originalAlgorithmVersion"))
            assertEquals(PERFORMANCE_ENGINE_VERSION, json.getString("algorithmVersion"))
            assertEquals(1.0, json.getJSONObject("config").getJSONObject("zero").getDouble("accelLaunchSpeedKmh"), 0.0)
            assertEquals(before, hashes(h.dir).filterKeys { it in before })
        }
    }

    @Test fun changedSamplesAndParametersMustNotRewriteHistory() {
        val repo = PerformanceRepository(temp.newFolder())
        for (target in listOf("config.json", "speed_samples.csv")) {
            val h = start(repo)
            repo.writeResult(h, PerformanceEngine().recompute(config, samples))
            File(h.dir, target).appendText(" ")
            blocked(repo, h.dir)
        }
    }

    @Test fun startingAnotherAttemptDoesNotTruncateTheFirst() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo)
        repo.writeResult(h, PerformanceEngine().recompute(config, samples))
        val before = hashes(h.dir)
        assertTrue(runCatching { repo.createAttempt(config, h.id) }.isFailure)
        assertEquals(before, hashes(h.dir))
    }

    @Test fun watchdogAndCancelWithoutLaterSampleDoNotBecomePass() {
        val repo = PerformanceRepository(temp.newFolder())
        for (event in listOf(EngineEvent.Cancel, EngineEvent.Watchdog(10_000_000_000L))) {
            val h = start(repo, count = 4)
            val engine = PerformanceEngine()
            engine.onEvent(EngineEvent.Arm(config))
            samples.take(4).forEach { engine.onEvent(EngineEvent.Sample(it)) }
            val live = engine.onEvent(event).result!!
            repo.writeResult(h, live)
            val replay = repo.recompute(h.dir).second
            assertEquals(live.phase, replay.phase)
            assertEquals(QualityTier.FAIL, replay.quality)
            assertEquals(live.reasons, replay.reasons)
        }
    }

    @Test fun concurrentConsumersNeverOverwriteVersions() {
        val root = temp.newFolder()
        val repo = PerformanceRepository(root)
        val h = start(repo)
        repo.writeResult(h, PerformanceEngine().recompute(config, samples))
        val before = hashes(h.dir)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val pending = (1..12).map { pool.submit<Int> { PerformanceRepository(root).recompute(h.dir).first } }
            assertEquals((2..13).toSet(), pending.map { it.get(10, TimeUnit.SECONDS) }.toSet())
            for (n in 2..13) {
                assertEquals(n, JSONObject(File(h.dir, "result-v$n.json").readText()).getInt("resultVersion"))
            }
            assertEquals(before, hashes(h.dir).filterKeys { it in before })
        } finally { pool.shutdownNow() }
    }

    @Test fun legacyShowsOriginalButCannotClaimItsInputsWereSealed() {
        val repo = PerformanceRepository(temp.newFolder())
        for (version in listOf("perf-engine-1.0.0", "perf-engine-1.1.0")) {
            val h = start(repo)
            val original = repo.writeResult(h, PerformanceEngine().recompute(config, samples))
            val cfg = JSONObject(File(h.dir, "config.json").readText())
                .put("schema", 1).put("algorithmVersion", version)
            cfg.getJSONObject("zero").remove("accelLaunchSpeedKmh")
            File(h.dir, "config.json").writeText(cfg.toString())
            val old = JSONObject(original.readText()).put("schema", 1)
                .put("algorithmVersion", version).put("config", cfg)
            old.remove("origin")
            old.remove("controls")
            original.writeText(old.toString())
            assertEquals(version, repo.loadLatestResult(h.dir)!!.second.algorithmVersion)
            assertTrue(repo.recomputeBlockReason(h.dir)!!.contains("旧版"))
            blocked(repo, h.dir)
        }
    }

    @Test fun effectiveWatchdogsAtDifferentRowsBothSurvive() {
        val repo = PerformanceRepository(temp.newFolder())
        val cfg = config.copy(quality = config.quality.copy(maxSampleAgeNs = 500_000_000L))
        val h = repo.createAttempt(cfg)
        val engine = PerformanceEngine()
        engine.onEvent(EngineEvent.Arm(cfg))
        var now = 1_000_000_000L
        for ((i, speed) in listOf(0, 0, 0, 0, 2, 10, 0, 0, 0, 2, 10).withIndex()) {
            val row = samples.first().copy(sequence = i + 1L, sampleTimeNanos = now, receivedTimeNanos = now, speedMps = speed / 3.6)
            repo.appendSample(h, row)
            engine.onEvent(EngineEvent.Sample(row))
            if (i == 0 || i == 2) {
                now += 500_000_001L
                engine.onEvent(EngineEvent.Watchdog(now))
            }
            now += 500_000_000L
        }
        val result = engine.snapshot().result!!
        assertEquals(11, result.stats.acceptedSamples)
        assertEquals(listOf(1, 3), result.controls.map { it.afterSamples })
        repo.writeResult(h, result)
        assertEquals(result, repo.recompute(h.dir).second)
        val source = File(h.dir, "result-v1.json")
        val damaged = JSONObject(source.readText())
        damaged.getJSONArray("controls").remove(1)
        source.writeText(damaged.toString())
        blocked(repo, h.dir)
        // An old execution label cannot make a missing reset acceptable either.
        damaged.put("algorithmVersion", "perf-engine-1.0.0")
        damaged.getJSONObject("config").put("algorithmVersion", "perf-engine-1.0.0")
        damaged.getJSONArray("controls").remove(0)
        source.writeText(damaged.toString())
        blocked(repo, h.dir)
    }

    @Test fun interruptedPublishAndFailedRetryLeaveOldVersionsAndOrphansUntouched() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo)
        val result = PerformanceEngine().recompute(config, samples)
        repo.writeResult(h, result)
        val stale = File(h.dir, "result-v2.json.tmp").apply { writeText("other writer") }
        val old = hashes(h.dir)
        assertTrue(runCatching { repo.writeResult(h, result) }.isFailure)
        Thread.currentThread().interrupt()
        try {
            assertTrue(runCatching { repo.recompute(h.dir) }.isFailure)
        } finally { Thread.interrupted() }
        assertEquals(old, hashes(h.dir))
        val obstruction = File(h.dir, "result-v2.json")
        assertTrue(obstruction.mkdir())
        blocked(repo, h.dir)
        assertTrue(obstruction.delete())
        assertEquals(2, repo.recompute(h.dir).first)
        assertEquals("other writer", stale.readText())
        assertEquals(old, hashes(h.dir).filterKeys { it in old })
    }

    @Test fun partialAndEarlyTaggedResultsAreNotSuccessfulScores() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo, count = 0)
        val incomplete = PerformanceEngine().recompute(config, emptyList())
        assertTrue(runCatching { repo.writeResult(h, incomplete) }.isFailure)
        assertNull(repo.loadLatestResult(h.dir))
        val other = start(repo)
        val good = repo.writeResult(other, PerformanceEngine().recompute(config, samples))
        val forged = JSONObject(good.readText()).put("phase", "Armed").put("quality", "PASS")
        good.writeText(forged.toString())
        assertTrue(runCatching { repo.loadLatestResult(other.dir) }.isFailure)
        assertNull(repo.listAttempts().single { it.id == other.id }.latestQuality)
        blocked(repo, other.dir)
    }

    @Test fun priorExecutionIsComparedNotRestampedAsIfTheOldFormulaRan() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo, config.copy(algorithmVersion = "perf-engine-1.0.0"))
        val result = PerformanceEngine().recompute(h.config, samples)
        val v1 = repo.writeResult(h, result)
        val json = JSONObject(v1.readText())
        assertEquals(PERFORMANCE_ENGINE_VERSION, json.getString("algorithmVersion"))
        // Synthetic previous sealed engine: verify provenance without substituting its implementation.
        json.put("algorithmVersion", "perf-engine-1.0.0").put("durationNs", 770_000_000L)
        json.getJSONObject("config").put("algorithmVersion", "perf-engine-1.0.0")
        v1.writeText(json.toString())
        val bytes = v1.readBytes()
        val (n, updated) = repo.recompute(h.dir)
        val out = JSONObject(File(h.dir, "result-v$n.json").readText())
        assertEquals(750_000_000L, updated.durationNs)
        assertTrue(out.getBoolean("algorithmChanged"))
        assertEquals(770_000_000L, out.getLong("originalDurationNs"))
        assertEquals(PERFORMANCE_ENGINE_VERSION, out.getString("algorithmVersion"))
        assertEquals("perf-engine-1.0.0", out.getString("originalExecutionVersion"))
        assertArrayEquals(bytes, v1.readBytes())
    }

    @Test fun liveTerminalCannotSealWhenAnotherSampleHasAlreadyBeenAppended() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo)
        val result = PerformanceEngine().recompute(config, samples)
        repo.appendSample(h, samples.last().copy(sequence = 6))
        assertTrue(runCatching { repo.writeResult(h, result) }.isFailure)
        assertNull(repo.loadLatestResult(h.dir))
    }

    @Test fun idleCleanupNeverDeletesPublishedHistory() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo)
        repo.writeResult(h, PerformanceEngine().recompute(config, samples))
        val before = hashes(h.dir)
        assertFalse(repo.discardAttempt(h))
        assertEquals(before, hashes(h.dir))
    }

    @Test fun oldMissingLaunchUsesRecordedDefinitionOnlyForDisplay() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo)
        val v1 = repo.writeResult(h, PerformanceEngine().recompute(config, samples))
        val old = JSONObject(v1.readText()).put("schema", 1)
        old.getJSONObject("config").put("schema", 1).getJSONObject("zero").remove("accelLaunchSpeedKmh")
        v1.writeText(old.toString())
        assertEquals(1.0, repo.loadLatestResult(h.dir)!!.second.config.zero.accelLaunchSpeedKmh, 0.0)
        blocked(repo, h.dir)
    }

    @Test fun legacyLowTargetSurvivesConfigValidation() {
        val repo = PerformanceRepository(temp.newFolder())
        val cfg = config.copy(endSpeedKmh = 0.4, zero = ZeroSpeedConfig(accelLaunchSpeedKmh = 0.2))
        val h = start(repo, cfg)
        val file = repo.writeResult(h, PerformanceEngine().recompute(cfg, samples))
        val old = JSONObject(file.readText()).put("schema", 1)
        val source = old.getJSONObject("config").put("schema", 1)
        source.getJSONObject("zero").remove("accelLaunchSpeedKmh")
        File(h.dir, "config.json").writeText(source.toString())
        file.writeText(old.toString())
        assertEquals(0.4, repo.listAttempts().single().endSpeedKmh, 0.0)
        assertEquals(0.2, repo.loadLatestResult(h.dir)!!.second.config.zero.accelLaunchSpeedKmh, 0.0)
        blocked(repo, h.dir)
    }

    private fun sessionCsv() = buildString {
        appendLine("sequence,source,sample_elapsed_ns,callback_elapsed_ns,utc_ms,quality,v1,v2,v3,v4,v5,v6,v7,v8")
        for (s in samples) {
            append("${s.sequence},phone.gps,${s.sampleTimeNanos},${s.receivedTimeNanos},,reported,1,2,,${s.speedMps},,,,0.1")
            if (s.sequence % 2L == 0L) append(",")
            appendLine()
        }
        appendLine("6,phone.pressure,4000000000,4000000000,,reported,1013")
    }

    @Test fun closedSessionRetainsNmeaQualityForScoring() {
        val dir = temp.newFolder()
        File(dir, "closed.marker").writeText("closed")
        fun read(quality: String): SpeedSample {
            File(dir, "samples.csv").writeText(sessionCsv().replaceFirst(",reported,", ",$quality,"))
            return readSessionScoreInput(dir).value.first()
        }
        assertFalse(read("um982_nmea;pos=rmc;speed=rmc").valid)
        assertTrue(read("a576_uart2_nmea_gga_q8;pos=gga").mock)
        assertTrue(read("um982_nmea_gga_q8;SIMULATED").mock)
        assertTrue(read("um982_nmea_gga_q4;pos=gga").valid)
        assertTrue(read("MOCK").mock)
    }

    @Test fun corruptClosedSessionCannotPublishEvenAfterCompleteRun() {
        val dir = temp.newFolder()
        File(dir, "closed.marker").writeText("closed")
        val csv = sessionCsv()
        for (bad in listOf(csv.replaceFirst("sequence", "broken"), csv + "123,phone.g",
            csv + "7,phone.gps,1,1,,reported,1,2,,3", csv.replace("1013", "bad"),
            csv + "7,phone.accel,1,1,,reported,1,2")) {
            File(dir, "samples.csv").writeText(bad)
            assertThrows(IllegalArgumentException::class.java) {
                saveSessionScore(dir, config, readSessionScoreInput(dir))
            }
            assertTrue(publishedScores(dir).isEmpty())
        }
    }

    @Test fun closedSessionDoesNotPublishIncompleteOrChangedRawInput() {
        val dir = temp.newFolder()
        val source = File(dir, "samples.csv").apply { writeText(sessionCsv()) }
        fun read() = readSessionScoreInput(dir)
        assertTrue(runCatching { read() }.isFailure)
        val marker = File(dir, "closed.marker").apply { writeText("closed") }
        val input = read()
        assertNull(saveSessionScore(dir, config.copy(endSpeedKmh = 20.0), input))
        assertTrue(publishedScores(dir).isEmpty())
        assertEquals(750_000_000L, saveSessionScore(dir, config, input)?.durationNs)
        val original = publishedScores(dir).single().second.readText()
        assertEquals(input.sha256, JSONObject(original).getString("samplesSha256"))
        marker.delete()
        assertTrue(runCatching { saveSessionScore(dir, config, input) }.isFailure)
        marker.writeText("closed")
        source.appendText("\n6")
        assertTrue(runCatching { saveSessionScore(dir, config, input) }.isFailure)
        assertEquals(original, publishedScores(dir).single().second.readText())
    }

    @Test fun historyUsesResultLabelsEvenIfParametersAreReplacedOrGone() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo)
        repo.writeResult(h, PerformanceEngine().recompute(config, samples))
        val file = File(h.dir, "config.json")
        file.writeText(PerformanceRepository.configToJson(config.copy(endSpeedKmh = 6.0)).toString())
        val row = repo.listAttempts().single()
        assertEquals(10.0, row.endSpeedKmh, 0.0)
        assertEquals(750_000_000L, row.latestDurationNs)
        assertNull(row.latestQuality)
        assertEquals("只读", row.historyNote)
        assertNotNull(repo.recomputeBlockReason(h.dir))
        assertTrue(file.delete())
        assertEquals(row, repo.listAttempts().single())
        blocked(repo, h.dir)
    }

    @Test fun historyDoesNotCertifyHistoricalQualityOrIgnoreReplacedSpeedFile() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo)
        val v1 = repo.writeResult(h, PerformanceEngine().recompute(config, samples))
        assertNull(repo.recomputeBlockReason(h.dir))
        assertEquals("未复核", repo.listAttempts().single().historyNote)
        h.samplesFile.appendText("\n")
        assertNotNull(repo.recomputeBlockReason(h.dir))
        assertNull(repo.listAttempts().single().latestQuality)
        v1.writeText(JSONObject(v1.readText()).put("schema", 1).toString())
        assertTrue(repo.recomputeBlockReason(h.dir)!!.contains("旧版"))
        assertNull(repo.listAttempts().single().latestQuality)
        assertEquals(750_000_000L, repo.loadLatestResult(h.dir)!!.second.durationNs)
    }

    @Test fun misplacedOrOrphanedVersionsCannotEarnATrustedGrade() {
        val repo = PerformanceRepository(temp.newFolder())
        val h = start(repo)
        val original = repo.writeResult(h, PerformanceEngine().recompute(config, samples))
        repo.recompute(h.dir)
        val version = File(h.dir, "result-v2.json")
        val text = version.readText()
        for (wrong in listOf(JSONObject(text).put("attemptId", "unrelated"), JSONObject(text).put("resultVersion", 9))) {
            version.writeText(wrong.toString())
            assertNull(repo.history(h.dir).latest)
            assertNotNull(repo.recomputeBlockReason(h.dir))
            assertNull(repo.listAttempts().single().latestQuality)
        }
        version.writeText(text)
        assertTrue(original.delete())
        assertNotNull(repo.recomputeBlockReason(h.dir))
        assertEquals("只读", repo.listAttempts().single().historyNote)
        blocked(repo, h.dir)
    }
}
