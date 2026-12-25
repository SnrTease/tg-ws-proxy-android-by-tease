package com.tgwsproxy.android.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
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
                ProxyLog.d { "Rewrote $raw -> $tgUri" }
            } else {
                openOriginalOutsideSelf(raw)
            }
        }
        finish()
    }

    private fun launchInTelegram(tgUri: String): Boolean {
        val parsed = Uri.parse(tgUri)
        for (pkg in CallsVpnService.TELEGRAM_PACKAGES) {
            val tgIntent = Intent(Intent.ACTION_VIEW, parsed).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            try {
                startActivity(tgIntent)
                return true
            } catch (_: ActivityNotFoundException) {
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

    private fun openOriginalOutsideSelf(rawUrl: String) {
        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(rawUrl)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val candidates = packageManager.queryIntentActivities(viewIntent, 0)
            .mapNotNull { it.activityInfo?.packageName }
            .firstOrNull { it != packageName }
        if (candidates != null) {
            try {
                viewIntent.setPackage(candidates)
                startActivity(viewIntent)
            } catch (_: ActivityNotFoundException) {
            }
        }
    }
}
