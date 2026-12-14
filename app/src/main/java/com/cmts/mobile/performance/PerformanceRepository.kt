package com.cmts.mobile.performance

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Persistence for performance attempts. Recalc writes result-vN.json and never overwrites v1.
 * Speed samples are raw GNSS observations — not Replay snapshots.
 */
class PerformanceRepository(private val root: File) {
    fun attemptsDir(): File = File(root, "attempts").also { it.mkdirs() }
    internal fun attemptPath(id: String): File = File(root, "attempts/$id")

    fun listAttempts(): List<AttemptSummary> {
        val dir = attemptsDir()
        return dir.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { summarize(it) }
            ?.sortedByDescending { it.modifiedMs }
            ?: emptyList()
    }

    fun createAttempt(config: PerformanceConfig, id: String = java.util.UUID.randomUUID().toString()): AttemptHandle {
        require(id.isNotBlank() && File(id).name == id && id != "." && id != "..")
        val dir = File(attemptsDir(), id)
        check(dir.mkdir()) { "尝试目录已存在或无法创建" }
        File(dir, "config.json").writeText(configToJson(config).toString(2))
        val samples = File(dir, "speed_samples.csv")
        val writer = samples.bufferedWriter().also {
            it.write(SPEED_CSV_HEADER)
            it.newLine()
            it.flush()
        }
        return AttemptHandle(id = id, dir = dir, config = config, sampleWriter = writer, samplesFile = samples)
    }

    fun appendSample(handle: AttemptHandle, sample: SpeedSample) {
        check(!handle.samplesAlreadyClosed) { "尝试已关闭" }
        val line = listOf(
            sample.sequence,
            sample.sourceId,
            sample.channelKind,
            sample.clockDomain,
            sample.sampleTimeNanos,
            sample.receivedTimeNanos,
            sample.utcMillis ?: "",
            sample.speedMps ?: "",
            sample.speedAccuracyMps ?: "",
            sample.valid,
            sample.mock,
            sample.rawReference ?: "",
        ).joinToString(",")
        handle.sampleWriter.write(line)
        handle.sampleWriter.newLine()
        if (sample.sequence % 20L == 0L) handle.sampleWriter.flush()
    }

    fun closeSamples(handle: AttemptHandle) {
        if (handle.samplesAlreadyClosed) return
        var failure: Exception? = null
        try { handle.sampleWriter.flush() } catch (e: Exception) { failure = e }
        try { handle.sampleWriter.close() } catch (e: Exception) {
            if (failure == null) failure = e else failure.addSuppressed(e)
        } finally { handle.samplesAlreadyClosed = true }
        failure?.let { handle.closeFailed = true; throw it }
    }

    /**
     * Delete an attempt directory that never produced a run (continuous mode housekeeping).
     * Only directories directly under [attemptsDir] are removed. Returns true if deleted.
     */
    fun discardAttempt(handle: AttemptHandle): Boolean {
        closeSamples(handle)
        val dir = handle.dir.canonicalFile
        if (dir.parentFile != attemptsDir().canonicalFile || Files.isSymbolicLink(handle.dir.toPath())) return false
        return synchronized(firstPublication) {
            if (handle.closeFailed || publishedScores(dir).isNotEmpty()) false else dir.deleteRecursively()
        }
    }

    /** v1 is also the seal: no writer can still be buffering rows when it becomes visible. */
    fun writeResult(handle: AttemptHandle, result: PerformanceResult): File {
        closeSamples(handle)
        check(!handle.closeFailed) { "速度样本关闭失败，不能封存" }
        val dir = handle.dir
        requireAttempt(dir)
        check(handle.samplesFile == File(dir, SAMPLES) && handle.id == dir.name)
        val source = scoreJson(File(dir, CONFIG))
        val cfg = configFromJson(source.value)
        check(cfg == handle.config && source.value.getInt("schema") == 2) { "原始参数已变化" }
        checkTerminal(result)
        val replay = replaySamples(dir, cfg, result.controls, PerformanceEngine())
        check(replay.value == result) { "原始速度样本或控制事件与实际成绩不一致，不能封存" }
        return synchronized(firstPublication) {
            publishScore(dir, firstOnly = true) { n ->
                resultToJson(result, dir.name, SAMPLES, replay.sha256, n)
                    .put("origin", "sealed-attempt")
                    .put("originalAlgorithmVersion", cfg.algorithmVersion)
                    .put("configSha256", source.sha256)
            }.second
        }
    }

