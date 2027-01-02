package com.tgwsproxy.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.tgwsproxy.android.R
import com.tgwsproxy.android.awgcore.Awgcore
import com.tgwsproxy.android.awgcore.Logger
import com.tgwsproxy.android.core.NetPlatform
import com.tgwsproxy.android.core.ProxyLog
import com.tgwsproxy.android.core.brief
import com.tgwsproxy.android.core.humanBytes
import com.tgwsproxy.android.data.AppSettings
import com.tgwsproxy.android.data.SettingsRepository
import com.tgwsproxy.android.ui.MainActivity
import com.tgwsproxy.android.vpn.CallsVpnState
import com.tgwsproxy.android.vpn.WarpClient
import com.tgwsproxy.android.vpn.WgConfigParser
import com.tgwsproxy.android.vpn.WgParsedConfig
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.Executors

/**
 * Optional split-tunnel VPN service routing ONLY Telegram packages through an
 * AmneziaWG / WireGuard tunnel (MIT `amneziawg-go` v3 core).
 *
 * This allows Telegram voice/video calls (UDP) to work in Russia alongside the
 * lightweight MTProto proxy, without capturing traffic from other apps.
 */
class CallsVpnService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private var tunPfd: ParcelFileDescriptor? = null

    @Volatile
    private var stopping = false

    @Volatile
    private var activeMode = AppSettings.CALLS_VPN_MODE_AUTO_WARP

    @Volatile
    private var activeEndpoint = ""

    @Volatile
    private var warpEndpoints: List<Pair<String, Int>> = emptyList()

    @Volatile
    private var warpEpIdx = 0

    @Volatile
    private var activeConfig: WgParsedConfig? = null

    @Volatile
    private var startedAtMs = 0L

    @Volatile
    private var lastRotateAtMs = 0L

    private var lastNotifText: String? = null

    private val goLogger = Logger { level, msg ->
        when {
            level >= 2 -> ProxyLog.w("[VPN] $msg")
            level == 1 -> ProxyLog.i("[VPN] $msg")
            else -> ProxyLog.d { "[VPN] $msg" }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (stopping || !Awgcore.isRunning()) return
            try {
                val statsJson = JSONObject(Awgcore.getStats())
                val rx = statsJson.optLong("rx", 0L)
                val tx = statsJson.optLong("tx", 0L)
                val lastHs = statsJson.optLong("lastHandshake", 0L)
                val handshakeOk = lastHs > 0L

                val liveEp = Awgcore.getActiveEndpoint()
                if (liveEp.isNotBlank()) {
                    activeEndpoint = liveEp
                }

                CallsVpnState.setStatus(
                    CallsVpnState.Status.Running(
                        mode = activeMode,
                        endpoint = activeEndpoint,
                        rxBytes = rx,
                        txBytes = tx,
                        handshakeOk = handshakeOk,
                    ),
                )
                updateNotification(rx, tx, handshakeOk)
            } catch (e: Exception) {
                ProxyLog.d { "[VPN] stats error: ${e.brief()}" }
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                return START_NOT_STICKY
            }
            else -> {
                if (prepare(this) != null) {
                    fail(CallsVpnState.FailReason.PERMISSION_DENIED, "VPN permission not granted")
                    return START_NOT_STICKY
                }
                stopping = false
                goForeground(buildNotification(getString(R.string.calls_vpn_starting)))
                startVpn()
                return START_STICKY
            }
        }
    }

    private fun goForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, n, type)
    }

    private fun startVpn() {
        CallsVpnState.setStatus(CallsVpnState.Status.Starting)
        worker.execute {
            try {
                stopNativeLocked()
                if (stopping) return@execute

                val settings = SettingsRepository.get(this).current
                val mode = settings.callsVpnMode
                activeMode = mode

                if (mode == AppSettings.CALLS_VPN_MODE_CUSTOM_CONF) {
                    val raw = settings.callsVpnCustomConf.trim()
                    if (raw.isEmpty()) {
                        fail(CallsVpnState.FailReason.BAD_CONFIG, getString(R.string.calls_vpn_err_empty_conf))
                        return@execute
                    }
                    val cfg = try {
                        WgConfigParser.parse(raw)
                    } catch (e: Exception) {
                        fail(CallsVpnState.FailReason.BAD_CONFIG, e.brief())
                        return@execute
                    }
                    warpEndpoints = emptyList()
                    if (stopping) return@execute

                    val resolvedIp = resolveEndpointIp(cfg.endpointHost, cfg.endpointPort)
                    activeEndpoint = "$resolvedIp:${cfg.endpointPort}"
                    activeConfig = cfg

                    val pfd = establishTunnel(cfg.addresses, cfg.dnsServers, cfg.mtu, settings.callsVpnTelegramWeb, resolvedIp) ?: return@execute
                    tunPfd = pfd
                    val fd = pfd.detachFd()
                    tunPfd = null

                    val uapi = cfg.toUapiConfig(resolvedIp)
                    Awgcore.startTunnel(fd, uapi, goLogger)
                } else {
                    val masqueJson = try {
                        WarpClient.getOrEnrollMasque(this) { Awgcore.masqueEnroll() }
                    } catch (e: Exception) {
                        ProxyLog.e("MASQUE enroll failed: ${e.brief()}")
                        fail(CallsVpnState.FailReason.WARP_REGISTER_FAILED, e.brief())
                        return@execute
                    }
                    val obj = JSONObject(masqueJson)
                    val v4 = obj.getString("addressV4")
                    val v6 = obj.optString("addressV6").takeIf { it.isNotBlank() }
                    val ep = obj.optString("endpoint", "162.159.198.1")
                    val port = obj.optInt("port", 443)
                    activeEndpoint = "$ep:$port"
                    warpEndpoints = emptyList()
                    activeConfig = null

                    if (stopping) return@execute

                    val addrs = buildList {
                        add(WgConfigParser.parseCidr(if ('/' in v4) v4 else "$v4/32"))
                        if (v6 != null) add(WgConfigParser.parseCidr(if ('/' in v6) v6 else "$v6/128"))
                    }
                    val pfd = establishTunnel(addrs, listOf("1.1.1.1", "8.8.8.8"), 1280, settings.callsVpnTelegramWeb, ep) ?: return@execute
                    tunPfd = pfd
                    val fd = pfd.detachFd()
                    tunPfd = null

                    Awgcore.startMasqueTunnel(fd, masqueJson, goLogger)
                }

                if (stopping) {
                    Awgcore.stopTunnel()
                    return@execute
                }

                val now = System.currentTimeMillis()
                startedAtMs = now
                lastRotateAtMs = now
                lastNotifText = null
                ProxyLog.i("Calls VPN started (mode=$mode, ep=$activeEndpoint)")
                main.post {
                    CallsVpnState.setStatus(
                        CallsVpnState.Status.Running(mode = mode, endpoint = activeEndpoint, handshakeOk = false),
                    )
                    main.removeCallbacks(ticker)
                    main.post(ticker)
                }
            } catch (e: Exception) {
                ProxyLog.e("Failed to start Calls VPN: ${e.brief()}", e)
                fail(CallsVpnState.FailReason.OTHER, e.brief())
            }
        }
    }

    private fun establishTunnel(
        addresses: List<com.tgwsproxy.android.vpn.WgCidr>,
        dnsServers: List<String>,
        mtu: Int,
        includeTelegramWeb: Boolean,
        endpointIp: String,
    ): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession("TG Calls VPN")
            .setMtu(mtu)
            .setBlocking(false)

        var hasV6 = false
        for (a in addresses) {
            builder.addAddress(a.address, a.prefixLength)
            if (':' in a.address) hasV6 = true
        }

        if (includeTelegramWeb) {
            // Route Telegram IP ranges (t.me, telegram.me, telegram.org, web.telegram.org,
            // telegra.ph, telesco.pe, DC1-DC5) for ALL apps/browsers while excluding our own
            // proxy/MASQUE process to prevent routing loops. Other websites stay direct.
            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: PackageManager.NameNotFoundException) {
            }
            for ((cidr, prefix) in TELEGRAM_IPV4_ROUTES) {
                builder.addRoute(cidr, prefix)
            }
            if (hasV6) {
                for ((cidr, prefix) in TELEGRAM_IPV6_ROUTES) {
                    builder.addRoute(cidr, prefix)
                }
            }
            // Also route public DNS servers through the tunnel so ISP DNS hijacking/blocking
            // cannot break t.me / telegram.org / telegra.ph resolution (or other apps' DNS).
            for (dns in dnsServers) {
                val clean = dns.trim()
                if (clean.isEmpty() || clean == endpointIp) continue
                if (!isRoutablePublicIpLiteral(clean)) continue
                try {
                    val addr = InetAddress.getByName(clean)
                    if (addr is Inet4Address) {
                        builder.addRoute(clean, 32)
                    } else if (addr is Inet6Address && hasV6) {
                        builder.addRoute(clean, 128)
                    }
                } catch (_: Exception) {
                }
            }
            ProxyLog.i("Calls VPN routing mode: Telegram web & IP ranges across all browsers/apps")
        } else {
            var allowedAny = false
            for (pkg in TELEGRAM_PACKAGES) {
                try {
                    packageManager.getPackageInfo(pkg, 0)
                    builder.addAllowedApplication(pkg)
                    allowedAny = true
                } catch (_: PackageManager.NameNotFoundException) {
                }
            }
            if (!allowedAny) {
                fail(CallsVpnState.FailReason.NO_TELEGRAM_APP, "Telegram app not installed")
                return null
            }
            builder.addRoute("0.0.0.0", 0)
            if (hasV6) {
                builder.addRoute("::", 0)
            }
            ProxyLog.i("Calls VPN routing mode: Telegram app only (full tunnel incl. P2P calls)")
        }

        for (dns in dnsServers) {
            try {
                builder.addDnsServer(dns)
            } catch (_: Exception) {
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            builder.setMetered(false)
        }

        val pfd = builder.establish()
        if (pfd == null) {
            fail(CallsVpnState.FailReason.PERMISSION_DENIED, "VpnService.establish() returned null")
            return null
        }
        return pfd
    }

    private fun resolveEndpointIp(host: String, port: Int): String {
        val addrs = NetPlatform.resolveHost(host, port)
        val v4 = addrs.firstOrNull { it is Inet4Address }?.hostAddress
        return v4 ?: addrs.firstOrNull()?.hostAddress ?: host
    }

    private fun rotateWarpEndpoint() {
        val cfg = activeConfig ?: return
        val eps = warpEndpoints
        if (eps.isEmpty()) return
        warpEpIdx = (warpEpIdx + 1) % eps.size
        val (host, port) = eps[warpEpIdx]
        worker.execute {
            if (stopping || !Awgcore.isRunning()) return@execute
            try {
                val ip = resolveEndpointIp(host, port)
                val updated = cfg.copy(endpointHost = host, endpointPort = port)
                Awgcore.updateConfig(updated.toUapiConfig(ip))
                activeConfig = updated
                activeEndpoint = "$ip:$port"
                ProxyLog.i("Calls VPN rotated WARP endpoint -> $activeEndpoint")
            } catch (e: Exception) {
                ProxyLog.w("Calls VPN endpoint rotate failed: ${e.brief()}")
            }
        }
    }

    private fun stopNativeLocked() {
        try {
            Awgcore.stopTunnel()
        } catch (_: Exception) {
        }
        try {
            tunPfd?.close()
        } catch (_: Exception) {
        }
        tunPfd = null
    }

    private fun fail(reason: CallsVpnState.FailReason, detail: String) {
        main.post {
            CallsVpnState.setStatus(CallsVpnState.Status.Failed(reason, detail))
            shutdownService()
        }
    }

    private fun stopVpn() {
        CallsVpnState.setStatus(CallsVpnState.Status.Stopped)
        shutdownService()
    }

    private fun shutdownService() {
        stopping = true
        main.removeCallbacks(ticker)
        worker.execute { stopNativeLocked() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        ProxyLog.i("Calls VPN revoked by system (another VPN started)")
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopping = true
        main.removeCallbacks(ticker)
        worker.execute { stopNativeLocked() }
        if (CallsVpnState.status.value !is CallsVpnState.Status.Failed) {
            CallsVpnState.setStatus(CallsVpnState.Status.Stopped)
        }
        super.onDestroy()
    }

    private fun updateNotification(rx: Long, tx: Long, handshakeOk: Boolean) {
        val text = if (handshakeOk) {
            getString(R.string.calls_vpn_notif_connected, humanBytes(tx), humanBytes(rx))
        } else {
            getString(R.string.calls_vpn_notif_connecting, activeEndpoint)
        }
        if (text == lastNotifText) return
        lastNotifText = text
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 10, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 11, Intent(this, CallsVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.calls_vpn_title))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, getString(R.string.btn_stop), stop)
            .build()
    }

    companion object {
        const val ACTION_START = "com.tgwsproxy.android.CALLS_VPN_START"
        const val ACTION_STOP = "com.tgwsproxy.android.CALLS_VPN_STOP"
        private const val CHANNEL_ID = "calls_vpn"
        private const val NOTIF_ID = 2
        private const val TICK_MS = 2000L
        private const val HANDSHAKE_ROTATE_MS = 6000L

        val TELEGRAM_PACKAGES = listOf(
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.telegram.messenger.beta",
            "org.telegram.plus",
            "org.thunderdog.challegram",
            "tw.nekomimi.nekogram",
            "nekox.messenger",
            "com.radolyn.ayugram",
            "com.exteragram.messenger",
            "uz.unnarsx.cherrygram",
            "com.iMe.android",
            "org.forkgram.messenger",
            "app.nicegram",
        )

        private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

        private fun isRoutablePublicIpLiteral(ip: String): Boolean {
            if (!IPV4_LITERAL.matches(ip) && ':' !in ip) return false
            return try {
                val addr = InetAddress.getByName(ip)
                !addr.isLoopbackAddress &&
                    !addr.isAnyLocalAddress &&
                    !addr.isLinkLocalAddress &&
                    !addr.isSiteLocalAddress &&
                    !addr.isMulticastAddress
            } catch (_: Exception) {
                false
            }
        }

        // Covers t.me, telegram.me, telegram.org, web.telegram.org, telegra.ph, telesco.pe, DC1-DC5.
        val TELEGRAM_IPV4_ROUTES = listOf(
            "149.154.160.0" to 20,
            "91.108.4.0" to 22,
            "91.108.8.0" to 22,
            "91.108.12.0" to 22,
            "91.108.16.0" to 22,
            "91.108.20.0" to 22,
            "91.108.56.0" to 22,
            "91.105.192.0" to 23,
            "95.161.64.0" to 20,
            "185.76.151.0" to 24,
            "194.221.250.0" to 24,
        )

        val TELEGRAM_IPV6_ROUTES = listOf(
            "2001:67c:4e8::" to 48,
            "2001:b28:f23d::" to 48,
            "2001:b28:f23f::" to 48,
        )

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "calls-vpn-control").apply { isDaemon = true }
        }

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, CallsVpnService::class.java).setAction(ACTION_START),
            )
        }

        fun restartIfRunning(context: Context) {
            if (CallsVpnState.isActive) start(context)
        }

        fun stop(context: Context) {
            if (!CallsVpnState.isActive) {
                CallsVpnState.setStatus(CallsVpnState.Status.Stopped)
                return
            }
            context.startService(Intent(context, CallsVpnService::class.java).setAction(ACTION_STOP))
        }

        fun createChannel(context: Context) {
            val nm = context.getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID, context.getString(R.string.calls_vpn_channel), NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) }
            nm.createNotificationChannel(ch)
        }
    }
}
