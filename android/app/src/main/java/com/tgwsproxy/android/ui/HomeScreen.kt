package com.tgwsproxy.android.ui

import android.app.Activity
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tgwsproxy.android.BuildConfig
import com.tgwsproxy.android.R
import com.tgwsproxy.android.core.ProxyConfig
import com.tgwsproxy.android.core.Stats
import com.tgwsproxy.android.core.UpdateChecker
import com.tgwsproxy.android.core.humanBytes
import com.tgwsproxy.android.data.AppSettings
import com.tgwsproxy.android.data.ProxyStrategy
import com.tgwsproxy.android.data.SettingsRepository
import com.tgwsproxy.android.service.CallsVpnService
import com.tgwsproxy.android.service.ExternalVpnMonitor
import com.tgwsproxy.android.service.ProxyService
import com.tgwsproxy.android.service.ProxyState
import com.tgwsproxy.android.service.UpdateManager
import com.tgwsproxy.android.vpn.CallsVpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// POST_NOTIFICATIONS is only requested when needsNotifPermission (API 33+) is true.
@SuppressLint("InlinedApi")
@Composable
fun HomeScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val repo = remember { SettingsRepository.get(ctx) }
    val settings by repo.settings.collectAsStateWithLifecycle()
    val status by ProxyState.status.collectAsStateWithLifecycle()
    val stats by ProxyState.stats.collectAsStateWithLifecycle()
    val vpnStatus by CallsVpnState.status.collectAsStateWithLifecycle()
    val extVpn by ExternalVpnMonitor.state.collectAsStateWithLifecycle()
    val updateState by UpdateManager.state.collectAsStateWithLifecycle()
    val dismissedVersion by UpdateManager.dismissedVersion.collectAsStateWithLifecycle()

    var resumeTick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumeTick++ }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { resumeTick++ }
    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            CallsVpnService.start(ctx)
        } else {
            CallsVpnState.setStatus(CallsVpnState.Status.Failed(CallsVpnState.FailReason.PERMISSION_DENIED))
        }
    }
    val needsNotifPermission = remember(resumeTick) {
        Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    }
    val batteryOptimized = remember(resumeTick) { !isIgnoringBatteryOptimizations(ctx) }
    val tgLinksEnabled = remember(resumeTick) { isTelegramLinkHandlingEnabled(ctx) }

    // Link host may need a (tiny) network lookup for 0.0.0.0, so compute it off the main thread.
    val linkHost by produceState(initialValue = settings.host, settings.host) {
        value = withContext(Dispatchers.IO) { ProxyConfig.linkHost(settings.host) }
    }
    val link = (status as? ProxyState.Status.Running)?.link ?: linkFor(settings, linkHost)
    val active = status is ProxyState.Status.Running || status is ProxyState.Status.Starting

    Column(
        modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        UpdateBanner(
            state = updateState,
            dismissedVersion = dismissedVersion,
            onUpdate = { release -> UpdateManager.startDownload(ctx, release) },
            onInstall = { apkFile -> UpdateManager.installApk(ctx, apkFile) },
            onCancel = { UpdateManager.cancelDownload() },
            onOpenGitHub = { url -> UpdateManager.openReleasePage(ctx, url) },
            onDismiss = { UpdateManager.dismissBanner() },
        )

        StatusCard(status)

        if (extVpn.externalVpnActive) {
            ExternalVpnBanner(
                state = extVpn,
                onToggleBypass = { enabled ->
                    repo.update(settings.copy(bypassExternalVpn = enabled))
                    ExternalVpnMonitor.setBypassEnabled(enabled)
                },
            )
        }

        CallsVpnCard(
            status = vpnStatus,
            telegramWebEnabled = settings.callsVpnTelegramWeb,
            tgLinksEnabled = tgLinksEnabled,
            onToggleTelegramWeb = { enabled ->
                repo.update(settings.copy(callsVpnTelegramWeb = enabled))
                CallsVpnService.restartIfRunning(ctx)
            },
            onOpenLinksSettings = { openAppLinksSettings(ctx) },
            onStart = {
                if (needsNotifPermission) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                val prepare = VpnService.prepare(ctx)
                if (prepare != null) {
                    vpnLauncher.launch(prepare)
                } else {
                    CallsVpnService.start(ctx)
                }
            },
            onStop = { CallsVpnService.stop(ctx) },
        )

        StrategyCard(
            currentStrategy = settings.strategy,
            onSelect = { strat ->
                val newSettings = settings.withStrategy(strat)
                repo.update(newSettings)
                ProxyService.restartIfRunning(ctx)
                Toast.makeText(
                    ctx,
                    ctx.getString(R.string.toast_strategy_switched, strategyTitle(ctx, strat)),
                    Toast.LENGTH_SHORT,
                ).show()
            },
        )

        if (active) {
            OutlinedButton(
                onClick = { ProxyService.stop(ctx) },
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Icon(Icons.Filled.Close, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.btn_stop))
            }
        } else {
            Button(
                onClick = {
                    if (needsNotifPermission) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    ProxyService.start(ctx)
                },
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.btn_start))
            }
        }

        FilledTonalButton(onClick = { openInTelegram(ctx, link) }, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.btn_open_telegram))
        }
        OutlinedButton(
            onClick = { copyToClipboard(ctx, link, R.string.toast_link_copied) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.btn_copy_link))
        }

        if (needsNotifPermission) {
            HintCard(
                text = stringResource(R.string.notif_perm_text),
                action = stringResource(R.string.notif_perm_button),
            ) { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }

        if (batteryOptimized) {
            HintCard(
                title = stringResource(R.string.battery_title),
                text = stringResource(R.string.battery_text),
                action = stringResource(R.string.battery_button),
            ) { requestIgnoreBatteryOptimizations(ctx) }
        }

        if (status is ProxyState.Status.Running || stats.total > 0) {
            StatsCard(stats)
        }

        HowToCard(settings, linkHost)

        Text(
            stringResource(R.string.how_media_tip),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(R.string.how_calls_tip),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun linkFor(s: AppSettings, linkHost: String) =
    "tg://proxy?server=$linkHost&port=${s.port}&secret=dd${s.secret.lowercase()}"

@Composable
private fun UpdateBanner(
    state: UpdateManager.State,
    dismissedVersion: String?,
    onUpdate: (UpdateChecker.ReleaseInfo) -> Unit,
    onInstall: (java.io.File) -> Unit,
    onCancel: () -> Unit,
    onOpenGitHub: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    when (state) {
        is UpdateManager.State.Available -> {
            val r = state.release
            if (dismissedVersion == r.version) return
            val notes = remember(r.notes) { UpdateChecker.formatNotesPreview(r.notes) }
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.update_available_title, r.version),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(R.string.update_btn_dismiss),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Text(
                        stringResource(R.string.update_version_change, BuildConfig.VERSION_NAME, r.version),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (notes.isNotEmpty()) {
                        Text(notes, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = { onUpdate(r) }) {
                            Text(stringResource(R.string.update_btn_update))
                        }
                        TextButton(onClick = { onOpenGitHub(r.htmlUrl) }) {
                            Text(stringResource(R.string.update_btn_github))
                        }
                    }
                }
            }
        }

        is UpdateManager.State.Downloading -> {
            val r = state.release
            val hasTotal = state.totalBytes > 0L
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(R.string.update_downloading_title, r.version),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (hasTotal) {
                        LinearProgressIndicator(
                            progress = { (state.downloadedBytes.toFloat() / state.totalBytes.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "${humanBytes(state.downloadedBytes)} / ${humanBytes(state.totalBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(
                            humanBytes(state.downloadedBytes),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.End)) {
                        Text(stringResource(R.string.update_btn_cancel))
                    }
                }
            }
        }

        is UpdateManager.State.ReadyToInstall -> {
            val r = state.release
            if (dismissedVersion == r.version) return
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.update_ready_title, r.version),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(R.string.update_btn_dismiss),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    Text(
                        stringResource(R.string.update_ready_text),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onInstall(state.apkFile) }) {
                            Text(stringResource(R.string.update_btn_install))
                        }
                        TextButton(onClick = { onOpenGitHub(r.htmlUrl) }) {
                            Text(stringResource(R.string.update_btn_github))
                        }
                    }
                }
            }
        }

        is UpdateManager.State.Error -> {
            val r = state.release ?: return
            if (dismissedVersion == r.version) return
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.update_error_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                            Icon(
                                Icons.Filled.Close,
                                contentDescription = stringResource(R.string.update_btn_dismiss),
                                modifier = Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                    Text(
                        state.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onUpdate(r) }) {
                            Text(stringResource(R.string.update_btn_retry))
                        }
                        TextButton(onClick = { onOpenGitHub(r.htmlUrl) }) {
                            Text(stringResource(R.string.update_btn_github))
                        }
                    }
                }
            }
        }

        else -> Unit
    }
}

