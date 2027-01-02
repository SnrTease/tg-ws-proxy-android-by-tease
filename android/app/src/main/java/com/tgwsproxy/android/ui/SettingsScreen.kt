package com.tgwsproxy.android.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tgwsproxy.android.BuildConfig
import com.tgwsproxy.android.R
import com.tgwsproxy.android.core.CfDomains
import com.tgwsproxy.android.core.ConfigParsing
import com.tgwsproxy.android.core.Connectivity
import com.tgwsproxy.android.core.ConnectivityResults
import com.tgwsproxy.android.core.UpdateChecker
import com.tgwsproxy.android.core.humanBytes
import com.tgwsproxy.android.data.AppSettings
import com.tgwsproxy.android.data.ProxyStrategy
import com.tgwsproxy.android.data.SettingsError
import com.tgwsproxy.android.data.SettingsRepository
import com.tgwsproxy.android.data.validate
import com.tgwsproxy.android.service.CallsVpnService
import com.tgwsproxy.android.service.ExternalVpnMonitor
import com.tgwsproxy.android.service.ProxyService
import com.tgwsproxy.android.service.ProxyState
import com.tgwsproxy.android.service.UpdateManager
import com.tgwsproxy.android.vpn.WarpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Editable copy of [AppSettings]; numbers are kept as text until saved. */
private class FormState(s: AppSettings) {
    var strategy by mutableStateOf(s.strategy)
    var host by mutableStateOf(s.host)
    var port by mutableStateOf(s.port.toString())
    var secret by mutableStateOf(s.secret)
    var dcIp by mutableStateOf(s.dcIp.joinToString("\n"))
    var cfproxy by mutableStateOf(s.cfproxy)
    var cfUserEnabled by mutableStateOf(s.cfproxyUserDomainEnabled)
    var cfUserDomains by mutableStateOf(s.cfproxyUserDomains.joinToString(", "))
    var cfWorkerEnabled by mutableStateOf(s.cfproxyWorkerEnabled)
    var cfWorkerDomains by mutableStateOf(s.cfproxyWorkerDomains.joinToString(", "))
    var noSecure by mutableStateOf(s.noSecure)
    var poolSize by mutableStateOf(s.poolSize.toString())
    var bufKb by mutableStateOf(s.bufKb.toString())
    var forceTestDc by mutableStateOf(s.forceTestDc)
    var verbose by mutableStateOf(s.verbose)
    var logMaxMb by mutableStateOf(s.logMaxMb.toString())
    var autostart by mutableStateOf(s.autostart)
    var wakeLock by mutableStateOf(s.wakeLock)
    var callsVpnMode by mutableStateOf(s.callsVpnMode)
    var callsVpnCustomConf by mutableStateOf(s.callsVpnCustomConf)
    var callsVpnTelegramWeb by mutableStateOf(s.callsVpnTelegramWeb)
    var bypassExternalVpn by mutableStateOf(s.bypassExternalVpn)

    fun applyStrategy(strat: ProxyStrategy) {
        val s = toSettings().withStrategy(strat)
        strategy = s.strategy
        cfproxy = s.cfproxy
        noSecure = s.noSecure
        dcIp = s.dcIp.joinToString("\n")
        poolSize = s.poolSize.toString()
    }

    fun toSettings(): AppSettings = AppSettings(
        strategy = strategy,
        host = host.trim(),
        port = port.trim().toIntOrNull() ?: -1,
        secret = secret.trim().lowercase(),
        dcIp = SettingsRepository.splitLines(dcIp),
        poolSize = poolSize.trim().toIntOrNull() ?: -1,
        bufKb = bufKb.trim().toIntOrNull() ?: -1,
        cfproxy = cfproxy,
        cfproxyUserDomainEnabled = cfUserEnabled,
        cfproxyUserDomains = ConfigParsing.coerceDomainList(cfUserDomains),
        cfproxyWorkerEnabled = cfWorkerEnabled,
        cfproxyWorkerDomains = ConfigParsing.coerceDomainList(cfWorkerDomains),
        noSecure = noSecure,
        forceTestDc = forceTestDc,
        verbose = verbose,
        logMaxMb = logMaxMb.trim().toIntOrNull() ?: -1,
        autostart = autostart,
        wakeLock = wakeLock,
        callsVpnMode = callsVpnMode,
        callsVpnCustomConf = callsVpnCustomConf,
        callsVpnTelegramWeb = callsVpnTelegramWeb,
        bypassExternalVpn = bypassExternalVpn,
    )
}

