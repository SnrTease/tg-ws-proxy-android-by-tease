package com.tgwsproxy.android.core

/**
 * Pure Kotlin helpers for GitHub Releases update checks (no Android dependencies
 * so the logic is directly unit-testable on the JVM).
 */
object UpdateChecker {
    const val REPO = "SnrTease/tg-ws-proxy-android-by-tease"
    const val RELEASES_LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/$REPO/releases/latest"

    private val LEADING_DIGITS = Regex("""^\d+""")
    private val SHA256_DIGEST = Regex("""sha256:([0-9a-fA-F]{64})""")

    data class ReleaseAsset(
        val name: String,
        val downloadUrl: String,
        val size: Long = -1L,
        val sha256: String? = null,
    )

    data class ReleaseInfo(
        val version: String,
        val tagName: String,
        val htmlUrl: String,
        val notes: String,
        val apkAsset: ReleaseAsset?,
    )

    fun normalizeVersion(raw: String): String =
        raw.trim().trimStart('v', 'V')

    fun parseVersionTuple(raw: String): List<Int> {
        val cleaned = normalizeVersion(raw)
        if (cleaned.isEmpty()) return emptyList()
        return cleaned.split('.').map { part ->
            LEADING_DIGITS.find(part)?.value?.toIntOrNull() ?: 0
        }
    }

    /** Returns true when [candidate] is strictly newer than [current]. */
    fun isNewerVersion(candidate: String, current: String): Boolean {
        val a = parseVersionTuple(candidate)
        val b = parseVersionTuple(current)
        val len = maxOf(a.size, b.size)
        for (i in 0 until len) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return false
    }

    /** Validates and extracts a lowercase 64-char hex SHA-256 digest from GitHub's asset digest field. */
    fun parseSha256Digest(digest: String?): String? {
        if (digest.isNullOrBlank()) return null
        return SHA256_DIGEST.matchEntire(digest.trim())?.groupValues?.get(1)?.lowercase()
    }

    /** Keeps only HTTPS URLs to prevent accidental downgrade or arbitrary scheme launches. */
    fun isHttpsUrl(url: String?): Boolean =
        !url.isNullOrBlank() && url.startsWith("https://", ignoreCase = true)

    /**
     * Picks the best APK asset from a GitHub Release.
     * Supports names like `v1.2.2.apk`, `tg-ws-proxy-android-by-tease-v1.2.2.apk`, or any release `.apk`.
     */
    fun pickApkAsset(assets: List<ReleaseAsset>, tagName: String, version: String): ReleaseAsset? {
        val apks = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) && isHttpsUrl(it.downloadUrl)
        }
        if (apks.isEmpty()) return null

        val normVer = normalizeVersion(version)
        val exactNames = buildSet {
            add("v$normVer.apk".lowercase())
            add("$normVer.apk".lowercase())
            if (tagName.isNotBlank()) add("${tagName.trim()}.apk".lowercase())
            add("tg-ws-proxy-android-by-tease-v$normVer.apk".lowercase())
        }

        // 1. Prefer exact filename match (e.g. v1.2.2.apk or tg-ws-proxy-android-by-tease-v1.2.2.apk).
        apks.firstOrNull { it.name.lowercase() in exactNames }?.let { return it }

        // 2. Prefer non-debug APKs containing the version string.
        val nonDebug = apks.filter { !it.name.contains("debug", ignoreCase = true) }
        nonDebug.firstOrNull { normVer.isNotEmpty() && it.name.contains(normVer, ignoreCase = true) }
            ?.let { return it }

        // 3. Any non-debug APK, then fallback to first APK.
        return nonDebug.firstOrNull() ?: apks.first()
    }

    /** Checks the standard ZIP local file header (`PK\x03\x04`) expected for an APK file. */
    fun hasApkHeader(header: ByteArray): Boolean =
        header.size >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()

    /** Extracts a short preview of release notes for the banner card. */
    fun formatNotesPreview(body: String?, maxLines: Int = 3, maxChars: Int = 220): String {
        if (body.isNullOrBlank()) return ""
        val lines = body.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("---") }
            .take(maxLines)
            .toList()
        if (lines.isEmpty()) return ""
        val joined = lines.joinToString("\n")
        return if (joined.length > maxChars) joined.take(maxChars).trimEnd() + "…" else joined
    }
}