@Composable
private fun StatusCard(status: ProxyState.Status) {
    val (color, title) = when (status) {
        is ProxyState.Status.Running -> Color(0xFF2E9E5B) to stringResource(R.string.status_running)
        ProxyState.Status.Starting -> Color(0xFFE0A100) to stringResource(R.string.status_starting)
        is ProxyState.Status.Failed -> MaterialTheme.colorScheme.error to stringResource(R.string.status_error)
        ProxyState.Status.Stopped -> MaterialTheme.colorScheme.outline to stringResource(R.string.status_stopped)
    }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                when (status) {
                    is ProxyState.Status.Running -> Text(
                        stringResource(R.string.status_listening, "${status.host}:${status.port}"),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    is ProxyState.Status.Failed -> Text(
                        failMessage(status),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun ExternalVpnBanner(
    state: ExternalVpnMonitor.State,
    onToggleBypass: (Boolean) -> Unit,
) {
    val message = when (state.bypassStatus) {
        ExternalVpnMonitor.BypassStatus.BYPASS_ACTIVE ->
            stringResource(R.string.ext_vpn_bypass_active, state.underlyingLabel.ifBlank { "Wi-Fi/LTE" })
        ExternalVpnMonitor.BypassStatus.BLOCKED_BY_VPN ->
            stringResource(R.string.ext_vpn_bypass_blocked)
        ExternalVpnMonitor.BypassStatus.NO_UNDERLYING_NETWORK ->
            stringResource(R.string.ext_vpn_bypass_no_net)
        ExternalVpnMonitor.BypassStatus.OFF ->
            stringResource(R.string.ext_vpn_bypass_off)
    }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                stringResource(R.string.ext_vpn_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(message, style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    stringResource(R.string.label_bypass_ext_vpn),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = state.bypassEnabled, onCheckedChange = onToggleBypass)
            }
            Text(
                stringResource(R.string.ext_vpn_calls_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f),
            )
        }
    }
}

@Composable
private fun CallsVpnCard(
    status: CallsVpnState.Status,
    telegramWebEnabled: Boolean,
    tgLinksEnabled: Boolean?,
    onToggleTelegramWeb: (Boolean) -> Unit,
    onOpenLinksSettings: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
) {
    val active = status is CallsVpnState.Status.Starting || status is CallsVpnState.Status.Running
    val (color, detail) = when (status) {
        is CallsVpnState.Status.Running -> {
            if (status.handshakeOk) {
                Color(0xFF2E9E5B) to stringResource(
                    R.string.calls_vpn_connected,
                    status.endpoint,
                    humanBytes(status.txBytes),
                    humanBytes(status.rxBytes),
                )
            } else {
                Color(0xFFE0A100) to stringResource(R.string.calls_vpn_handshaking, status.endpoint)
            }
        }
        CallsVpnState.Status.Starting -> Color(0xFFE0A100) to stringResource(R.string.calls_vpn_starting)
        is CallsVpnState.Status.Failed -> MaterialTheme.colorScheme.error to callsVpnFailMessage(status)
        CallsVpnState.Status.Stopped -> MaterialTheme.colorScheme.outline to stringResource(R.string.calls_vpn_stopped)
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(12.dp)
                        .clip(CircleShape)
                        .background(color),
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.calls_vpn_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (status is CallsVpnState.Status.Failed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            Text(
                stringResource(R.string.calls_vpn_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (active) {
                OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.calls_vpn_btn_disable))
                }
            } else {
                FilledTonalButton(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.calls_vpn_btn_enable))
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(R.string.calls_vpn_tg_web_label),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Switch(checked = telegramWebEnabled, onCheckedChange = onToggleTelegramWeb)
            }
            if (tgLinksEnabled != null) {
                Text(
                    stringResource(
                        if (tgLinksEnabled) R.string.tg_links_status_on else R.string.tg_links_status_off,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (tgLinksEnabled) Color(0xFF2E9E5B) else Color(0xFFC98A00),
                )
            }
            TextButton(
                onClick = onOpenLinksSettings,
                modifier = Modifier.align(Alignment.End),
            ) {
                Text(stringResource(R.string.btn_open_links_settings))
            }
            Text(
                stringResource(R.string.calls_vpn_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun callsVpnFailMessage(f: CallsVpnState.Status.Failed): String = when (f.reason) {
    CallsVpnState.FailReason.PERMISSION_DENIED -> stringResource(R.string.calls_vpn_err_permission)
    CallsVpnState.FailReason.NO_TELEGRAM_APP -> stringResource(R.string.calls_vpn_err_no_tg)
    CallsVpnState.FailReason.BAD_CONFIG -> stringResource(R.string.calls_vpn_err_bad_conf, f.detail)
    CallsVpnState.FailReason.WARP_REGISTER_FAILED -> stringResource(R.string.calls_vpn_err_warp, f.detail)
    CallsVpnState.FailReason.HANDSHAKE_FAILED -> stringResource(R.string.calls_vpn_err_other, f.detail)
    CallsVpnState.FailReason.OTHER -> stringResource(R.string.calls_vpn_err_other, f.detail)
}

@Composable
private fun failMessage(f: ProxyState.Status.Failed): String = when (f.reason) {
    ProxyState.FailReason.PORT_BUSY -> stringResource(R.string.err_port_busy)
    ProxyState.FailReason.PERMISSION -> stringResource(R.string.err_permission)
    ProxyState.FailReason.BAD_ADDRESS -> stringResource(R.string.err_bad_address)
    ProxyState.FailReason.CONFIG -> stringResource(R.string.err_config, f.detail)
    ProxyState.FailReason.OTHER -> stringResource(R.string.err_other, f.detail)
}

@Composable
private fun HintCard(title: String? = null, text: String, action: String, onAction: () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleSmall)
            Text(text, style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onAction, modifier = Modifier.align(Alignment.End)) { Text(action) }
        }
    }
}

@Composable
private fun StatsCard(s: Stats.Snapshot) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.stats_title), style = MaterialTheme.typography.titleSmall)
            StatRow(stringResource(R.string.stat_active), s.active.toString())
            StatRow(stringResource(R.string.stat_total), s.total.toString())
            StatRow(stringResource(R.string.stat_ws), s.ws.toString())
            StatRow(stringResource(R.string.stat_cf), s.cfproxy.toString())
            StatRow(stringResource(R.string.stat_tcp), s.tcpFallback.toString())
            StatRow(stringResource(R.string.stat_bad), s.bad.toString())
            val pool = s.poolHits + s.poolMisses
            StatRow(stringResource(R.string.stat_pool), if (pool > 0) "${s.poolHits}/$pool" else "—")
            StatRow(stringResource(R.string.stat_traffic), "${humanBytes(s.bytesUp)} / ${humanBytes(s.bytesDown)}")
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun HowToCard(s: AppSettings, linkHost: String) {
    val ctx = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.how_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.how_auto), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.how_manual), style = MaterialTheme.typography.bodyMedium)
            // No SelectionContainer here: it grabs initial focus and scrolls the screen on launch.
            MonoRow(stringResource(R.string.label_server), linkHost)
            MonoRow(stringResource(R.string.label_port), s.port.toString())
            MonoRow(stringResource(R.string.label_secret), "dd${s.secret.lowercase()}")
            TextButton(
                onClick = { copyToClipboard(ctx, "dd${s.secret.lowercase()}") },
                colors = ButtonDefaults.textButtonColors(),
                modifier = Modifier.align(Alignment.End),
            ) { Text(stringResource(R.string.btn_copy) + " " + stringResource(R.string.label_secret).lowercase()) }
        }
    }
}

