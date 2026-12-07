package com.tgwsproxy.android.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.tgwsproxy.android.R
import com.tgwsproxy.android.data.SettingsRepository
import com.tgwsproxy.android.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach

/** Starts the proxy after boot when "start on device boot" is enabled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON"
        ) return
        if (SettingsRepository.get(context).current.autostart) {
            try {
                ProxyService.start(context)
            } catch (_: Exception) {
            }
        }
    }
}

/** Quick Settings tile to toggle the proxy. */
class ProxyTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        scope?.cancel()
        scope = CoroutineScope(Job() + Dispatchers.Main.immediate).also { sc ->
            ProxyState.status.onEach { render(it) }.launchIn(sc)
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    private fun render(status: ProxyState.Status) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.app_name)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_notification)
        tile.state = when (status) {
            is ProxyState.Status.Running, ProxyState.Status.Starting -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when (status) {
                is ProxyState.Status.Running -> "${status.host}:${status.port}"
                ProxyState.Status.Starting -> getString(R.string.status_starting)
                is ProxyState.Status.Failed -> getString(R.string.status_error)
                ProxyState.Status.Stopped -> null
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (ProxyState.isActive) {
            ProxyService.stop(this)
            return
        }
        try {
            ProxyService.start(this)
        } catch (_: Exception) {
            // Background FGS start not allowed on this device/version: open the app instead.
            openApp()
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE),
            )
        } else {
            startActivityAndCollapse(intent)
        }
    }
}
