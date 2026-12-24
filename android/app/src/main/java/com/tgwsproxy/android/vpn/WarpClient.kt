package com.tgwsproxy.android.vpn

import android.content.Context
import com.tgwsproxy.android.core.NetPlatform
import com.tgwsproxy.android.core.ProxyLog
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class WarpProfile(
    val privateKeyBase64: String,
    val publicKeyBase64: String,
    val peerPublicKeyBase64: String,
    val addressV4: String,
    val addressV6: String?,
    val endpointHost: String,
    val endpointPort: Int,
)

/**
 * Registers and caches a free Cloudflare WARP WireGuard/AmneziaWG device profile.
 * Reuses [NetPlatform.connect] so DNS-over-HTTPS bypass applies automatically if
 * the ISP poisons system DNS for `api.cloudflareclient.com`.
 */
object WarpClient {
    private const val PREFS_NAME = "warp_profile"
    private const val K_MASQUE_JSON = "masque_profile_json"
    private const val K_PRIV = "private_key"
    private const val K_PUB = "public_key"
    private const val K_PEER_PUB = "peer_public_key"
    private const val K_V4 = "addr_v4"
    private const val K_V6 = "addr_v6"
    private const val K_EP_HOST = "ep_host"
    private const val K_EP_PORT = "ep_port"

    private const val API_HOST = "api.cloudflareclient.com"
    private const val API_PATH = "/v0a4005/reg"
    private const val CLIENT_VERSION = "a-6.30-4005"

    val FALLBACK_ENDPOINTS: List<Pair<String, Int>> = listOf(
        "162.159.192.1" to 2408,
        "162.159.193.1" to 2408,
        "162.159.195.1" to 2408,
        "188.114.96.1" to 2408,
        "188.114.97.1" to 2408,
        "162.159.192.1" to 500,
        "162.159.192.1" to 4500,
        "162.159.193.1" to 1701,
    )

    fun loadCachedMasqueJson(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(K_MASQUE_JSON, null)

    fun saveCachedMasqueJson(context: Context, json: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(K_MASQUE_JSON, json)
            .apply()
    }

    fun getOrEnrollMasque(context: Context, enroll: () -> String): String {
        loadCachedMasqueJson(context)?.takeIf { it.isNotBlank() }?.let { return it }
        ProxyLog.i("MASQUE: enrolling free Cloudflare WARP profile...")
        val json = enroll()
        saveCachedMasqueJson(context, json)
        ProxyLog.i("MASQUE: enrolled successfully")
        return json
    }

    fun loadCached(context: Context): WarpProfile? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val priv = prefs.getString(K_PRIV, null) ?: return null
        val pub = prefs.getString(K_PUB, null) ?: return null
        val peerPub = prefs.getString(K_PEER_PUB, null) ?: return null
        val v4 = prefs.getString(K_V4, null) ?: return null
        val v6 = prefs.getString(K_V6, null)
        val epHost = prefs.getString(K_EP_HOST, null) ?: "162.159.192.1"
        val epPort = prefs.getInt(K_EP_PORT, 2408)
        return WarpProfile(priv, pub, peerPub, v4, v6, epHost, epPort)
    }

    fun clearCached(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun saveCached(context: Context, p: WarpProfile) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(K_PRIV, p.privateKeyBase64)
            .putString(K_PUB, p.publicKeyBase64)
            .putString(K_PEER_PUB, p.peerPublicKeyBase64)
            .putString(K_V4, p.addressV4)
            .putString(K_V6, p.addressV6)
            .putString(K_EP_HOST, p.endpointHost)
            .putInt(K_EP_PORT, p.endpointPort)
            .apply()
    }

    fun getOrRegister(
        context: Context,
        generateKeypair: () -> Pair<String, String>,
        postReg: ((String) -> String)? = null,
    ): WarpProfile {
        loadCached(context)?.let { return it }
        ProxyLog.i("WARP: registering free device profile (with ECH/split bypass)...")
        val (privB64, pubB64) = generateKeypair()
        val profile = register(privB64, pubB64, postReg = postReg)
        saveCached(context, profile)
        ProxyLog.i("WARP: registered successfully (v4=${profile.addressV4}, ep=${profile.endpointHost}:${profile.endpointPort})")
        return profile
    }

