// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.tts

import android.content.Context
import helium314.keyboard.latin.utils.LogCatcher
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.RandomAccessFile
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class TtsStatusSnapshot(
    val engineState: String = "Idle",
    val activeVoice: String = "",
    val lastSampleRateHz: Int = 0,
    val lastSynthMs: Long = 0L,
    val lastError: String = "",
    val updatedAtMs: Long = 0L
)

/**
 * Isolated zero-PII diagnostic logger and status store for the `:tts` process.
 * Never touches `main` process `vianboard_active.log` directly (avoiding cross-process file races)
 * and strictly never records spoken text, SSML markup, phonemes, or URIs.
 */
object TtsDiagnostics {
    private const val TAG = "RHVoiceTTS"
    private const val MAX_LOG_BYTES = 64L * 1024L
    private const val RETAIN_LOG_BYTES = 32 * 1024

    private val diagFileJvmLock = ReentrantLock()
    private val statusFileJvmLock = ReentrantLock()

    private val lineFormatLocal = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    @JvmStatic
    fun i(context: Context, tag: String, message: String) = write(context, 'I', tag, message, null)

    @JvmStatic
    fun w(context: Context, tag: String, message: String, throwable: Throwable? = null) =
        write(context, 'W', tag, message, throwable)

    @JvmStatic
    fun e(context: Context, tag: String, message: String, throwable: Throwable? = null) =
        write(context, 'E', tag, message, throwable)

    private val URI_SCRUB_REGEX = Regex("""(?:content|file|http|https)://\S+""", RegexOption.IGNORE_CASE)

    internal fun scrubUris(value: String): String =
        URI_SCRUB_REGEX.replace(value, "<redacted-uri>")

    private fun write(
        context: Context,
        level: Char,
        tag: String,
        message: String,
        throwable: Throwable?
    ) {
        val safeMessage = scrubUris(message).replace('\n', ' ').replace('\r', ' ').take(300)
        val logcatMsg = if (throwable != null) "$safeMessage (${throwable.javaClass.simpleName})" else safeMessage
        runCatching {
            when (level) {
                'E' -> android.util.Log.e(tag, logcatMsg)
                'W' -> android.util.Log.w(tag, logcatMsg)
                else -> android.util.Log.i(tag, logcatMsg)
            }
        }

        val now = System.currentTimeMillis()
        val ts = lineFormatLocal.get()?.format(Date(now)) ?: now.toString()
        val trace = throwable?.let {
            val sw = StringWriter()
            it.printStackTrace(PrintWriter(sw))
            scrubUris(sw.toString().trim())
        }

        val line = buildString {
            append(ts).append(" [").append(level).append("] ").append(tag).append(": ").append(safeMessage)
            if (!trace.isNullOrEmpty()) {
                append('\n').append(trace)
            }
        }

        runCatching {
            diagFileJvmLock.withLock {
                val file = TtsPaths.diagnosticsFile(context)
                file.parentFile?.mkdirs()
                val lockTarget = File(TtsPaths.rootDir(context), "tts_diag.lock")
                RandomAccessFile(lockTarget, "rw").use { raf ->
                    raf.channel.lock().use {
                        if (file.exists() && file.length() > MAX_LOG_BYTES) {
                            trimDiagnosticsFileLocked(file)
                        }
                        FileOutputStream(file, true).bufferedWriter(Charsets.UTF_8).use { writer ->
                            writer.write(line)
                            writer.newLine()
                        }
                    }
                }
            }
        }
    }