    fun loadConfig(attemptDir: File): PerformanceConfig =
        configFromJson(JSONObject(File(attemptDir, CONFIG).readText()))

    fun loadSamples(attemptDir: File): List<SpeedSample> {
        val file = File(attemptDir, SAMPLES)
        if (!file.exists()) return emptyList()
        return file.bufferedReader().useLines { lines -> lines.drop(1).map { parseSampleLine(it) }.toList() }
    }

    private data class StoredResult(val version: Int, val result: PerformanceResult, val json: JSONObject)

    private fun latest(dir: File): StoredResult? {
        val (ver, file) = publishedScores(dir).maxByOrNull { it.first } ?: return null
        val json = JSONObject(file.readText())
        check(json.getString("attemptId") == dir.name && json.getInt("resultVersion") == ver) {
            "成绩不属于本次尝试或版本不符"
        }
        val result = resultFromJson(json)
        checkTerminal(result)
        return StoredResult(ver, result, json)
    }

    fun loadLatestResult(attemptDir: File): Pair<Int, PerformanceResult>? =
        latest(attemptDir)?.let { it.version to it.result }

    private fun requireAttempt(dir: File) {
        require(dir.canonicalFile.parentFile == File(root, "attempts").canonicalFile &&
            dir.isDirectory && !Files.isSymbolicLink(dir.toPath())) { "成绩目录无效" }
    }

    private data class Seal(
        val config: PerformanceConfig,
        val configSha: String,
        val samplesSha: String,
        val original: PerformanceResult,
        val resultSha: String,
    )

    private fun seal(dir: File): Seal {
        requireAttempt(dir)
        val v1 = File(dir, "result-v1.json")
        check(v1.isFile) { "本次尝试仍在写入或未正常结束，不能重算" }
        val original = scoreJson(v1)
        val json = original.value
        check(json.optInt("schema") == 2 && json.optString("origin") == "sealed-attempt") {
            "旧版成绩没有封存及控制事件证据，仅可查看，无法可靠重算"
        }
        check(json.getInt("resultVersion") == 1 && json.getString("attemptId") == dir.name &&
            json.getString("samplesFile") == SAMPLES) { "原始成绩与尝试不匹配" }
        val source = scoreJson(File(dir, CONFIG))
        check(source.value.getInt("schema") == 2 && json.getString("configSha256") == source.sha256) {
            "输入参数已变化，不能重算"
        }
        val cfg = configFromJson(source.value)
        val previous = resultFromJson(json)
        checkTerminal(previous)
        check(json.getString("controlSha256") == controlHash(previous)) { "控制事件与封存摘要不符" }
        check(previous.config == cfg.copy(algorithmVersion = previous.algorithmVersion) &&
            json.getString("originalAlgorithmVersion") == cfg.algorithmVersion) { "封存参数不一致" }
        check(File(dir, SAMPLES).isFile) { "缺少封存的速度样本" }
        return Seal(cfg, source.sha256, json.getString("samplesSha256"), previous, original.sha256)
    }

    /** Read on a worker. Even a matching digest is not an independent verification of the score. */
    internal fun history(dir: File, verifySamples: Boolean = true): ScoreHistory {
        val stored = try { latest(dir) } catch (e: Exception) {
            return ScoreHistory(null, "成绩无效或与本次尝试不匹配，无法可靠重算")
        } ?: return ScoreHistory(null, "本次尝试仍在写入或未正常结束，不能重算")
        val reason = try {
            val seal = seal(dir)
            if (stored.version > 1) {
                val j = stored.json
                check(j.optString("origin") == "recompute" && j.optString("originalResultSha256") == seal.resultSha &&
                    j.optString("samplesSha256") == seal.samplesSha && j.optString("configSha256") == seal.configSha &&
                    stored.result.config == seal.config.copy(algorithmVersion = stored.result.algorithmVersion)) {
                    "历史版本与原版不匹配，无法可靠重算"
                }
            }
            if (verifySamples) check(scoreHash(File(dir, SAMPLES)) == seal.samplesSha) { "速度样本与封存摘要不符" }
            null
        } catch (e: Exception) {
            e.message ?: "无法读取封存证据"
        }
        return ScoreHistory(stored.version to stored.result, reason)
    }