@Composable
private fun MonoRow(label: String, value: String) {
    Row {
        Text("$label: ", style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
    }
}

private fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
    val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(ctx.packageName)
}

@SuppressLint("BatteryLife")
private fun requestIgnoreBatteryOptimizations(ctx: Context) {
    try {
        ctx.startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")),
        )
    } catch (_: Exception) {
        try {
            ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Exception) {
        }
    }
}

private fun isTelegramLinkHandlingEnabled(ctx: Context): Boolean? {
    if (Build.VERSION.SDK_INT < 31) return null
    return try {
        val dvm = ctx.getSystemService(android.content.pm.verify.domain.DomainVerificationManager::class.java)
            ?: return null
        val state = dvm.getDomainVerificationUserState(ctx.packageName) ?: return null
        if (!state.isLinkHandlingAllowed) return false
        val tMeState = state.hostToStateMap["t.me"] ?: return false
        tMeState == android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_SELECTED ||
            tMeState == android.content.pm.verify.domain.DomainVerificationUserState.DOMAIN_STATE_VERIFIED
    } catch (_: Exception) {
        null
    }
}

fun openAppLinksSettings(ctx: Context) {
    val intent = if (Build.VERSION.SDK_INT >= 31) {
        Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, Uri.parse("package:${ctx.packageName}"))
    } else {
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))
    }
    try {
        ctx.startActivity(intent)
    } catch (_: Exception) {
        try {
            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
        } catch (_: Exception) {
        }
    }
}

