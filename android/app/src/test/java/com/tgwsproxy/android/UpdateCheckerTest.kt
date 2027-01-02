package com.tgwsproxy.android

import com.tgwsproxy.android.core.UpdateChecker
import com.tgwsproxy.android.core.UpdateChecker.ReleaseAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun comparesVersionsCorrectly() {
        assertTrue(UpdateChecker.isNewerVersion("v1.2.2", "1.2.1"))
        assertTrue(UpdateChecker.isNewerVersion("1.3", "1.2.9"))
        assertTrue(UpdateChecker.isNewerVersion("v2.0.0", "1.99.99"))
        assertTrue(UpdateChecker.isNewerVersion("1.2.1.1", "1.2.1"))
        assertFalse(UpdateChecker.isNewerVersion("v1.2.1", "1.2.1"))
        assertFalse(UpdateChecker.isNewerVersion("1.2", "1.2.0"))
        assertFalse(UpdateChecker.isNewerVersion("v1.2.0", "1.2.1"))
        assertFalse(UpdateChecker.isNewerVersion("", "1.2.1"))
    }

    @Test
    fun picksBestApkAsset() {
        val base = "https://github.com/SnrTease/tg-ws-proxy-android-by-tease/releases/download/v1.2.2"
        val assets = listOf(
            ReleaseAsset("checksums.txt", "$base/checksums.txt"),
            ReleaseAsset("app-debug.apk", "$base/app-debug.apk"),
            ReleaseAsset("v1.2.2.apk", "$base/v1.2.2.apk"),
        )
        assertEquals("v1.2.2.apk", UpdateChecker.pickApkAsset(assets, "v1.2.2", "1.2.2")?.name)

        val prefixedAssets = listOf(
            ReleaseAsset("tg-ws-proxy-android-by-tease-v1.2.2-debug.apk", "$base/debug.apk"),
            ReleaseAsset("tg-ws-proxy-android-by-tease-v1.2.2.apk", "$base/release.apk"),
        )
        assertEquals(
            "tg-ws-proxy-android-by-tease-v1.2.2.apk",
            UpdateChecker.pickApkAsset(prefixedAssets, "v1.2.2", "1.2.2")?.name,
        )

        val customNamed = listOf(
            ReleaseAsset("release-debug.apk", "$base/release-debug.apk"),
            ReleaseAsset("tg-ws-proxy-release.apk", "$base/tg-ws-proxy-release.apk"),
        )
        assertEquals(
            "tg-ws-proxy-release.apk",
            UpdateChecker.pickApkAsset(customNamed, "v1.2.2", "1.2.2")?.name,
        )

        val insecure = listOf(ReleaseAsset("v1.2.2.apk", "http://example.com/v1.2.2.apk"))
        assertNull(UpdateChecker.pickApkAsset(insecure, "v1.2.2", "1.2.2"))
    }

    @Test
    fun parsesSha256Digest() {
        val hex = "a".repeat(64)
        assertEquals(hex, UpdateChecker.parseSha256Digest("sha256:${hex.uppercase()}"))
        assertNull(UpdateChecker.parseSha256Digest("null"))
        assertNull(UpdateChecker.parseSha256Digest("md5:$hex"))
        assertNull(UpdateChecker.parseSha256Digest("sha256:short"))
        assertNull(UpdateChecker.parseSha256Digest(null))
    }

    @Test
    fun checksApkZipHeader() {
        assertTrue(UpdateChecker.hasApkHeader(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14)))
        assertFalse(UpdateChecker.hasApkHeader(byteArrayOf(0x3C, 0x21, 0x44, 0x4F)))
        assertFalse(UpdateChecker.hasApkHeader(byteArrayOf(0x50, 0x4B)))
    }

    @Test
    fun formatsNotesPreview() {
        val body = "\n---\n- Fixed crash\n- Faster connect\n- Better UI\n- Extra line\n"
        assertEquals("- Fixed crash\n- Faster connect\n- Better UI", UpdateChecker.formatNotesPreview(body))
        assertEquals("", UpdateChecker.formatNotesPreview(null))
    }
}
