package com.tgwsproxy.android.core

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Minimal logger for the proxy core (no Android dependencies so the core is
 * unit-testable on the JVM). Messages are passed through the same domain
 * censoring as the desktop app (DomainCensorFilter) before reaching sinks.
 */
object ProxyLog {
    enum class Level(val tag: String) { DEBUG("DEBUG"), INFO("INFO "), WARN("WARN "), ERROR("ERROR") }

    class Entry(val time: Long, val level: Level, val message: String) {
        fun format(): String = "${timeFmt.get()!!.format(Date(time))}  ${level.tag}  $message"
    }

    fun interface Sink {
        fun onLog(entry: Entry)
    }

    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("HH:mm:ss", Locale.US)
    }

    private val sinks = CopyOnWriteArrayList<Sink>()

    @Volatile
    var verbose: Boolean = false

    /** Censor non-Telegram domains in log output, as the desktop build does. */
    @Volatile
    var censorDomains: Boolean = true

    fun addSink(sink: Sink) {
        sinks.addIfAbsent(sink)
    }

    fun removeSink(sink: Sink) {
        sinks.remove(sink)
    }

    inline fun d(msg: () -> String) {
        if (verbose) emit(Level.DEBUG, msg())
    }

    fun i(msg: String) = emit(Level.INFO, msg)
    fun w(msg: String) = emit(Level.WARN, msg)
    fun e(msg: String, t: Throwable? = null) =
        emit(Level.ERROR, if (t != null) "$msg\n${t.stackTraceToString()}" else msg)

    fun emit(level: Level, msg: String) {
        if (sinks.isEmpty()) return
        val entry = Entry(System.currentTimeMillis(), level, if (censorDomains) DomainCensor.censor(msg) else msg)
        for (s in sinks) {
            try {
                s.onLog(entry)
            } catch (_: Throwable) {
            }
        }
    }
}

/** Port of DomainCensorFilter from proxy/utils.py. */
object DomainCensor {
    private val pattern = Regex(
        "(?<![\\w-])(?:[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?\\.)+[a-zA-Z]{2,}(?![\\w-])"
    )

    fun censor(msg: String): String = pattern.replace(msg) { m ->
        val domain = m.value
        val normalized = domain.lowercase().trimEnd('.')
        if (normalized == "telegram.org" || normalized.endsWith(".telegram.org") || normalized.endsWith(".log")) {
            return@replace domain
        }
        val parts = domain.split('.')
        if (parts.size < 2) return@replace domain
        parts.mapIndexed { i, part ->
            if (i == parts.size - 1) part
            else part.substring(0, part.length / 2) + "*".repeat(part.length - part.length / 2)
        }.joinToString(".")
    }
}

/** Size-capped log file with a single rotated backup (mirrors the desktop log rotation). */
class FileLogSink(private val file: File, maxBytes: Long) : ProxyLog.Sink {
    private val limit = maxBytes.coerceAtLeast(64 * 1024)
    private var writer: OutputStreamWriter? = null
    private var written = 0L

    @Synchronized
    override fun onLog(entry: ProxyLog.Entry) {
        val line = entry.format() + "\n"
        val w = writer ?: open()
        w.write(line)
        w.flush()
        written += line.length
        if (written >= limit) rotate()
    }

    private fun open(): OutputStreamWriter {
        file.parentFile?.mkdirs()
        written = if (file.exists()) file.length() else 0L
        return OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8).also { writer = it }
    }

    private fun rotate() {
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        writer = null
        val backup = File(file.parentFile, file.name + ".1")
        backup.delete()
        file.renameTo(backup)
        written = 0
    }

    @Synchronized
    fun close() {
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        writer = null
    }
}

/** Short exception description for logs (class name without package, so it is not mistaken for a domain). */
fun Throwable.brief(): String = javaClass.simpleName + (message?.let { ": $it" } ?: "")
