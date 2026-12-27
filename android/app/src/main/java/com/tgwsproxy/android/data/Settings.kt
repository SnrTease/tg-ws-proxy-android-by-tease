package com.tgwsproxy.android.data

import android.content.Context
import android.content.SharedPreferences
import com.tgwsproxy.android.core.ConfigParsing
import com.tgwsproxy.android.core.Obfuscation
import com.tgwsproxy.android.core.ProxyConfig
import com.tgwsproxy.android.core.toHex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Available circumvention strategies for Russia/censored networks. */
enum class ProxyStrategy(val id: String) {
    CLOUDFLARE_HTTP("cf_http"),
    CLOUDFLARE_TLS("cf_tls"),
    DIRECT_DC("direct_dc"),
    HYBRID("hybrid"),
    CUSTOM("custom");

    companion object {
        fun fromId(id: String?): ProxyStrategy =
            entries.firstOrNull { it.id == id } ?: CLOUDFLARE_HTTP
    }
}

/** App settings; mirrors the desktop tray config (utils/default_config.py). */
data class AppSettings(
    val strategy: String = ProxyStrategy.CLOUDFLARE_HTTP.id,
    val host: String = "127.0.0.1",
    val port: Int = 1443,
    val secret: String = newSecret(),
    val dcIp: List<String> = emptyList(),
    val poolSize: Int = 0,
    val bufKb: Int = 256,
    val cfproxy: Boolean = true,
    val cfproxyUserDomainEnabled: Boolean = false,
    val cfproxyUserDomains: List<String> = emptyList(),
    val cfproxyWorkerEnabled: Boolean = false,
    val cfproxyWorkerDomains: List<String> = emptyList(),
    val noSecure: Boolean = true,
    val forceTestDc: Boolean = false,
    val verbose: Boolean = false,
    val logMaxMb: Int = 5,
    val autostart: Boolean = false,
    val wakeLock: Boolean = false,
    val callsVpnMode: String = CALLS_VPN_MODE_AUTO_WARP,
    val callsVpnCustomConf: String = "",
    val callsVpnTelegramWeb: Boolean = false,
    val bypassExternalVpn: Boolean = true,
) {
    fun toProxyConfig(): ProxyConfig = ProxyConfig(
        port = port,
        host = host,
        secret = secret.lowercase(),
        dcRedirects = ConfigParsing.parseDcIpList(dcIp),
        bufferSize = bufKb.coerceAtLeast(4) * 1024,
        poolSize = poolSize.coerceAtLeast(0),
        fallbackCfproxy = cfproxy,
        cfproxyUserDomains = if (cfproxyUserDomainEnabled) cfproxyUserDomains else emptyList(),
        cfproxyWorkerDomains = if (cfproxyWorkerEnabled) cfproxyWorkerDomains else emptyList(),
        disableSecure = noSecure,
        forceTestDc = forceTestDc,
    )

    fun withStrategy(strat: ProxyStrategy): AppSettings = when (strat) {
        ProxyStrategy.CLOUDFLARE_HTTP -> copy(
            strategy = strat.id,
            cfproxy = true,
            noSecure = true,
            dcIp = emptyList(),
            poolSize = 0,
        )
        ProxyStrategy.CLOUDFLARE_TLS -> copy(
            strategy = strat.id,
            cfproxy = true,
            noSecure = false,
            dcIp = emptyList(),
            poolSize = 0,
        )
        ProxyStrategy.DIRECT_DC -> copy(
            strategy = strat.id,
            cfproxy = false,
            noSecure = true,
            dcIp = listOf("2:149.154.167.220", "4:149.154.167.220"),
            poolSize = 4,
        )
        ProxyStrategy.HYBRID -> copy(
            strategy = strat.id,
            cfproxy = true,
            noSecure = true,
            dcIp = listOf("4:149.154.167.220"),
            poolSize = 4,
        )
        ProxyStrategy.CUSTOM -> copy(
            strategy = strat.id,
        )
    }

    companion object {
        fun newSecret(): String = Obfuscation.randomBytes(16).toHex()

        const val CALLS_VPN_MODE_AUTO_WARP = "auto_warp"
        const val CALLS_VPN_MODE_CUSTOM_CONF = "custom_conf"
    }
}

/** Validation error keys map to string resources in the UI. */
enum class SettingsError { BAD_HOST, BAD_PORT, BAD_SECRET_LEN, BAD_SECRET_HEX, DC_FORMAT, DC_INVALID, BAD_NUMBER }

class SettingsValidation(val error: SettingsError, val detail: String = "")

fun AppSettings.validate(): SettingsValidation? {
    if (!ConfigParsing.isValidListenHost(host)) return SettingsValidation(SettingsError.BAD_HOST)
    if (port !in 1..65535) return SettingsValidation(SettingsError.BAD_PORT)
    if (secret.length != 32) return SettingsValidation(SettingsError.BAD_SECRET_LEN)
    if (!ConfigParsing.isValidSecret(secret)) return SettingsValidation(SettingsError.BAD_SECRET_HEX)
    try {
        ConfigParsing.parseDcIpList(dcIp)
    } catch (e: ConfigParsing.DcIpError) {
        return SettingsValidation(if (e.kind == "format") SettingsError.DC_FORMAT else SettingsError.DC_INVALID, e.entry)
    }
    if (poolSize < 0 || bufKb < 4 || logMaxMb < 1) return SettingsValidation(SettingsError.BAD_NUMBER)
    return null
}

