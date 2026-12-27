package com.tgwsproxy.android.vpn

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object CallsVpnState {
    enum class FailReason {
        PERMISSION_DENIED,
        NO_TELEGRAM_APP,
        BAD_CONFIG,
        WARP_REGISTER_FAILED,
        HANDSHAKE_FAILED,
        OTHER,
    }

    sealed interface Status {
        data object Stopped : Status
        data object Starting : Status
        data class Running(
            val mode: String,
            val endpoint: String,
            val rxBytes: Long = 0L,
            val txBytes: Long = 0L,
            val handshakeOk: Boolean = false,
        ) : Status
        data class Failed(val reason: FailReason, val detail: String = "") : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Stopped)
    val status: StateFlow<Status> = _status.asStateFlow()

    val isActive: Boolean
        get() = _status.value is Status.Starting || _status.value is Status.Running

    fun setStatus(s: Status) {
        _status.value = s
        com.tgwsproxy.android.service.ExternalVpnMonitor.onOwnVpnStateChanged()
    }
}
