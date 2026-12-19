package com.cmts.mobile.performance

import com.cmts.mobile.GNSS_GAP
import com.cmts.mobile.RecordingFinalization
import com.cmts.mobile.SessionCsvWriter
import com.cmts.mobile.isSimulatedGnss
import com.cmts.mobile.missingNmeaQuality
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest

internal data class ScoreInput<T>(val value: T, val sha256: String)

/** The digest belongs to the exact bytes consumed, not to a second lookup of the file name. */
internal fun <T> readScoreInput(file: File, parse: (InputStream) -> T): ScoreInput<T> {
    val digest = MessageDigest.getInstance("SHA-256")
    val value = DigestInputStream(file.inputStream(), digest).use { stream ->
        val result = parse(stream)
        check(stream.read() < 0) { "成绩输入未完整读取" }
        result
    }
    return ScoreInput(value, digest.digest().joinToString("") { "%02x".format(it) })
}

internal fun scoreJson(file: File) =
    readScoreInput(file) { JSONObject(it.bufferedReader().readText()) }

internal fun scoreHash(file: File) =
    readScoreInput(file) { it.copyTo(DiscardBytes) }.sha256

private object DiscardBytes : java.io.OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}

internal fun publishedScores(dir: File): List<Pair<Int, File>> =
    checkNotNull(dir.listFiles()) { "无法读取成绩目录" }.mapNotNull { f ->
        val match = RESULT_FILE.matchEntire(f.name) ?: return@mapNotNull null
        val n = checkNotNull(match.groupValues[1].toIntOrNull()) { "成绩版本号越界" }
        check(f.isFile && !Files.isSymbolicLink(f.toPath())) { "成绩文件异常：${f.name}" }
        n to f
    }

private val RESULT_FILE = Regex("""result-v([1-9]\d*)\.json""")

/**
 * Local private storage (min API 26). Publish only a fully written file. A same-directory hard link
 * fails atomically if the target already exists, even across processes; never fall back to overwrite.
 */
internal fun publishScore(
    dir: File,
    firstOnly: Boolean,
    build: (Int) -> JSONObject,
): Pair<Int, File> {
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("成绩发布已中断")
        val max = publishedScores(dir).maxOfOrNull { it.first } ?: 0
        check(!firstOnly || max == 0) { "原始成绩已存在，不能覆盖" }
        check(max < Int.MAX_VALUE) { "成绩版本已达到上限" }
        val version = max + 1
        val target = File(dir, "result-v$version.json")
        val data = build(version).toString(2).toByteArray()
        val tmp = File.createTempFile(".score-", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(data)
                out.fd.sync()
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("成绩发布已中断")
            try {
                Files.createLink(target.toPath(), tmp.toPath())
                return version to target
            } catch (taken: FileAlreadyExistsException) {
                if (firstOnly) throw taken
                // Another writer published this version; retry with a new filename and version body.
            }
        } finally {
            tmp.delete()
        }
    }
}

/** A closed recording is a separate input type, not a live performance attempt. */
internal fun readSessionScoreInput(session: File): ScoreInput<List<SpeedSample>> {
    check(File(session, "closed.marker").isFile) { "录制尚未结束，不能计算" }
    return readScoreInput(File(session, "samples.csv")) { stream ->
        val reader = stream.bufferedReader()
        require(reader.readLine() == SessionCsvWriter.HEADER) { "录制表头无效" }
        val samples = mutableListOf<SpeedSample>()
        reader.lineSequence().forEachIndexed { index, line ->
            val c = line.split(',')
            fun invalid(): Nothing = throw IllegalArgumentException("录制第 ${index + 2} 行格式无效")
            if (c.size < 7 || c[1].isBlank() || c[5].isBlank()) invalid()
            val sequence = c[0].toLongOrNull() ?: invalid()
            val time = c[2].toLongOrNull() ?: invalid()
            val received = c[3].toLongOrNull() ?: invalid()
            val utc = if (c[4].isEmpty()) null else c[4].toLongOrNull() ?: invalid()
            if (sequence < 0 || time < 0 || received < 0) invalid()
            if (!RecordingFinalization.completeSampleValues(c)) invalid()
            if (c[1] == GNSS_GAP) {
                samples += SpeedSample("phone.gps", "gnss", sequence, "session:${session.name}", time,
                    received, valid = false, rawReference = GNSS_GAP)
                return@forEachIndexed
            }
            if (c[1] != "phone.gps") return@forEachIndexed
            val speed = c[9].toDoubleOrNull()
            samples += SpeedSample("phone.gps", "gnss", sequence, "session:${session.name}", time,
                received, utc, speed, c[13].toDoubleOrNull(),
                valid = speed != null && !c[5].missingNmeaQuality(), mock = c[5].isSimulatedGnss())
        }
        require(samples.any { it.rawReference != GNSS_GAP }) { "会话缺少原始 GNSS 速度流" }
        samples
    }
}

internal fun saveSessionScore(
    session: File,
    config: PerformanceConfig,
    raw: ScoreInput<List<SpeedSample>>,
): PerformanceResult? {
    val result = PerformanceEngine().recompute(config, raw.value)
    if (result.phase !in setOf(PerformancePhase.Completed, PerformancePhase.Invalid)) return null
    PerformanceRepository.checkTerminal(result)
    publishScore(session, firstOnly = false) { version ->
        check(File(session, "closed.marker").isFile && scoreHash(File(session, "samples.csv")) == raw.sha256) {
            "录制输入已变化，停止发布"
        }
        PerformanceRepository.resultToJson(result, session.name, "samples.csv", raw.sha256, version)
            .put("origin", "closed-session")
            .put("originalAlgorithmVersion", config.algorithmVersion)
    }
    return result
}