    fun recomputeBlockReason(dir: File): String? = history(dir).blocked

    private fun replaySamples(
        dir: File,
        config: PerformanceConfig,
        controls: List<ScoreControl>,
        engine: PerformanceEngine,
    ): ScoreInput<PerformanceResult> = readScoreInput(File(dir, SAMPLES)) { input ->
        val reader = input.bufferedReader()
        check(reader.readLine() == SPEED_CSV_HEADER) { "速度样本表头不符" }
        engine.onEvent(EngineEvent.Arm(config))
        var count = 0
        var index = 0
        while (true) {
            while (index < controls.size && controls[index].afterSamples == count) {
                check(engine.snapshot().result == null) { "终态之后出现额外控制事件" }
                val t = controls[index++].watchdogNanos
                engine.onEvent(if (t == null) EngineEvent.Cancel else EngineEvent.Watchdog(t))
            }
            val line = reader.readLine() ?: break
            engine.onEvent(EngineEvent.Sample(parseSampleLine(line)))
            count++
        }
        check(index == controls.size) { "控制事件的样本位置无效" }
        val result = checkNotNull(engine.snapshot().result) { "缺少有效终态或控制事件，无法复现" }
        checkTerminal(result)
        result
    }

    fun recompute(attemptDir: File, engine: PerformanceEngine = PerformanceEngine()): Pair<Int, PerformanceResult> {
        val seal = seal(attemptDir)
        val original = seal.original
        val replay = replaySamples(attemptDir, seal.config, original.controls, engine)
        val result = replay.value
        check(replay.sha256 == seal.samplesSha) { "速度样本与封存摘要不符" }
        if (original.algorithmVersion == result.algorithmVersion) {
            check(result == original) { "相同算法未能复现原成绩，未发布新版本" }
        } else {
            check(original.controls == result.controls && original.inputRows == result.inputRows) {
                "算法更改后未能重放相同输入，停止发布"
            }
            check(original.phase == result.phase) { "算法更改后终态不一致，无法可靠复现" }
        }
        val (version, _) = publishScore(attemptDir, firstOnly = false) { n ->
            check(n > 1 && seal(attemptDir).resultSha == seal.resultSha &&
                scoreHash(File(attemptDir, SAMPLES)) == replay.sha256) { "封存输入已变化，停止发布" }
            resultToJson(result, attemptDir.name, SAMPLES, replay.sha256, n)
                .put("origin", "recompute")
                .put("configSha256", seal.configSha)
                .put("originalAlgorithmVersion", seal.config.algorithmVersion)
                .put("originalResultSha256", seal.resultSha)
                .put("originalExecutionVersion", original.algorithmVersion)
                .put("algorithmChanged", original.algorithmVersion != result.algorithmVersion)
                .put("originalDurationNs", original.durationNs ?: JSONObject.NULL)
                .put("originalDistanceMeters", original.distanceMeters ?: JSONObject.NULL)
                .put("originalQuality", original.quality.name)
        }
        return version to result
    }

    private fun summarize(dir: File): AttemptSummary? {
        val record = history(dir, verifySamples = false)
        val latest = record.latest
        // Never attach an edited config's label to a result calculated with a different segment.
        val config = latest?.second?.config ?: runCatching { loadConfig(dir) }.getOrNull() ?: return null
        return AttemptSummary(
            id = dir.name,
            dir = dir,
            modifiedMs = originalTestTimeMs(dir),
            mode = config.mode,
            startSpeedKmh = config.startSpeedKmh,
            endSpeedKmh = config.endSpeedKmh,
            latestVersion = latest?.first,
            latestPhase = latest?.second?.phase,
            latestQuality = null, // A historical claim, not an independently verified live grade.
            historyNote = when {
                latest == null -> "不可用"
                record.blocked != null -> "只读"
                else -> "未复核"
            },
            latestDurationNs = latest?.second?.durationNs,
            latestDistanceMeters = latest?.second?.distanceMeters,
        )
    }

