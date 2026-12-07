package com.tgwsproxy.android.service

import android.content.Context
import android.util.Log
import com.tgwsproxy.android.core.FileLogSink
import com.tgwsproxy.android.core.ProxyLog
import com.tgwsproxy.android.core.Stats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Process-wide proxy state observed by the UI, notification and QS tile. */
object ProxyState {
    sealed interface Status {
        data object Stopped : Status
        data object Starting : Status
        data class Running(val link: String, val host: String, val port: Int) : Status
        data class Failed(val reason: FailReason, val detail: String) : Status
    }

    enum class FailReason { PORT_BUSY, PERMISSION, BAD_ADDRESS, CONFIG, OTHER }

    private val _status = MutableStateFlow<Status>(Status.Stopped)
    val status: StateFlow<Status> = _status.asStateFlow()

    private val _stats = MutableStateFlow(Stats.Snapshot())
    val stats: StateFlow<Stats.Snapshot> = _stats.asStateFlow()

    internal fun setStatus(s: Status) {
        _status.value = s
    }

    internal fun setStats(s: Stats.Snapshot) {
        _stats.value = s
    }

    val isActive: Boolean
        get() = status.value.let { it is Status.Running || it is Status.Starting }
}

/** In-memory ring buffer of log lines for the Logs screen, plus logcat and file output. */
object LogStore {
    private const val MAX_LINES = 2000
    private val lock = Any()
    private val buffer = ArrayDeque<String>()
    private var dirty = false

    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private var fileSink: FileLogSink? = null
    lateinit var logFile: File
        private set

    private val flusher = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "log-flush").apply { isDaemon = true }
    }

    private val memorySink = ProxyLog.Sink { e ->
        val line = e.format()
        synchronized(lock) {
            buffer.addLast(line)
            while (buffer.size > MAX_LINES) buffer.removeFirst()
            dirty = true
        }
    }

    private val logcatSink = ProxyLog.Sink { e ->
        val prio = when (e.level) {
            ProxyLog.Level.DEBUG -> Log.DEBUG
            ProxyLog.Level.INFO -> Log.INFO
            ProxyLog.Level.WARN -> Log.WARN
            ProxyLog.Level.ERROR -> Log.ERROR
        }
        Log.println(prio, "TgWsProxy", e.message)
    }

    fun install(context: Context) {
        logFile = File(context.filesDir, "logs/proxy.log")
        ProxyLog.addSink(memorySink)
        ProxyLog.addSink(logcatSink)
        flusher.scheduleWithFixedDelay({
            val snapshot = synchronized(lock) {
                if (!dirty) return@scheduleWithFixedDelay
                dirty = false
                buffer.toList()
            }
            _lines.value = snapshot
        }, 300, 300, TimeUnit.MILLISECONDS)
    }

    @Synchronized
    fun configure(verbose: Boolean, logMaxMb: Int) {
        ProxyLog.verbose = verbose
        fileSink?.let {
            ProxyLog.removeSink(it)
            it.close()
        }
        fileSink = FileLogSink(logFile, logMaxMb.coerceAtLeast(1) * 1024L * 1024L).also { ProxyLog.addSink(it) }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            dirty = true
        }
    }

    fun text(maxChars: Int = 400_000): String {
        val all = synchronized(lock) { buffer.joinToString("\n") }
        return if (all.length > maxChars) all.takeLast(maxChars) else all
    }
}
