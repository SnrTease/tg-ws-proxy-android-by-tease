package com.tgwsproxy.android

import android.app.Application
import com.tgwsproxy.android.core.NetPlatform
import com.tgwsproxy.android.data.SettingsRepository
import com.tgwsproxy.android.service.ExternalVpnMonitor
import com.tgwsproxy.android.service.LogStore
import com.tgwsproxy.android.service.ProxyService
import javax.net.ssl.HttpsURLConnection

class TgWsProxyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Android's SSLSocket does not check hostnames by itself; use the platform verifier.
        val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
        NetPlatform.hostnameVerifier = { host, session -> verifier.verify(host, session) }
        LogStore.install(this)
        val s = SettingsRepository.get(this).current
        LogStore.configure(s.verbose, s.logMaxMb)
        ExternalVpnMonitor.install(this, s.bypassExternalVpn)
        ProxyService.createChannel(this)
    }
}