    /** First official result time. Recompute must not move this. */
    private fun originalTestTimeMs(dir: File): Long {
        val v1 = File(dir, "result-v1.json")
        if (v1.isFile) return v1.lastModified()
        val earliestResult = dir.listFiles()
            ?.mapNotNull { f ->
                val n = Regex("""result-v(\d+)\.json""").matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull()
                if (n != null) n to f else null
            }
            ?.minByOrNull { it.first }
            ?.second
        if (earliestResult != null) return earliestResult.lastModified()
        val samples = File(dir, "speed_samples.csv")
        if (samples.isFile) return samples.lastModified()
        val config = File(dir, "config.json")
        if (config.isFile) return config.lastModified()
        return dir.lastModified()
    }

    companion object {
        private val firstPublication = Any()
        private const val CONFIG = "config.json"
        private const val SAMPLES = "speed_samples.csv"

        internal fun checkTerminal(result: PerformanceResult) {
            when (result.phase) {
                PerformancePhase.Completed -> check(
                    result.stats.acceptedSamples >= 2 && result.start != null && result.end != null &&
                        result.durationNs != null && result.durationNs >= 0 && result.quality != QualityTier.FAIL
                ) { "成绩缺少完整有效样本" }
                PerformancePhase.Cancelled, PerformancePhase.Invalid ->
                    check(result.quality == QualityTier.FAIL) { "终止状态与质量不一致" }
                else -> error("本次尝试尚未结束，不能发布成绩")
            }
        }

        const val SPEED_CSV_HEADER =
            "sequence,sourceId,channelKind,clockDomain,sampleTimeNanos,receivedTimeNanos,utcMillis,speedMps,speedAccuracyMps,valid,mock,rawReference"

        fun configToJson(config: PerformanceConfig): JSONObject = JSONObject()
            .put("schema", 2)
            .put("algorithmVersion", config.algorithmVersion)
            .put("mode", config.mode.name)
            .put("startSpeedKmh", config.startSpeedKmh)
            .put("endSpeedKmh", config.endSpeedKmh)
            .put("timeoutNs", config.timeoutNs)
            .put("expectedSourceId", config.expectedSourceId)
            .put("zero", JSONObject()
                .put("stopSpeedKmh", config.zero.stopSpeedKmh)
                .put("launchSpeedKmh", config.zero.launchSpeedKmh)
                .put("accelLaunchSpeedKmh", config.zero.accelLaunchSpeedKmh)
                .put("stationaryHoldMs", config.zero.stationaryHoldMs)
                .put("minStationarySamples", config.zero.minStationarySamples))
            .put("quality", JSONObject()
                .put("maxSampleGapNs", config.quality.maxSampleGapNs)
                .put("maxSampleAgeNs", config.quality.maxSampleAgeNs)
                .put("warnSpeedAccuracyMps", config.quality.warnSpeedAccuracyMps)
                .put("failSpeedAccuracyMps", config.quality.failSpeedAccuracyMps)
                .put("rejectMock", config.quality.rejectMock)
                .put("rejectNegativeSpeed", config.quality.rejectNegativeSpeed))

        fun configFromJson(o: JSONObject): PerformanceConfig {
            val schema = o.optInt("schema", 1)
            require(schema == 1 || schema == 2) { "不支持的成绩参数格式" }
            val version = if (schema == 2) o.getString("algorithmVersion") else o.optString("algorithmVersion", "unknown")
            val zero = o.getJSONObject("zero")
            val quality = o.getJSONObject("quality")
            return PerformanceConfig(
                mode = PerformanceMode.valueOf(o.getString("mode")),
                startSpeedKmh = o.getDouble("startSpeedKmh"),
                endSpeedKmh = o.getDouble("endSpeedKmh"),
                zero = ZeroSpeedConfig(
                    stopSpeedKmh = zero.getDouble("stopSpeedKmh"),
                    launchSpeedKmh = zero.getDouble("launchSpeedKmh"),
                    accelLaunchSpeedKmh = when {
                        schema == 2 || zero.has("accelLaunchSpeedKmh") -> zero.getDouble("accelLaunchSpeedKmh")
                        version == "perf-engine-1.0.0" -> zero.getDouble("launchSpeedKmh")
                        else -> ZeroSpeedConfig().accelLaunchSpeedKmh // Legacy display only, never a replay input.
                    },
                    stationaryHoldMs = zero.getLong("stationaryHoldMs"),
                    minStationarySamples = zero.getInt("minStationarySamples"),
                ),
                quality = QualityConfig(
                    maxSampleGapNs = quality.getLong("maxSampleGapNs"),
                    maxSampleAgeNs = quality.getLong("maxSampleAgeNs"),
                    warnSpeedAccuracyMps = if (quality.isNull("warnSpeedAccuracyMps")) null else quality.getDouble("warnSpeedAccuracyMps"),
                    failSpeedAccuracyMps = if (quality.isNull("failSpeedAccuracyMps")) null else quality.getDouble("failSpeedAccuracyMps"),
                    rejectMock = quality.getBoolean("rejectMock"),
                    rejectNegativeSpeed = quality.getBoolean("rejectNegativeSpeed"),
                ),
                timeoutNs = o.getLong("timeoutNs"),
                expectedSourceId = o.getString("expectedSourceId"),
                algorithmVersion = version,
            )
        }

        // Deterministic across org.json implementations (key order and null handling differ).
        private fun controlHash(result: PerformanceResult): String {
            val rows = buildString {
                appendLine(result.inputRows)
                for (c in result.controls) appendLine("${c.afterSamples}:${c.watchdogNanos ?: "cancel"}")
            }
            return MessageDigest.getInstance("SHA-256").digest(rows.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }

        internal fun resultToJson(
            result: PerformanceResult,
            attemptId: String,
            samplesFile: String,
            samplesSha256: String,
            version: Int,
        ): JSONObject {
            fun cross(c: CrossingPoint?) = if (c == null) JSONObject.NULL else JSONObject()
                .put("timeNanos", c.timeNanos)
                .put("speedMps", c.speedMps)
                .put("beforeSequence", c.beforeSequence)
                .put("afterSequence", c.afterSequence)
                .put("alpha", c.alpha)
            return JSONObject()
                .put("schema", 2)
                .put("resultVersion", version)
                .put("attemptId", attemptId)
                .put("inputRows", result.inputRows)
                .put("controlSha256", controlHash(result))
                .put("controls", JSONArray(result.controls.map { c ->
                    JSONObject().put("afterSamples", c.afterSamples)
                        .put("type", if (c.watchdogNanos == null) "cancel" else "watchdog")
                        .put("nowNanos", c.watchdogNanos)
                }))
                .put("algorithmVersion", result.algorithmVersion)
                .put("phase", result.phase.name)
                .put("quality", result.quality.name)
                .put("reasons", JSONArray(result.reasons.map { it.name }))
                .put("durationNs", result.durationNs)
                .put("distanceMeters", result.distanceMeters)
                .put("zeroDefinition", result.zeroDefinition)
                .put("start", cross(result.start))
                .put("end", cross(result.end))
                .put("config", configToJson(result.config))
                .put("stats", JSONObject()
                    .put("acceptedSamples", result.stats.acceptedSamples)
                    .put("rejectedSamples", result.stats.rejectedSamples)
                    .put("maxGapNs", result.stats.maxGapNs)
                    .put("measuredMeanHz", result.stats.measuredMeanHz)
                    .put("speedAccuracyUnknown", result.stats.speedAccuracyUnknown))
                .put("samplesFile", samplesFile)
                .put("samplesSha256", samplesSha256)
                .put("note", "Interpolation refines threshold crossings only; it does not create GNSS precision.")
        }

        fun resultFromJson(o: JSONObject): PerformanceResult {
            fun cross(key: String): CrossingPoint? {
                if (o.isNull(key)) return null
                val c = o.getJSONObject(key)
                return CrossingPoint(
                    timeNanos = c.getLong("timeNanos"),
                    speedMps = c.getDouble("speedMps"),
                    beforeSequence = c.getLong("beforeSequence"),
                    afterSequence = c.getLong("afterSequence"),
                    alpha = c.getDouble("alpha"),
                )
            }
            val reasons = mutableListOf<QualityReason>()
            val arr = o.getJSONArray("reasons")
            for (i in 0 until arr.length()) reasons.add(QualityReason.valueOf(arr.getString(i)))
            val stats = o.getJSONObject("stats")
            val schema = o.optInt("schema", 1)
            require(schema == 1 || schema == 2) { "不支持的成绩格式" }
            val events = if (schema == 2) o.getJSONArray("controls") else JSONArray()
            val controls = List(events.length()) { i ->
                val event = events.getJSONObject(i)
                val after = event.getInt("afterSamples")
                require(after >= 0)
                when (event.getString("type")) {
                    "cancel" -> ScoreControl(after, null)
                    "watchdog" -> ScoreControl(after, event.getLong("nowNanos"))
                    else -> error("未知的成绩控制事件")
                }
            }
            val source = o.getJSONObject("config")
            val config = configFromJson(source)
            // 1.1 stored the actual threshold only in its generated definition. Display only.
            val recordedLaunch = if (schema == 1 && config.algorithmVersion == "perf-engine-1.1.0" &&
                !source.getJSONObject("zero").has("accelLaunchSpeedKmh")) {
                Regex("""(?:^|, )accelLaunch=([^ ]+) km/h(?:,|$)""")
                    .find(o.getString("zeroDefinition"))?.groupValues?.get(1)?.toDoubleOrNull()
            } else null
            return PerformanceResult(
                config = if (recordedLaunch == null) config else
                    config.copy(zero = config.zero.copy(accelLaunchSpeedKmh = recordedLaunch)),
                inputRows = if (schema == 2) o.getInt("inputRows") else 0,
                phase = PerformancePhase.valueOf(o.getString("phase")),
                quality = QualityTier.valueOf(o.getString("quality")),
                reasons = reasons,
                start = cross("start"),
                end = cross("end"),
                durationNs = if (o.isNull("durationNs")) null else o.getLong("durationNs"),
                distanceMeters = if (o.isNull("distanceMeters")) null else o.getDouble("distanceMeters"),
                stats = AttemptStats(
                    acceptedSamples = stats.getInt("acceptedSamples"),
                    rejectedSamples = stats.getInt("rejectedSamples"),
                    maxGapNs = stats.getLong("maxGapNs"),
                    measuredMeanHz = if (stats.isNull("measuredMeanHz")) null else stats.getDouble("measuredMeanHz"),
                    speedAccuracyUnknown = stats.getBoolean("speedAccuracyUnknown"),
                    reasons = reasons,
                ),
                algorithmVersion = o.getString("algorithmVersion"),
                zeroDefinition = o.getString("zeroDefinition"),
                controls = controls,
            )
        }

        private fun parseSampleLine(line: String): SpeedSample {
            val p = line.split(',', limit = 12)
            require(p.size == 12) { "速度样本列数不符" }
            fun optDouble(s: String) = s.takeIf { it.isNotBlank() }?.toDouble()
            fun optLong(s: String) = s.takeIf { it.isNotBlank() }?.toLong()
            return SpeedSample(
                sourceId = p[1],
                channelKind = p[2],
                sequence = p[0].toLong(),
                clockDomain = p[3],
                sampleTimeNanos = p[4].toLong(),
                receivedTimeNanos = p[5].toLong(),
                utcMillis = optLong(p[6]),
                speedMps = optDouble(p[7]),
                speedAccuracyMps = optDouble(p[8]),
                valid = p[9].toBooleanStrict(),
                mock = p[10].toBooleanStrict(),
                rawReference = p.getOrNull(11)?.takeIf { it.isNotBlank() },
            )
        }

    }
}

data class AttemptHandle(
    val id: String,
    val dir: File,
    val config: PerformanceConfig,
    val sampleWriter: BufferedWriter,
    val samplesFile: File,
    var samplesAlreadyClosed: Boolean = false,
    var closeFailed: Boolean = false,
)

internal data class ScoreHistory(
    val latest: Pair<Int, PerformanceResult>?,
    val blocked: String?,
)

data class AttemptSummary(
    val id: String,
    val dir: File,
    val modifiedMs: Long,
    val mode: PerformanceMode,
    val startSpeedKmh: Double,
    val endSpeedKmh: Double,
    val latestVersion: Int?,
    val latestPhase: PerformancePhase?,
    val latestQuality: QualityTier?,
    val latestDurationNs: Long?,
    val latestDistanceMeters: Double?,
    val historyNote: String? = null,
)