class SettingsRepository private constructor(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val current: AppSettings get() = _settings.value

    private fun load(): AppSettings {
        val d = AppSettings()
        val secret = prefs.getString(K_SECRET, null)
        val s = AppSettings(
            strategy = prefs.getString(K_STRATEGY, d.strategy) ?: d.strategy,
            host = prefs.getString(K_HOST, d.host) ?: d.host,
            port = prefs.getInt(K_PORT, d.port),
            secret = secret ?: d.secret,
            dcIp = prefs.getString(K_DC_IP, null)?.let(::splitLines) ?: d.dcIp,
            poolSize = prefs.getInt(K_POOL, d.poolSize),
            bufKb = prefs.getInt(K_BUF, d.bufKb),
            cfproxy = prefs.getBoolean(K_CF, d.cfproxy),
            cfproxyUserDomainEnabled = prefs.getBoolean(K_CF_USER_EN, d.cfproxyUserDomainEnabled),
            cfproxyUserDomains = prefs.getString(K_CF_USER, null)?.let(ConfigParsing::coerceDomainList) ?: d.cfproxyUserDomains,
            cfproxyWorkerEnabled = prefs.getBoolean(K_CF_WORKER_EN, d.cfproxyWorkerEnabled),
            cfproxyWorkerDomains = prefs.getString(K_CF_WORKER, null)?.let(ConfigParsing::coerceDomainList) ?: d.cfproxyWorkerDomains,
            noSecure = prefs.getBoolean(K_NO_SECURE, d.noSecure),
            forceTestDc = prefs.getBoolean(K_TEST_DC, d.forceTestDc),
            verbose = prefs.getBoolean(K_VERBOSE, d.verbose),
            logMaxMb = prefs.getInt(K_LOG_MB, d.logMaxMb),
            autostart = prefs.getBoolean(K_AUTOSTART, d.autostart),
            wakeLock = prefs.getBoolean(K_WAKELOCK, d.wakeLock),
            callsVpnMode = prefs.getString(K_CALLS_VPN_MODE, d.callsVpnMode) ?: d.callsVpnMode,
            callsVpnCustomConf = prefs.getString(K_CALLS_VPN_CONF, d.callsVpnCustomConf) ?: d.callsVpnCustomConf,
            callsVpnTelegramWeb = prefs.getBoolean(K_CALLS_VPN_TG_WEB, d.callsVpnTelegramWeb),
            bypassExternalVpn = prefs.getBoolean(K_BYPASS_EXT_VPN, d.bypassExternalVpn),
        )
        // Persist the generated secret on first launch so the tg:// link stays stable.
        if (secret == null) save(s)
        return s
    }

    fun update(s: AppSettings) {
        save(s)
        _settings.value = s
    }

    private fun save(s: AppSettings) {
        prefs.edit()
            .putString(K_STRATEGY, s.strategy)
            .putString(K_HOST, s.host)
            .putInt(K_PORT, s.port)
            .putString(K_SECRET, s.secret.lowercase())
            .putString(K_DC_IP, s.dcIp.joinToString("\n"))
            .putInt(K_POOL, s.poolSize)
            .putInt(K_BUF, s.bufKb)
            .putBoolean(K_CF, s.cfproxy)
            .putBoolean(K_CF_USER_EN, s.cfproxyUserDomainEnabled)
            .putString(K_CF_USER, s.cfproxyUserDomains.joinToString(", "))
            .putBoolean(K_CF_WORKER_EN, s.cfproxyWorkerEnabled)
            .putString(K_CF_WORKER, s.cfproxyWorkerDomains.joinToString(", "))
            .putBoolean(K_NO_SECURE, s.noSecure)
            .putBoolean(K_TEST_DC, s.forceTestDc)
            .putBoolean(K_VERBOSE, s.verbose)
            .putInt(K_LOG_MB, s.logMaxMb)
            .putBoolean(K_AUTOSTART, s.autostart)
            .putBoolean(K_WAKELOCK, s.wakeLock)
            .putString(K_CALLS_VPN_MODE, s.callsVpnMode)
            .putString(K_CALLS_VPN_CONF, s.callsVpnCustomConf)
            .putBoolean(K_CALLS_VPN_TG_WEB, s.callsVpnTelegramWeb)
            .putBoolean(K_BYPASS_EXT_VPN, s.bypassExternalVpn)
            .apply()
    }

    companion object {
        private const val K_STRATEGY = "strategy"
        private const val K_HOST = "host"
        private const val K_PORT = "port"
        private const val K_SECRET = "secret"
        private const val K_DC_IP = "dc_ip"
        private const val K_POOL = "pool_size"
        private const val K_BUF = "buf_kb"
        private const val K_CF = "cfproxy"
        private const val K_CF_USER_EN = "cfproxy_user_domain_enabled"
        private const val K_CF_USER = "cfproxy_user_domain"
        private const val K_CF_WORKER_EN = "cfproxy_worker_enabled"
        private const val K_CF_WORKER = "cfproxy_worker_domain"
        private const val K_NO_SECURE = "no_secure"
        private const val K_TEST_DC = "force_test_dc"
        private const val K_VERBOSE = "verbose"
        private const val K_LOG_MB = "log_max_mb"
        private const val K_AUTOSTART = "autostart"
        private const val K_WAKELOCK = "wake_lock"
        private const val K_CALLS_VPN_MODE = "calls_vpn_mode"
        private const val K_CALLS_VPN_CONF = "calls_vpn_custom_conf"
        private const val K_CALLS_VPN_TG_WEB = "calls_vpn_telegram_web"
        private const val K_BYPASS_EXT_VPN = "bypass_external_vpn"

        fun splitLines(s: String): List<String> = s.lines().map { it.trim() }.filter { it.isNotEmpty() }

        @Volatile
        private var instance: SettingsRepository? = null

        fun get(context: Context): SettingsRepository =
            instance ?: synchronized(this) {
                instance ?: SettingsRepository(context.applicationContext).also { instance = it }
            }
    }
}