@Composable
fun SettingsScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val repo = remember { SettingsRepository.get(ctx) }
    val saved by repo.settings.collectAsStateWithLifecycle()
    val form = remember(saved) { FormState(saved) }
    var error by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testLines by remember { mutableStateOf<List<String>?>(null) }
    val scope = rememberCoroutineScope()

    fun runTest(block: suspend () -> List<String>) {
        if (testing) return
        testing = true
        scope.launch {
            testLines = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                listOf(e.toString())
            }
            testing = false
        }
    }

    Box(modifier.fillMaxSize()) {
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Section(stringResource(R.string.strategy_title))
            Tip(stringResource(R.string.strategy_subtitle))
            StrategyChips(
                currentStrategy = form.strategy,
                onSelect = { form.applyStrategy(it) },
            )

            Section(stringResource(R.string.section_mtproto))
            Field(form.host, { form.host = it }, stringResource(R.string.label_host), stringResource(R.string.tip_host))
            Field(
                form.port, { form.port = it.filter(Char::isDigit) }, stringResource(R.string.label_port),
                stringResource(R.string.tip_port), keyboard = KeyboardType.Number,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = form.secret,
                    onValueChange = { form.secret = it.trim() },
                    label = { Text(stringResource(R.string.label_secret)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { form.secret = AppSettings.newSecret() }) {
                    Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.btn_regenerate))
                }
            }
            Tip(stringResource(R.string.tip_secret))

            Section(stringResource(R.string.section_dc))
            OutlinedTextField(
                value = form.dcIp,
                onValueChange = { form.dcIp = it },
                label = { Text(stringResource(R.string.label_dc_hint)) },
                minLines = 3,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                modifier = Modifier.fillMaxWidth(),
            )
            Tip(stringResource(R.string.tip_dc))

            Section(stringResource(R.string.section_cfproxy))
            SwitchRow(stringResource(R.string.label_cf_enable), form.cfproxy, stringResource(R.string.tip_cfproxy)) {
                form.cfproxy = it
            }
            SwitchRow(stringResource(R.string.label_cf_custom), form.cfUserEnabled, enabled = form.cfproxy) {
                form.cfUserEnabled = it
            }
            if (form.cfUserEnabled) {
                Field(
                    form.cfUserDomains, { form.cfUserDomains = it }, stringResource(R.string.label_domains),
                    stringResource(R.string.tip_cfproxy_domain), enabled = form.cfproxy,
                )
            }
            TestButton(testing, enabled = form.cfproxy) {
                val secure = !form.noSecure
                val custom = ConfigParsing.coerceDomainList(form.cfUserDomains)
                if (form.cfUserEnabled) {
                    if (custom.isEmpty()) {
                        testLines = listOf(ctx.getString(R.string.test_no_domains))
                    } else {
                        runTest { custom.flatMap { d -> describe(ctx, d, Connectivity.testCfProxy(d, secure)) } }
                    }
                } else {
                    runTest {
                        val (domain, res) = Connectivity.testCfProxyAuto(CfDomains.DEFAULT_DOMAINS, secure)
                        val ok = res.values.count { it == null }
                        if (domain != null) {
                            listOf(ctx.getString(R.string.test_auto_ok, ok, Connectivity.TEST_DCS.size))
                        } else {
                            listOf(ctx.getString(R.string.test_auto_fail))
                        }
                    }
                }
            }

            Section(stringResource(R.string.section_cfworker))
            SwitchRow(stringResource(R.string.label_cfworker_enable), form.cfWorkerEnabled) { form.cfWorkerEnabled = it }
            if (form.cfWorkerEnabled) {
                Field(
                    form.cfWorkerDomains, { form.cfWorkerDomains = it }, stringResource(R.string.label_domains),
                    stringResource(R.string.tip_cfworker),
                )
                TestButton(testing) {
                    val domains = ConfigParsing.coerceDomainList(form.cfWorkerDomains)
                    val secure = !form.noSecure
                    if (domains.isEmpty()) {
                        testLines = listOf(ctx.getString(R.string.test_no_domains))
                    } else {
                        runTest { domains.flatMap { d -> describe(ctx, d, Connectivity.testCfWorker(d, secure)) } }
                    }
                }
            }

            Section(stringResource(R.string.section_advanced))
            SwitchRow(stringResource(R.string.label_no_secure), form.noSecure, stringResource(R.string.tip_no_secure)) {
                form.noSecure = it
            }
            Field(
                form.poolSize, { form.poolSize = it.filter(Char::isDigit) }, stringResource(R.string.label_pool_size),
                stringResource(R.string.tip_pool), keyboard = KeyboardType.Number,
            )
            Field(
                form.bufKb, { form.bufKb = it.filter(Char::isDigit) }, stringResource(R.string.label_buf_kb),
                keyboard = KeyboardType.Number,
            )
            SwitchRow(stringResource(R.string.label_force_test_dc), form.forceTestDc) { form.forceTestDc = it }
            SwitchRow(stringResource(R.string.label_verbose), form.verbose) { form.verbose = it }
            Field(
                form.logMaxMb, { form.logMaxMb = it.filter(Char::isDigit) }, stringResource(R.string.label_log_mb),
                keyboard = KeyboardType.Number,
            )

            Section(stringResource(R.string.section_android))
            SwitchRow(stringResource(R.string.label_autostart), form.autostart) { form.autostart = it }
            SwitchRow(stringResource(R.string.label_wakelock), form.wakeLock, stringResource(R.string.tip_wakelock)) {
                form.wakeLock = it
            }
            SwitchRow(
                stringResource(R.string.label_bypass_ext_vpn),
                form.bypassExternalVpn,
                stringResource(R.string.tip_bypass_ext_vpn),
            ) { form.bypassExternalVpn = it }

            Section(stringResource(R.string.calls_vpn_title))
            Tip(stringResource(R.string.calls_vpn_desc))
            SwitchRow(
                stringResource(R.string.calls_vpn_tg_web_label),
                form.callsVpnTelegramWeb,
                stringResource(R.string.calls_vpn_tg_web_tip),
            ) { form.callsVpnTelegramWeb = it }
            OutlinedButton(
                onClick = { openAppLinksSettings(ctx) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.btn_open_links_settings))
            }
            Tip(stringResource(R.string.tip_open_links))
            val isCustom = form.callsVpnMode == AppSettings.CALLS_VPN_MODE_CUSTOM_CONF
            OutlinedButton(
                onClick = { form.callsVpnMode = AppSettings.CALLS_VPN_MODE_AUTO_WARP },
                modifier = Modifier.fillMaxWidth(),
                border = if (!isCustom) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (!isCustom) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                ),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (!isCustom) {
                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.calls_vpn_mode_auto), fontWeight = if (!isCustom) FontWeight.Bold else FontWeight.Normal)
                }
            }
            OutlinedButton(
                onClick = { form.callsVpnMode = AppSettings.CALLS_VPN_MODE_CUSTOM_CONF },
                modifier = Modifier.fillMaxWidth(),
                border = if (isCustom) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (isCustom) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                ),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (isCustom) {
                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.calls_vpn_mode_custom), fontWeight = if (isCustom) FontWeight.Bold else FontWeight.Normal)
                }
            }
            if (isCustom) {
                OutlinedTextField(
                    value = form.callsVpnCustomConf,
                    onValueChange = { form.callsVpnCustomConf = it },
                    label = { Text(stringResource(R.string.calls_vpn_conf_label)) },
                    minLines = 5,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth(),
                )
                Tip(stringResource(R.string.calls_vpn_conf_tip))
            } else {
                OutlinedButton(
                    onClick = {
                        WarpClient.clearCached(ctx)
                        Toast.makeText(ctx, ctx.getString(R.string.calls_vpn_warp_reset_done), Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.calls_vpn_reset_warp))
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            Text(
                stringResource(R.string.about, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            UpdateSettingsSection(ctx)
            Spacer(Modifier.height(88.dp))
        }

        ExtendedFloatingActionButton(
            onClick = {
                val s = form.toSettings()
                val v = s.validate()
                if (v != null) {
                    error = validationMessage(ctx, v.error, v.detail)
                    return@ExtendedFloatingActionButton
                }
                repo.update(s)
                ExternalVpnMonitor.setBypassEnabled(s.bypassExternalVpn)
                val running = ProxyState.isActive
                if (running) ProxyService.restartIfRunning(ctx)
                if (com.tgwsproxy.android.vpn.CallsVpnState.isActive) CallsVpnService.restartIfRunning(ctx)
                Toast.makeText(
                    ctx,
                    ctx.getString(if (running) R.string.toast_saved_restarted else R.string.toast_saved),
                    Toast.LENGTH_SHORT,
                ).show()
            },
            icon = { Icon(Icons.Filled.Check, contentDescription = null) },
            text = { Text(stringResource(R.string.btn_save)) },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
        )
    }

    error?.let { msg ->
        AlertDialog(
            onDismissRequest = { error = null },
            confirmButton = { TextButton(onClick = { error = null }) { Text(stringResource(R.string.btn_close)) } },
            title = { Text(stringResource(R.string.status_error)) },
            text = { Text(msg) },
        )
    }

    testLines?.let { lines ->
        AlertDialog(
            onDismissRequest = { testLines = null },
            confirmButton = { TextButton(onClick = { testLines = null }) { Text(stringResource(R.string.btn_close)) } },
            title = { Text(stringResource(R.string.test_title)) },
            text = { Text(lines.joinToString("\n")) },
        )
    }
}

@Composable
private fun UpdateSettingsSection(ctx: Context) {
    val state by UpdateManager.state.collectAsStateWithLifecycle()
    val checking = state is UpdateManager.State.Checking
    val downloading = state is UpdateManager.State.Downloading

    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = { UpdateManager.checkForUpdates(ctx, silent = false) },
                enabled = !checking && !downloading,
            ) {
                if (checking) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.update_checking))
                } else {
                    Text(stringResource(R.string.update_btn_check))
                }
            }
            TextButton(onClick = { UpdateManager.openReleasePage(ctx, UpdateChecker.RELEASES_PAGE_URL) }) {
                Text(stringResource(R.string.update_btn_github))
            }
        }

        when (val s = state) {
            is UpdateManager.State.UpToDate -> {
                Text(
                    stringResource(R.string.update_up_to_date, s.currentVersion),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            is UpdateManager.State.Available -> {
                Text(
                    stringResource(R.string.update_available_title, s.release.version),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Button(onClick = { UpdateManager.startDownload(ctx, s.release) }) {
                    Text(stringResource(R.string.update_btn_update))
                }
            }
            is UpdateManager.State.Downloading -> {
                Text(
                    stringResource(R.string.update_downloading_title, s.release.version),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (s.totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = { (s.downloadedBytes.toFloat() / s.totalBytes.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "${humanBytes(s.downloadedBytes)} / ${humanBytes(s.totalBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            is UpdateManager.State.ReadyToInstall -> {
                Text(
                    stringResource(R.string.update_ready_title, s.release.version),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Button(onClick = { UpdateManager.installApk(ctx, s.apkFile) }) {
                    Text(stringResource(R.string.update_btn_install))
                }
            }
            is UpdateManager.State.Error -> {
                Text(
                    s.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                if (s.release != null) {
                    Button(onClick = { UpdateManager.startDownload(ctx, s.release) }) {
                        Text(stringResource(R.string.update_btn_retry))
                    }
                }
            }
            else -> Unit
        }
    }
}

private fun describe(ctx: Context, domain: String, res: ConnectivityResults): List<String> {
    val ok = res.values.count { it == null }
    return when (ok) {
        res.size -> listOf(ctx.getString(R.string.test_all_ok, res.size, domain))
        0 -> listOf(ctx.getString(R.string.test_none_ok, domain)) +
            res.map { (dc, e) -> "  " + ctx.getString(R.string.test_dc_fail, dc, e ?: "") }
        else -> listOf("~ $domain:") + res.map { (dc, e) ->
            "  " + if (e == null) ctx.getString(R.string.test_dc_ok, dc) else ctx.getString(R.string.test_dc_fail, dc, e)
        }
    }
}

private fun validationMessage(ctx: Context, e: SettingsError, detail: String): String = when (e) {
    SettingsError.BAD_HOST -> ctx.getString(R.string.validation_bad_host)
    SettingsError.BAD_PORT -> ctx.getString(R.string.validation_bad_port)
    SettingsError.BAD_SECRET_LEN -> ctx.getString(R.string.validation_bad_secret_len)
    SettingsError.BAD_SECRET_HEX -> ctx.getString(R.string.validation_bad_secret_hex)
    SettingsError.DC_FORMAT -> ctx.getString(R.string.validation_dc_format, detail)
    SettingsError.DC_INVALID -> ctx.getString(R.string.validation_dc_invalid, detail)
    SettingsError.BAD_NUMBER -> ctx.getString(R.string.validation_bad_number)
}

@Composable
private fun Section(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 12.dp),
    )
}

@Composable
private fun Tip(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Field(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    tip: String? = null,
    keyboard: KeyboardType = KeyboardType.Text,
    enabled: Boolean = true,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = Modifier.fillMaxWidth(),
    )
    if (tip != null) Tip(tip)
}

@Composable
private fun SwitchRow(
    label: String,
    checked: Boolean,
    tip: String? = null,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
        }
        if (tip != null) Tip(tip)
    }
}

@Composable
private fun TestButton(testing: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled && !testing) {
        if (testing) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.test_running))
        } else {
            Text(stringResource(R.string.btn_test))
        }
    }
}

@Composable
private fun StrategyChips(currentStrategy: String, onSelect: (ProxyStrategy) -> Unit) {
    val strategies = listOf(
        ProxyStrategy.CLOUDFLARE_HTTP,
        ProxyStrategy.DIRECT_DC,
        ProxyStrategy.HYBRID,
        ProxyStrategy.CLOUDFLARE_TLS,
    )
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (strat in strategies) {
            val selected = currentStrategy == strat.id
            val title = when (strat) {
                ProxyStrategy.CLOUDFLARE_HTTP -> stringResource(R.string.strategy_cf_http)
                ProxyStrategy.DIRECT_DC -> stringResource(R.string.strategy_direct)
                ProxyStrategy.HYBRID -> stringResource(R.string.strategy_hybrid)
                ProxyStrategy.CLOUDFLARE_TLS -> stringResource(R.string.strategy_cf_tls)
                ProxyStrategy.CUSTOM -> stringResource(R.string.strategy_custom)
            }
            OutlinedButton(
                onClick = { onSelect(strat) },
                modifier = Modifier.fillMaxWidth(),
                border = if (selected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null,
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                ),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (selected) {
                        Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(title, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
    }
}