@Composable
private fun StrategyCard(
    currentStrategy: String,
    onSelect: (ProxyStrategy) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.strategy_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                stringResource(R.string.strategy_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))

            val strategies = listOf(
                ProxyStrategy.CLOUDFLARE_HTTP,
                ProxyStrategy.DIRECT_DC,
                ProxyStrategy.HYBRID,
                ProxyStrategy.CLOUDFLARE_TLS,
            )

            for (strat in strategies) {
                val selected = currentStrategy == strat.id
                val (title, desc) = strategyInfo(strat)
                Surface(
                    onClick = { onSelect(strat) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                    border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selected,
                            onClick = { onSelect(strat) },
                            modifier = Modifier.size(24.dp),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                title,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                desc,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun strategyInfo(strat: ProxyStrategy): Pair<String, String> = when (strat) {
    ProxyStrategy.CLOUDFLARE_HTTP -> stringResource(R.string.strategy_cf_http) to stringResource(R.string.strategy_cf_http_desc)
    ProxyStrategy.DIRECT_DC -> stringResource(R.string.strategy_direct) to stringResource(R.string.strategy_direct_desc)
    ProxyStrategy.HYBRID -> stringResource(R.string.strategy_hybrid) to stringResource(R.string.strategy_hybrid_desc)
    ProxyStrategy.CLOUDFLARE_TLS -> stringResource(R.string.strategy_cf_tls) to stringResource(R.string.strategy_cf_tls_desc)
    ProxyStrategy.CUSTOM -> stringResource(R.string.strategy_custom) to stringResource(R.string.strategy_custom_desc)
}

private fun strategyTitle(ctx: Context, strat: ProxyStrategy): String = when (strat) {
    ProxyStrategy.CLOUDFLARE_HTTP -> ctx.getString(R.string.strategy_cf_http)
    ProxyStrategy.DIRECT_DC -> ctx.getString(R.string.strategy_direct)
    ProxyStrategy.HYBRID -> ctx.getString(R.string.strategy_hybrid)
    ProxyStrategy.CLOUDFLARE_TLS -> ctx.getString(R.string.strategy_cf_tls)
    ProxyStrategy.CUSTOM -> ctx.getString(R.string.strategy_custom)
}