    fun register(
        privateKeyBase64: String,
        publicKeyBase64: String,
        timeoutMs: Int = 10_000,
        postReg: ((String) -> String)? = null,
    ): WarpProfile {
        val installId = randomAlphaNum(22)
        val tos = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        val payloadStr = JSONObject()
            .put("key", publicKeyBase64)
            .put("install_id", installId)
            .put("fcm_token", "$installId:APA91b${randomAlphaNum(134)}")
            .put("tos", tos)
            .put("model", "Android")
            .put("serial_number", randomAlphaNum(16))
            .put("locale", "en_US")
            .put("type", "Android")
            .toString()

        val body = if (postReg != null) {
            postReg(payloadStr)
        } else {
            httpPostJson(API_HOST, API_PATH, payloadStr.toByteArray(Charsets.UTF_8), timeoutMs)
        }
        val root = JSONObject(body)
        val config = root.getJSONObject("config")
        val addrs = config.getJSONObject("interface").getJSONObject("addresses")
        val v4 = addrs.getString("v4")
        val v6 = addrs.optString("v6").takeIf { it.isNotBlank() }
        val peer = config.getJSONArray("peers").getJSONObject(0)
        val peerPub = peer.getString("public_key")
        val epObj = peer.optJSONObject("endpoint")
        val rawEp = epObj?.optString("v4")?.takeIf { it.isNotBlank() }
            ?: epObj?.optString("host")?.takeIf { it.isNotBlank() }
            ?: "162.159.192.1:2408"
        val (epHost, epPort) = try {
            WgConfigParser.parseEndpoint(rawEp)
        } catch (_: Exception) {
            "162.159.192.1" to 2408
        }
        return WarpProfile(
            privateKeyBase64 = privateKeyBase64,
            publicKeyBase64 = publicKeyBase64,
            peerPublicKeyBase64 = peerPub,
            addressV4 = v4,
            addressV6 = v6,
            endpointHost = epHost,
            endpointPort = epPort,
        )
    }

    private fun httpPostJson(host: String, path: String, body: ByteArray, timeoutMs: Int): String {
        val sock = NetPlatform.connect(
            host = host,
            port = 443,
            timeoutMs = timeoutMs,
            bufferSize = 32 * 1024,
            tls = true,
            sni = host,
            verifyHost = true,
        )
        sock.use { s ->
            s.soTimeout = timeoutMs
            val req = "POST $path HTTP/1.0\r\n" +
                "Host: $host\r\n" +
                "Content-Type: application/json\r\n" +
                "CF-Client-Version: $CLIENT_VERSION\r\n" +
                "User-Agent: okhttp/3.12.1\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = s.getOutputStream()
            out.write(req.toByteArray(Charsets.US_ASCII))
            out.write(body)
            out.flush()

            val buf = ByteArrayOutputStream()
            val inp = s.getInputStream()
            val tmp = ByteArray(8192)
            while (true) {
                val n = inp.read(tmp)
                if (n < 0) break
                buf.write(tmp, 0, n)
                if (buf.size() > 1024 * 1024) throw IOException("WARP response too large")
            }
            val text = buf.toString("UTF-8")
            val sep = text.indexOf("\r\n\r\n")
            if (sep < 0) throw IOException("Malformed HTTP response from WARP API")
            val statusLine = text.substring(0, text.indexOf("\r\n").coerceAtLeast(0))
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            val respBody = text.substring(sep + 4)
            if (statusCode !in 200..299) {
                throw IOException("WARP API HTTP $statusCode: ${respBody.take(160)}")
            }
            return respBody
        }
    }

    private fun randomAlphaNum(len: Int): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val rnd = SecureRandom()
        return buildString(len) {
            repeat(len) { append(chars[rnd.nextInt(chars.length)]) }
        }
    }
}