    private fun trimDiagnosticsFileLocked(file: File) {
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return
        if (text.length <= RETAIN_LOG_BYTES) return
        val slice = text.takeLast(RETAIN_LOG_BYTES)
        val firstNewline = slice.indexOf('\n')
        val cleanTail = if (firstNewline >= 0 && firstNewline + 1 < slice.length) {
            slice.substring(firstNewline + 1)
        } else {
            slice
        }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(cleanTail, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(cleanTail, Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun readEntries(context: Context, maxLines: Int = 120): List<LogCatcher.LogEntry> {
        return runCatching {
            diagFileJvmLock.withLock {
                val file = TtsPaths.diagnosticsFile(context)
                if (!file.exists() || file.length() == 0L) return emptyList()
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                val parsed = ArrayList<LogCatcher.LogEntry>()
                var current: LogCatcher.LogEntry? = null
                val stack = StringBuilder()

                fun flush() {
                    val entry = current ?: return
                    parsed.add(
                        if (stack.isNotEmpty()) entry.copy(stackTrace = stack.toString().trim())
                        else entry
                    )
                    current = null
                    stack.setLength(0)
                }

                file.readLines(Charsets.UTF_8).forEach { line ->
                    val parsedLine = parseLine(line, fmt)
                    if (parsedLine != null) {
                        flush()
                        current = parsedLine
                    } else if (current != null && line.isNotBlank()) {
                        if (stack.isNotEmpty()) stack.append('\n')
                        stack.append(line)
                    }
                }
                flush()
                parsed.takeLast(maxLines)
            }
        }.getOrElse { emptyList() }
    }

    private fun parseLine(line: String, fmt: SimpleDateFormat): LogCatcher.LogEntry? {
        if (line.length < 29 || line[23] != ' ' || line[24] != '[' || line[26] != ']' || line[27] != ' ') {
            return null
        }
        val ts = runCatching { fmt.parse(line.substring(0, 23))?.time }.getOrNull() ?: return null
        val level = line[25]
        val rest = line.substring(28)
        val colonIdx = rest.indexOf(": ")
        if (colonIdx <= 0) return null
        return LogCatcher.LogEntry(
            timestamp = ts,
            level = level,
            tag = rest.substring(0, colonIdx),
            message = rest.substring(colonIdx + 2)
        )
    }

    fun clear(context: Context) {
        runCatching {
            diagFileJvmLock.withLock {
                val file = TtsPaths.diagnosticsFile(context)
                if (file.exists()) file.delete()
            }
        }
    }

    fun updateStatus(
        context: Context,
        engineState: String,
        activeVoice: String = "",
        lastSampleRateHz: Int = 0,
        lastSynthMs: Long = 0L,
        lastError: String = ""
    ) {
        runCatching {
            statusFileJvmLock.withLock {
                val props = Properties().apply {
                    setProperty("engine_state", engineState)
                    setProperty("active_voice", activeVoice)
                    setProperty("sample_rate_hz", lastSampleRateHz.toString())
                    setProperty("last_synth_ms", lastSynthMs.toString())
                    setProperty("last_error", scrubUris(lastError).take(160))
                    setProperty("updated_at_ms", System.currentTimeMillis().toString())
                }
                val target = TtsPaths.statusFile(context)
                target.parentFile?.mkdirs()
                val tmp = File(target.parentFile, "${target.name}.${android.os.Process.myPid()}.tmp")
                FileOutputStream(tmp).use { out ->
                    props.store(out, "Vianboard TTS Status (Zero PII)")
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            }
        }
    }

    fun readStatus(context: Context): TtsStatusSnapshot {
        return runCatching {
            statusFileJvmLock.withLock {
                val file = TtsPaths.statusFile(context)
                if (!file.exists()) return TtsStatusSnapshot()
                val props = Properties()
                FileInputStream(file).use { props.load(it) }
                TtsStatusSnapshot(
                    engineState = props.getProperty("engine_state", "Idle"),
                    activeVoice = props.getProperty("active_voice", ""),
                    lastSampleRateHz = props.getProperty("sample_rate_hz", "0").toIntOrNull() ?: 0,
                    lastSynthMs = props.getProperty("last_synth_ms", "0").toLongOrNull() ?: 0L,
                    lastError = props.getProperty("last_error", ""),
                    updatedAtMs = props.getProperty("updated_at_ms", "0").toLongOrNull() ?: 0L
                )
            }
        }.getOrElse { TtsStatusSnapshot() }
    }
}
