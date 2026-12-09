package com.example.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build

/**
 * Advertises the embedded IPP server on the local Wi-Fi network for Apple AirPrint
 * (`_universal._sub._ipp._tcp.local.`), Mopria, Android Print, macOS, Linux, and Windows.
 *
 * Uses [AirPrintMdnsResponder] directly on UDP `224.0.0.251:5353` bound to the active Wi-Fi
 * interface so 4-label AirPrint subtype PTR queries (`_universal._sub._ipp._tcp.local.`)
 * are answered reliably across all Android versions (including Android < 15 where platform
 * [NsdManager] rejects subtype service types). Falls back to [NsdManager] if multicast
 * socket binding is unavailable.
 */
class MdnsPrinterAdvertiser(context: Context) {

    companion object {
        const val SERVICE_TYPE_IPP = "_ipp._tcp."
        const val SERVICE_TYPE_AIRPRINT_SUBTYPE = "_universal._sub._ipp._tcp."
        const val AIRPRINT_SUBTYPE_LABEL = "_universal"
    }

    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    private val airPrintResponder = AirPrintMdnsResponder()
    private var primaryListener: NsdManager.RegistrationListener? = null
    private var subtypeListener: NsdManager.RegistrationListener? = null

    @Synchronized
    fun register(
        serviceName: String,
        printerModel: String,
        port: Int,
        printerUuid: String,
        onRegistrationChanged: (registered: Boolean, resolvedName: String?) -> Unit
    ) {
        unregister()

        val cleanName = serviceName.trim().take(60).ifBlank { "Samsung SCX-3200" }
        val cleanModel = printerModel.trim().take(60).ifBlank { "Samsung SCX-3200" }

        // Primary path: direct RFC 6762/6763 AirPrint mDNS responder on Wi-Fi multicast 224.0.0.251:5353
        val wifiBinding = AlwaysReadyServerState.resolveLocalWifiInterface()
        if (wifiBinding != null) {
            val (iface, ipv4) = wifiBinding
            val config = AirPrintMdnsResponder.ServiceConfig(
                instanceName = cleanName,
                printerModel = cleanModel,
                port = port,
                printerUuid = printerUuid,
                ipv4Address = ipv4,
                networkInterface = iface
            )
            if (airPrintResponder.start(config)) {
                onRegistrationChanged(true, config.cleanInstance)
                return
            }
        }

        // Fallback path: Android platform NsdManager
        registerViaNsdManager(
            cleanName = cleanName,
            cleanModel = cleanModel,
            port = port,
            printerUuid = printerUuid,
            onRegistrationChanged = onRegistrationChanged
        )
    }

    @Synchronized
    fun unregister() {
        airPrintResponder.stop()
        val manager = nsdManager ?: return
        primaryListener?.let { listener ->
            runCatching { manager.unregisterService(listener) }
        }
        subtypeListener?.let { listener ->
            runCatching { manager.unregisterService(listener) }
        }
        primaryListener = null
        subtypeListener = null
    }

    private fun registerViaNsdManager(
        cleanName: String,
        cleanModel: String,
        port: Int,
        printerUuid: String,
        onRegistrationChanged: (registered: Boolean, resolvedName: String?) -> Unit
    ) {
        val manager = nsdManager ?: run {
            onRegistrationChanged(false, null)
            return
        }

        val primaryInfo = buildServiceInfo(
            serviceName = cleanName,
            serviceType = SERVICE_TYPE_IPP,
            port = port,
            printerModel = cleanModel,
            printerUuid = printerUuid,
            attachApi35Subtype = true
        )

        val primary = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                onRegistrationChanged(true, info.serviceName)
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                onRegistrationChanged(false, null)
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                onRegistrationChanged(false, null)
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        primaryListener = primary

        runCatching {
            manager.registerService(primaryInfo, NsdManager.PROTOCOL_DNS_SD, primary)
        }.onFailure {
            primaryListener = null
            onRegistrationChanged(false, null)
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val subtypeInfo = buildServiceInfo(
                serviceName = cleanName,
                serviceType = SERVICE_TYPE_AIRPRINT_SUBTYPE,
                port = port,
                printerModel = cleanModel,
                printerUuid = printerUuid,
                attachApi35Subtype = false
            )
            val sub = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) = Unit
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
                override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            }
            runCatching {
                manager.registerService(subtypeInfo, NsdManager.PROTOCOL_DNS_SD, sub)
                subtypeListener = sub
            }
        }
    }

    private fun buildServiceInfo(
        serviceName: String,
        serviceType: String,
        port: Int,
        printerModel: String,
        printerUuid: String,
        attachApi35Subtype: Boolean
    ): NsdServiceInfo {
        return NsdServiceInfo().apply {
            setServiceName(serviceName)
            setServiceType(serviceType)
            setPort(port)
            if (attachApi35Subtype && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                runCatching {
                    subtypes = setOf(AIRPRINT_SUBTYPE_LABEL)
                }
            }
            setAttribute("txtvers", "1")
            setAttribute("qtotal", "1")
            setAttribute("rp", "ipp/print")
            setAttribute("ty", printerModel)
            setAttribute("product", "($printerModel)")
            setAttribute("pdl", "application/pdf,image/urf,image/pwg-raster,image/jpeg,image/png")
            setAttribute("URF", "V1.4,W8,SRGB24,CP1,RS300-600,DM1")
            setAttribute("Color", "F")
            setAttribute("Duplex", "F")
            setAttribute("PaperMax", "legal-A4")
            setAttribute("kind", "document,photo")
            setAttribute("air", "none")
            setAttribute("note", "USB OTG Wi-Fi Print Bridge")
            setAttribute("priority", "1")
            setAttribute("UUID", printerUuid.removePrefix("urn:uuid:"))
        }
    }
}
