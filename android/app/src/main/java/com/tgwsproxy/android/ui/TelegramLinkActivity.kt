package com.tgwsproxy.android.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import com.tgwsproxy.android.R
import com.tgwsproxy.android.core.ProxyLog
import com.tgwsproxy.android.links.TelegramLinkConverter
import com.tgwsproxy.android.service.CallsVpnService

/**
 * Transparent intent handler that rewrites `t.me`, `telegram.me`, and
 * `telegram.dog` links directly into `tg://` deep links and launches Telegram,
 * avoiding the blocked HTTPS frontend even when Calls VPN is off.
 */
class TelegramLinkActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val raw = intent?.dataString
        if (!raw.isNullOrBlank()) {
            val tgUri = TelegramLinkConverter.toTgUri(raw)
            if (tgUri != null && launchInTelegram(tgUri)) {
                ProxyLog.i("Link opened in Telegram: $raw -> $tgUri")
            } else {
                ProxyLog.w("Link fallback (tgUri=${tgUri ?: "null"}): $raw")
                openOriginalOutsideSelf(raw, skipTelegram = tgUri != null)
            }
        }
        finish()
    }

    private fun launchInTelegram(tgUri: String): Boolean {
        val parsed = try {
            Uri.parse(tgUri)
        } catch (e: Exception) {
            ProxyLog.w("Invalid rewritten tg URI: $tgUri (${e.message})")
            return false
        }
        for (pkg in CallsVpnService.TELEGRAM_PACKAGES) {
            val tgIntent = Intent(Intent.ACTION_VIEW, parsed).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            try {
                startActivity(tgIntent)
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (e: Exception) {
                ProxyLog.w("Failed to open $pkg for $tgUri: ${e.message}")
            }
        }
        // Fallback: let any installed Telegram-compatible app handle tg://
        return try {
            startActivity(
                Intent(Intent.ACTION_VIEW, parsed).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                },
            )
            true
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.toast_no_telegram), Toast.LENGTH_SHORT).show()
            false
        }
    }

    private fun openOriginalOutsideSelf(rawUrl: String, skipTelegram: Boolean) {
        val parsed = try {
            Uri.parse(rawUrl)
        } catch (_: Exception) {
            return
        }
        val viewIntent = Intent(Intent.ACTION_VIEW, parsed).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val excluded = if (skipTelegram) CallsVpnService.TELEGRAM_PACKAGES.toSet() + packageName else setOf(packageName)
        val candidate = packageManager.queryIntentActivities(viewIntent, PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { it.activityInfo?.packageName }
            .firstOrNull { it !in excluded }
            ?: packageManager.queryIntentActivities(viewIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .firstOrNull { it !in excluded }
        if (candidate != null) {
            try {
                viewIntent.setPackage(candidate)
                startActivity(viewIntent)
            } catch (_: ActivityNotFoundException) {
            }
        }
    }
}
