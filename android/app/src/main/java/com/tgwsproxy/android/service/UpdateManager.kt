package com.tgwsproxy.android.service

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.tgwsproxy.android.BuildConfig
import com.tgwsproxy.android.R
import com.tgwsproxy.android.core.ProxyLog
import com.tgwsproxy.android.core.UpdateChecker
import com.tgwsproxy.android.core.UpdateChecker.ReleaseAsset
import com.tgwsproxy.android.core.UpdateChecker.ReleaseInfo
import com.tgwsproxy.android.core.brief
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

object UpdateManager {
    sealed class State {
        data object Idle : State()
        data object Checking : State()
        data class UpToDate(val currentVersion: String) : State()
        data class Available(val release: ReleaseInfo) : State()
        data class Downloading(
            val release: ReleaseInfo,
            val downloadedBytes: Long,
            val totalBytes: Long,
        ) : State()

        data class ReadyToInstall(val release: ReleaseInfo, val apkFile: File) : State()
        data class Error(val message: String, val release: ReleaseInfo? = null) : State()
    }

    private const val UPDATES_DIR = "updates"
    private const val MAX_REDIRECTS = 5
    private const val API_CONNECT_TIMEOUT_MS = 10_000
    private const val API_READ_TIMEOUT_MS = 15_000
    private const val DL_CONNECT_TIMEOUT_MS = 15_000
    private const val DL_READ_TIMEOUT_MS = 30_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val launchedCheck = AtomicBoolean(false)
    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    @Volatile
    private var pendingInstallAfterPermission: File? = null

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _dismissedVersion = MutableStateFlow<String?>(null)
    val dismissedVersion: StateFlow<String?> = _dismissedVersion.asStateFlow()

    /** Checks GitHub Releases once per app process launch without surfacing offline errors. */
    fun checkOnLaunch(context: Context) {
        if (!launchedCheck.compareAndSet(false, true)) return
        checkForUpdates(context.applicationContext, silent = true)
    }

