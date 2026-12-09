package com.example.network

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.NetworkInterface

enum class AlwaysReadyRunState(val label: String) {
    STOPPED("Stopped"),
    STARTING("Starting…"),
    RUNNING_READY("Running · Printer Ready"),
    RUNNING_OFFLINE("Running · Printer Disconnected"),
    PRINTING("Printing Network Job")
}

data class AlwaysReadyStatus(
    val runState: AlwaysReadyRunState = AlwaysReadyRunState.STOPPED,
    val boundPort: Int = 0,
    val localIpAddress: String? = null,
    val advertisedName: String = "Samsung SCX-3200",
    val mdnsRegistered: Boolean = false,
    val usbConnected: Boolean = false,
    val usbPermissionMissing: Boolean = false,
    val activeJobSummary: String? = null,
    val lastError: String? = null
) {
    val isRunning: Boolean
        get() = runState != AlwaysReadyRunState.STOPPED

    val ippEndpointUrl: String?
        get() {
            val ip = localIpAddress ?: return null
            if (boundPort <= 0) return null
            return "ipp://$ip:$boundPort/ipp/print"
        }
}

/**
 * Process-wide observable state holder updated by [PrinterReadyService] and read by
 * the Printer & History UI.
 */
object AlwaysReadyServerState {
    private val _status = MutableStateFlow(AlwaysReadyStatus())
    val status: StateFlow<AlwaysReadyStatus> = _status.asStateFlow()

    fun update(transform: (AlwaysReadyStatus) -> AlwaysReadyStatus) {
        _status.value = transform(_status.value)
    }

    fun resetStopped() {
        _status.value = AlwaysReadyStatus(
            runState = AlwaysReadyRunState.STOPPED,
            localIpAddress = resolveLocalIpv4Address()
        )
    }

    /**
     * Resolves the phone's best local LAN IPv4 address, preferring active Wi-Fi interfaces.
     */
    fun resolveLocalIpv4Address(): String? {
        return resolveLocalWifiInterface()?.second?.hostAddress
    }

    /**
     * Resolves the active local LAN [NetworkInterface] and its IPv4 [Inet4Address],
     * strongly preferring `wlan*`/`wifi*`/`eth*` over cellular (`rmnet*`/`ccmni*`) or VPN (`tun*`) links.
     */
    fun resolveLocalWifiInterface(): Pair<NetworkInterface, Inet4Address>? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            var fallback: Pair<NetworkInterface, Inet4Address>? = null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet") || name.startsWith("ccmni")) {
                    continue
                }
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        if (name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("eth") || name.startsWith("ap")) {
                            return@runCatching iface to addr
                        }
                        if (fallback == null) {
                            fallback = iface to addr
                        }
                    }
                }
            }
            fallback
        }.getOrNull()
    }
}
