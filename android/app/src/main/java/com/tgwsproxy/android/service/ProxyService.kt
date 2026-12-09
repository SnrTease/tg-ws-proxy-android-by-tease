package com.tgwsproxy.android.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.tgwsproxy.android.R
import com.tgwsproxy.android.core.ConfigParsing
import com.tgwsproxy.android.core.ProxyLog
import com.tgwsproxy.android.core.ProxyServer
import com.tgwsproxy.android.core.Stats
import com.tgwsproxy.android.core.brief
import com.tgwsproxy.android.core.humanBytes
import com.tgwsproxy.android.data.SettingsRepository
import com.tgwsproxy.android.ui.MainActivity
import java.net.BindException
import java.net.SocketException
import java.util.concurrent.Executors

/**
 * Foreground service hosting the proxy (the Android counterpart of the
 * desktop tray app): starts/stops/restarts [ProxyServer] and keeps an
 * ongoing notification with live stats.
 */
class ProxyService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val stats = Stats()
    @Volatile
    private var server: ProxyServer? = null

    @Volatile
    private var destroyed = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifText: String? = null

    private val ticker = object : Runnable {
        override fun run() {
            val snap = stats.snapshot()
            ProxyState.setStats(snap)
            updateNotification()
            main.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                return START_NOT_STICKY
            }
            else -> {
                destroyed = false
                // Must call startForeground promptly after startForegroundService().
                goForeground(buildNotification(getString(R.string.status_starting)))
                startProxy()
            }
        }
        return START_STICKY
    }

    private fun goForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, n, type)
    }

    private fun startProxy() {
        ProxyState.setStatus(ProxyState.Status.Starting)
        worker.execute {
            server?.stop()
            server = null
            val settings = SettingsRepository.get(this).current
            LogStore.configure(settings.verbose, settings.logMaxMb)
            val config = try {
                settings.toProxyConfig()
            } catch (e: ConfigParsing.DcIpError) {
                fail(ProxyState.FailReason.CONFIG, e.entry)
                return@execute
            }
            val srv = ProxyServer(config, stats) { err ->
                fail(classify(err), err.brief())
            }
            try {
                srv.start()
            } catch (e: Exception) {
                ProxyLog.e("Failed to start proxy: ${e.brief()}")
                fail(classify(e), e.brief())
                return@execute
            }
            if (destroyed) {
                srv.stop()
                return@execute
            }
            server = srv
            main.post {
                setWakeLock(settings.wakeLock)
                ProxyState.setStatus(ProxyState.Status.Running(srv.link, config.host, config.port))
                lastNotifText = null
                main.removeCallbacks(ticker)
                main.post(ticker)
            }
        }
    }

    private fun classify(e: Throwable): ProxyState.FailReason {
        val msg = (e.message ?: "").lowercase()
        return when {
            e is BindException && ("in use" in msg || "eaddrinuse" in msg) -> ProxyState.FailReason.PORT_BUSY
            e is BindException && ("permission" in msg || "eacces" in msg) -> ProxyState.FailReason.PERMISSION
            e is SecurityException -> ProxyState.FailReason.PERMISSION
            e is BindException || (e is SocketException && "assign" in msg) -> ProxyState.FailReason.BAD_ADDRESS
            else -> ProxyState.FailReason.OTHER
        }
    }

    private fun fail(reason: ProxyState.FailReason, detail: String) {
        main.post {
            ProxyState.setStatus(ProxyState.Status.Failed(reason, detail))
            shutdownService()
        }
    }

    private fun stopEverything() {
        ProxyState.setStatus(ProxyState.Status.Stopped)
        shutdownService()
    }

    private fun shutdownService() {
        destroyed = true
        main.removeCallbacks(ticker)
        setWakeLock(false)
        val s = server
        server = null
        worker.execute { s?.stop() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacks(ticker)
        setWakeLock(false)
        val s = server
        server = null
        worker.execute { s?.stop() }
        if (ProxyState.status.value !is ProxyState.Status.Failed) {
            ProxyState.setStatus(ProxyState.Status.Stopped)
        }
        super.onDestroy()
    }

    // Opt-in setting: held exactly while the proxy runs, released on stop.
    @SuppressLint("WakelockTimeout", "Wakelock")
    private fun setWakeLock(enabled: Boolean) {
        if (enabled && wakeLock == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TgWsProxy:proxy").apply {
                setReferenceCounted(false)
                acquire()
            }
        } else if (!enabled) {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
    }

    private fun updateNotification() {
        val st = ProxyState.status.value as? ProxyState.Status.Running ?: return
        val snap = ProxyState.stats.value
        val text = getString(
            R.string.notif_text,
            "${st.host}:${st.port}", snap.active, humanBytes(snap.bytesUp), humanBytes(snap.bytesDown),
        )
        if (text == lastNotifText) return
        lastNotifText = text
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text, st.link))
    }

    private fun buildNotification(text: String, link: String? = null): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ProxyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(if (link != null) R.string.notif_title_running else R.string.app_name))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.btn_stop), stop)
        if (link != null) {
            launchTelegramIntent()?.let { tgIntent ->
                val tg = PendingIntent.getActivity(
                    this, 2, tgIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                b.addAction(0, getString(R.string.notif_action_telegram), tg)
            }
        }
        return b.build()
    }

    private fun launchTelegramIntent(): Intent? {
        val packages = listOf(
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.telegram.plus",
            "org.thunderdog.challegram",
            "tw.nekomimi.nekogram",
            "nekox.messenger",
        )
        for (pkg in packages) {
            packageManager.getLaunchIntentForPackage(pkg)?.let {
                return it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
        }
        return null
    }

    companion object {
        const val ACTION_START = "com.tgwsproxy.android.START"
        const val ACTION_STOP = "com.tgwsproxy.android.STOP"
        private const val CHANNEL_ID = "proxy"
        private const val NOTIF_ID = 1
        private const val TICK_MS = 2000L

        /** Process-wide so a stop in one service instance is ordered before a start in the next. */
        private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "proxy-control").apply { isDaemon = true } }

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, ProxyService::class.java).setAction(ACTION_START),
            )
        }

        /** Restart with fresh settings (only if currently running). */
        fun restartIfRunning(context: Context) {
            if (ProxyState.isActive) start(context)
        }

        fun stop(context: Context) {
            if (!ProxyState.isActive) {
                ProxyState.setStatus(ProxyState.Status.Stopped)
                return
            }
            context.startService(Intent(context, ProxyService::class.java).setAction(ACTION_STOP))
        }

        fun createChannel(context: Context) {
            val nm = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID, context.getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) }
            nm.createNotificationChannel(ch)
        }
    }
}