    fun checkForUpdates(context: Context, silent: Boolean = false) {
        val appCtx = context.applicationContext
        if (_state.value is State.Downloading) return
        if (checkJob?.isActive == true) return

        if (!silent) {
            _dismissedVersion.value = null
            _state.value = State.Checking
        }

        checkJob = scope.launch {
            try {
                val release = fetchLatestRelease()
                val current = BuildConfig.VERSION_NAME
                if (release != null && UpdateChecker.isNewerVersion(release.version, current)) {
                    ProxyLog.i("Update available: v${release.version} (current: $current)")
                    _state.value = State.Available(release)
                } else {
                    if (!silent) {
                        cleanupUpdatesDir(appCtx)
                    }
                    _state.value = State.UpToDate(current)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NoReleasesException) {
                if (silent) {
                    _state.value = State.Idle
                } else {
                    _state.value = State.Error(appCtx.getString(R.string.update_err_no_releases))
                }
            } catch (e: Exception) {
                ProxyLog.w("Update check failed: ${e.brief()}")
                if (silent) {
                    _state.value = State.Idle
                } else {
                    _state.value = State.Error(
                        appCtx.getString(R.string.update_err_check, e.message ?: e.javaClass.simpleName),
                    )
                }
            }
        }
    }

    fun dismissBanner() {
        val version = when (val s = _state.value) {
            is State.Available -> s.release.version
            is State.ReadyToInstall -> s.release.version
            is State.Error -> s.release?.version
            else -> null
        }
        if (version != null) {
            _dismissedVersion.value = version
        }
    }

    fun startDownload(context: Context, release: ReleaseInfo) {
        val appCtx = context.applicationContext
        val asset = release.apkAsset
        if (asset == null) {
            openReleasePage(context, release.htmlUrl)
            return
        }
        if (downloadJob?.isActive == true) return

        _dismissedVersion.value = null
        _state.value = State.Downloading(release, 0L, asset.size)

        downloadJob = scope.launch {
            val dir = File(appCtx.cacheDir, UPDATES_DIR)
            if (!dir.exists() && !dir.mkdirs()) {
                _state.value = State.Error(appCtx.getString(R.string.update_err_storage), release)
                return@launch
            }
            cleanupUpdatesDir(appCtx)

            val safeVer = release.version.replace(Regex("[^0-9A-Za-z._-]"), "_")
            val partFile = File(dir, "update-$safeVer.apk.part")
            val finalFile = File(dir, "update-$safeVer.apk")
            var conn: HttpURLConnection? = null

            try {
                conn = openHttpsWithRedirects(
                    url = asset.downloadUrl,
                    accept = "application/octet-stream",
                    connectTimeoutMs = DL_CONNECT_TIMEOUT_MS,
                    readTimeoutMs = DL_READ_TIMEOUT_MS,
                )
                val code = conn.responseCode
                if (code != HttpURLConnection.HTTP_OK) {
                    throw IOException("HTTP $code")
                }

                val headerLen = conn.contentLengthLong
                val totalBytes = if (headerLen > 0L) headerLen else asset.size
                val digest = MessageDigest.getInstance("SHA-256")
                val header = ByteArray(4)
                var headerRead = 0
                var downloaded = 0L
                var lastEmitMs = 0L

                conn.inputStream.use { inp ->
                    FileOutputStream(partFile).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            ensureActive()
                            val n = inp.read(buf)
                            if (n < 0) break
                            if (headerRead < 4) {
                                val take = minOf(n, 4 - headerRead)
                                System.arraycopy(buf, 0, header, headerRead, take)
                                headerRead += take
                            }
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            downloaded += n

                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 100L) {
                                lastEmitMs = now
                                _state.value = State.Downloading(release, downloaded, totalBytes)
                            }
                        }
                    }
                }

                if (headerRead < 4 || !UpdateChecker.hasApkHeader(header)) {
                    throw IOException(appCtx.getString(R.string.update_err_bad_file))
                }
                if (headerLen > 0L && downloaded != headerLen) {
                    throw IOException(appCtx.getString(R.string.update_err_incomplete))
                }

                val expectedSha = asset.sha256
                if (!expectedSha.isNullOrEmpty()) {
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        throw IOException(appCtx.getString(R.string.update_err_checksum))
                    }
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    throw IOException(appCtx.getString(R.string.update_err_storage))
                }

