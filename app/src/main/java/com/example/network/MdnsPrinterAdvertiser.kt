package com.example.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build

/**
 * Advertises the embedded IPP server on the local Wi-Fi network via Android [NsdManager]
 * using `_ipp._tcp.` and the Apple AirPrint `_universal._sub._ipp._tcp.` subtype so
 * Android Print, Mopria, Apple AirPrint, macOS, Linux, and Windows auto-discover it.
 */
class MdnsPrinterAdvertiser(context: Context) {

    companion object {
        const val SERVICE_TYPE_IPP = "_ipp._tcp."
        const val SERVICE_TYPE_AIRPRINT_SUBTYPE = "_universal._sub._ipp._tcp."
        const val AIRPRINT_SUBTYPE_LABEL = "_universal"
    }

    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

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
        val manager = nsdManager ?: run {
            onRegistrationChanged(false, null)
            return
        }

        val cleanName = serviceName.take(60).ifBlank { "Samsung SCX-3200" }
        val cleanModel = printerModel.take(60).ifBlank { "Samsung SCX-3200" }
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

        // On Android < 15 (before NsdServiceInfo.setSubtypes), attempt companion AirPrint subtype registration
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

    @Synchronized
    fun unregister() {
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
            setAttribute("pdl", "application/pdf,image/pwg-raster,image/jpeg,image/png")
            setAttribute("Color", "F")
            setAttribute("Duplex", "F")
            setAttribute("URF", "W8,SRGB24,CP1,RS300-600")
            setAttribute("note", "USB OTG Wi-Fi Print Bridge")
            setAttribute("priority", "1")
            setAttribute("UUID", printerUuid.removePrefix("urn:uuid:"))
        }
    }
}