                ProxyLog.i("Update v${release.version} downloaded (${finalFile.length()} bytes)")
                _state.value = State.ReadyToInstall(release, finalFile)
                launchInstallerOnMain(appCtx, finalFile)
            } catch (e: CancellationException) {
                partFile.delete()
                _state.value = State.Available(release)
                throw e
            } catch (e: Exception) {
                partFile.delete()
                ProxyLog.w("Update download failed: ${e.brief()}")
                _state.value = State.Error(
                    appCtx.getString(R.string.update_err_download, e.message ?: e.javaClass.simpleName),
                    release,
                )
            } finally {
                conn?.disconnect()
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    /** Launches the Android package installer, or requests "Install unknown apps" permission first. */
    fun installApk(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) {
            val release = (_state.value as? State.ReadyToInstall)?.release
            _state.value = State.Error(context.getString(R.string.update_err_bad_file), release)
            return false
        }

        if (!context.packageManager.canRequestPackageInstalls()) {
            pendingInstallAfterPermission = apkFile
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                val release = (_state.value as? State.ReadyToInstall)?.release
                _state.value = State.Error(context.getString(R.string.update_err_install_perm), release)
            }
            return false
        }

        pendingInstallAfterPermission = null
        return try {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            ProxyLog.w("Failed to launch APK installer: ${e.brief()}")
            val release = (_state.value as? State.ReadyToInstall)?.release
            _state.value = State.Error(
                context.getString(R.string.update_err_install, e.message ?: e.javaClass.simpleName),
                release,
            )
            false
        }
    }

    /** Resumes installation if the user just granted "Install unknown apps" and returned to the app. */
    fun onHostResume(context: Context) {
        val pending = pendingInstallAfterPermission ?: return
        if (context.packageManager.canRequestPackageInstalls()) {
            pendingInstallAfterPermission = null
            installApk(context, pending)
        }
    }

    fun openReleasePage(context: Context, url: String = UpdateChecker.RELEASES_PAGE_URL) {
        val safeUrl = if (UpdateChecker.isHttpsUrl(url)) url else UpdateChecker.RELEASES_PAGE_URL
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // No browser available.
        }
    }

    private fun launchInstallerOnMain(appCtx: Context, apkFile: File) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            installApk(appCtx, apkFile)
        }
    }

    private fun cleanupUpdatesDir(context: Context) {
        val dir = File(context.cacheDir, UPDATES_DIR)
        if (!dir.exists()) return
        dir.listFiles()?.forEach { file ->
            try {
                file.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun JSONObject.optStringOrEmpty(key: String): String =
        if (isNull(key)) "" else optString(key, "")

    private class NoReleasesException : IOException("No releases")

    private fun fetchLatestRelease(): ReleaseInfo? {
        val conn = openHttpsWithRedirects(
            url = UpdateChecker.RELEASES_LATEST_API,
            accept = "application/vnd.github+json",
            connectTimeoutMs = API_CONNECT_TIMEOUT_MS,
            readTimeoutMs = API_READ_TIMEOUT_MS,
            extraHeaders = mapOf("X-GitHub-Api-Version" to "2022-11-28"),
        )
        try {
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) throw NoReleasesException()
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            val text = conn.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
            val json = JSONObject(text)
            val tagName = json.optString("tag_name").trim()
            val version = UpdateChecker.normalizeVersion(tagName)
            if (version.isEmpty() || !version.first().isDigit()) {
                throw IOException("Invalid release tag: $tagName")
            }

            val htmlUrl = json.optStringOrEmpty("html_url").takeIf { UpdateChecker.isHttpsUrl(it) }
                ?: UpdateChecker.RELEASES_PAGE_URL
            val notes = json.optStringOrEmpty("body")

            val assetsJson = json.optJSONArray("assets")
            val parsedAssets = ArrayList<ReleaseAsset>()
            if (assetsJson != null) {
                for (i in 0 until assetsJson.length()) {
                    val a = assetsJson.optJSONObject(i) ?: continue
                    val name = a.optStringOrEmpty("name").trim()
                    val url = a.optStringOrEmpty("browser_download_url").trim()
                    if (name.isEmpty() || !UpdateChecker.isHttpsUrl(url)) continue
                    val size = a.optLong("size", -1L)
                    val sha = UpdateChecker.parseSha256Digest(a.optStringOrEmpty("digest"))
                    parsedAssets.add(ReleaseAsset(name = name, downloadUrl = url, size = size, sha256 = sha))
                }
            }

            return ReleaseInfo(
                version = version,
                tagName = tagName,
                htmlUrl = htmlUrl,
                notes = notes,
                apkAsset = UpdateChecker.pickApkAsset(parsedAssets, tagName, version),
            )
        } finally {
            conn.disconnect()
        }
    }

    private fun openHttpsWithRedirects(
        url: String,
        accept: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpURLConnection {
        var currentUrl = url
        repeat(MAX_REDIRECTS + 1) {
            if (!UpdateChecker.isHttpsUrl(currentUrl)) {
                throw IOException("Refusing non-HTTPS URL")
            }
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("User-Agent", "tg-ws-proxy-android/${BuildConfig.VERSION_NAME}")
            conn.setRequestProperty("Accept", accept)
            for ((k, v) in extraHeaders) conn.setRequestProperty(k, v)

            val code = conn.responseCode
            if (code in setOf(
                    HttpURLConnection.HTTP_MOVED_PERM,
                    HttpURLConnection.HTTP_MOVED_TEMP,
                    HttpURLConnection.HTTP_SEE_OTHER,
                    307,
                    308,
                )
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirect without Location")
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Too many redirects")
    }
}
