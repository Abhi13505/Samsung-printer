package com.example.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.AppDatabase
import com.example.data.PrintHistoryRepository
import com.example.data.PrinterPreferencesRepository
import com.example.model.UsbPrinterStatus
import com.example.printer.UsbPrinterManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Standing foreground service (`connectedDevice`) that keeps the embedded IPP server,
 * mDNS/Bonjour advertisement, USB OTG connection, and Wake/Wi-Fi/Multicast locks active
 * so any device on the local Wi-Fi network can print without opening the app.
 */
class PrinterReadyService : Service() {

    companion object {
        const val ACTION_START = "com.example.network.action.START_ALWAYS_READY"
        const val ACTION_STOP = "com.example.network.action.STOP_ALWAYS_READY"
        const val ACTION_USB_REFRESH = "com.example.network.action.USB_REFRESH"
        const val EXTRA_OPEN_PRINTER_TAB = "extra_open_printer_tab"
        const val EXTRA_REQUEST_USB_PERMISSION = "extra_request_usb_permission"

        const val CHANNEL_ID_STATUS = "always_ready_ipp_status"
        const val CHANNEL_ID_ALERTS = "always_ready_ipp_alerts"
        private const val NOTIFICATION_ID_STATUS = 4101
        private const val NOTIFICATION_ID_USB_ALERT = 4102
        const val NOTIFICATION_ID_BOOT_RESUME = 4103

        fun start(context: Context) {
            val intent = Intent(context.applicationContext, PrinterReadyService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context.applicationContext, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context.applicationContext, PrinterReadyService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.applicationContext.startService(intent)
            }.onFailure {
                AlwaysReadyServerState.resetStopped()
            }
        }

        fun notifyUsbRefresh(context: Context) {
            val intent = Intent(context.applicationContext, PrinterReadyService::class.java).apply {
                action = ACTION_USB_REFRESH
            }
            runCatching {
                if (AlwaysReadyServerState.status.value.isRunning) {
                    context.applicationContext.startService(intent)
                } else {
                    ContextCompat.startForegroundService(context.applicationContext, intent)
                }
            }
        }

        fun ensureNotificationChannels(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val statusChannel = NotificationChannel(
                CHANNEL_ID_STATUS,
                context.getString(R.string.notif_channel_always_ready_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = context.getString(R.string.notif_channel_always_ready_desc)
                setShowBadge(false)
            }
            val alertChannel = NotificationChannel(
                CHANNEL_ID_ALERTS,
                context.getString(R.string.notif_channel_alerts_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notif_channel_alerts_desc)
            }
            nm.createNotificationChannel(statusChannel)
            nm.createNotificationChannel(alertChannel)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var usbPrinterManager: UsbPrinterManager
    private lateinit var prefsRepository: PrinterPreferencesRepository
    private lateinit var historyRepository: PrintHistoryRepository
    private lateinit var mdnsAdvertiser: MdnsPrinterAdvertiser

    private var ippServer: EmbeddedIppServer? = null
    private var usbObserverJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    private var isInitialized = false
    @Volatile
    private var printerUuid: String = ""
    @Volatile
    private var lastKnownIp: String? = null
    @Volatile
    private var lastAdvertisedModel: String = "Samsung SCX-3200"
    @Volatile
    private var activeJobSummary: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels(this)
        usbPrinterManager = UsbPrinterManager(applicationContext)
        prefsRepository = PrinterPreferencesRepository(applicationContext)
        historyRepository = PrintHistoryRepository(
            AppDatabase.getInstance(applicationContext).printJobDao()
        )
        mdnsAdvertiser = MdnsPrinterAdvertiser(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownService()
                return START_NOT_STICKY
            }

            ACTION_USB_REFRESH -> {
                if (!isInitialized) {
                    promoteToForeground()
                    startServerInfrastructure()
                } else {
                    usbPrinterManager.refreshDevices()
                }
                return START_STICKY
            }

            else -> {
                promoteToForeground()
                if (!isInitialized) {
                    startServerInfrastructure()
                } else {
                    usbPrinterManager.refreshDevices()
                    updateNotificationFromState()
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        teardownInfrastructure()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val notification = buildStatusNotification(
            contentText = "Starting Always-Ready IPP print server…"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID_STATUS,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID_STATUS, notification)
        }
    }

    private fun startServerInfrastructure() {
        isInitialized = true
        AlwaysReadyServerState.update {
            it.copy(
                runState = AlwaysReadyRunState.STARTING,
                localIpAddress = AlwaysReadyServerState.resolveLocalIpv4Address(),
                lastError = null
            )
        }

        acquireLocks()
        usbPrinterManager.register()
        registerNetworkMonitor()

        serviceScope.launch {
            try {
                printerUuid = prefsRepository.getOrCreatePrinterUuid()

                val pipeline = NetworkPrintPipeline(
                    context = applicationContext,
                    usbPrinterManager = usbPrinterManager,
                    prefsRepository = prefsRepository,
                    historyRepository = historyRepository,
                    printerUuidProvider = { printerUuid },
                    boundPortProvider = { ippServer?.boundPort ?: 0 },
                    onJobActivityChanged = { title, clientIp ->
                        activeJobSummary = if (title != null) {
                            "Printing \"$title\" from ${clientIp ?: "Wi-Fi"}"
                        } else {
                            null
                        }
                        syncRuntimeStateAndNotification(usbPrinterManager.status.value)
                    }
                )

                val handler = IppRequestHandler(pipeline)
                val server = EmbeddedIppServer(
                    cacheDir = cacheDir,
                    handler = handler,
                    scope = serviceScope,
                    statusHtmlProvider = { buildBrowserStatusHtml() }
                )
                val port = server.start()
                ippServer = server

                val ip = AlwaysReadyServerState.resolveLocalIpv4Address()
                lastKnownIp = ip
                AlwaysReadyServerState.update {
                    it.copy(
                        boundPort = port,
                        localIpAddress = ip,
                        lastError = null
                    )
                }

                // Start observing live USB connection transitions
                usbObserverJob?.cancel()
                usbObserverJob = serviceScope.launch {
                    usbPrinterManager.status.collectLatest { usbStatus ->
                        handleUsbStatusChange(usbStatus)
                    }
                }

                registerMdnsAdvertisement(port)
                syncRuntimeStateAndNotification(usbPrinterManager.status.value)
            } catch (t: Throwable) {
                AlwaysReadyServerState.update {
                    it.copy(
                        runState = AlwaysReadyRunState.STOPPED,
                        lastError = t.message ?: "Failed to start IPP server"
                    )
                }
                shutdownService()
            }
        }
    }

    private suspend fun handleUsbStatusChange(usbStatus: UsbPrinterStatus) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        when (usbStatus) {
            is UsbPrinterStatus.Connected -> {
                prefsRepository.setUsbPermissionGranted(true)
                nm?.cancel(NOTIFICATION_ID_USB_ALERT)
                val model = usbStatus.details.productName.ifBlank { "Samsung SCX-3200" }
                if (model != lastAdvertisedModel) {
                    lastAdvertisedModel = model
                    val port = ippServer?.boundPort ?: 0
                    if (port > 0) {
                        registerMdnsAdvertisement(port)
                    }
                }
            }

            is UsbPrinterStatus.PermissionRequired -> {
                postUsbReconnectAlert(
                    title = "USB Printer Permission Needed",
                    message = "Tap to re-grant USB access for ${usbStatus.details.productName} so Wi-Fi printing can resume."
                )
            }

            is UsbPrinterStatus.Disconnected,
            is UsbPrinterStatus.Error,
            UsbPrinterStatus.UsbNotSupported -> {
                nm?.cancel(NOTIFICATION_ID_USB_ALERT)
            }
        }
        syncRuntimeStateAndNotification(usbStatus)
    }

    private fun syncRuntimeStateAndNotification(usbStatus: UsbPrinterStatus) {
        val connectedDetails = (usbStatus as? UsbPrinterStatus.Connected)?.details
        val printerName = connectedDetails?.productName?.ifBlank { "Samsung SCX-3200" }
            ?: lastAdvertisedModel
        val usbConnected = usbStatus is UsbPrinterStatus.Connected
        val permissionMissing = usbStatus is UsbPrinterStatus.PermissionRequired
        val activeJob = activeJobSummary

        val nextRunState = when {
            activeJob != null -> AlwaysReadyRunState.PRINTING
            usbConnected -> AlwaysReadyRunState.RUNNING_READY
            else -> AlwaysReadyRunState.RUNNING_OFFLINE
        }

        AlwaysReadyServerState.update {
            it.copy(
                runState = nextRunState,
                advertisedName = printerName,
                usbConnected = usbConnected,
                usbPermissionMissing = permissionMissing,
                activeJobSummary = activeJob,
                localIpAddress = AlwaysReadyServerState.resolveLocalIpv4Address() ?: it.localIpAddress
            )
        }
        updateNotificationFromState()
    }

    private fun updateNotificationFromState() {
        val state = AlwaysReadyServerState.status.value
        val text = when {
            state.activeJobSummary != null -> state.activeJobSummary
            state.usbConnected -> "Printer ready: ${state.advertisedName} — waiting for jobs"
            else -> "Printer offline — USB disconnected"
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID_STATUS, buildStatusNotification(text))
    }

    private fun buildStatusNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_PRINTER_TAB, true)
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentPending = PendingIntent.getActivity(this, 100, openIntent, pendingFlags)

        val stopIntent = Intent(this, PrinterReadyService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(this, 101, stopIntent, pendingFlags)

        val endpoint = AlwaysReadyServerState.status.value.ippEndpointUrl
        val subText = endpoint ?: "Wi-Fi IPP Bridge"

        return NotificationCompat.Builder(this, CHANNEL_ID_STATUS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setSubText(subText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentPending)
            .addAction(0, "Stop", stopPending)
            .build()
    }

    private fun postUsbReconnectAlert(title: String, message: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_PRINTER_TAB, true)
            putExtra(EXTRA_REQUEST_USB_PERMISSION, true)
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pending = PendingIntent.getActivity(this, 102, openIntent, pendingFlags)

        val notif = NotificationCompat.Builder(this, CHANNEL_ID_ALERTS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(NOTIFICATION_ID_USB_ALERT, notif)
    }

    private fun registerMdnsAdvertisement(port: Int) {
        if (port <= 0 || printerUuid.isBlank()) return
        val model = lastAdvertisedModel.ifBlank { "Samsung SCX-3200" }
        mdnsAdvertiser.register(
            serviceName = model,
            printerModel = model,
            port = port,
            printerUuid = printerUuid
        ) { registered, resolvedName ->
            AlwaysReadyServerState.update {
                it.copy(
                    mdnsRegistered = registered,
                    advertisedName = resolvedName ?: it.advertisedName
                )
            }
        }
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = handleNetworkIpCheck()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                handleNetworkIpCheck()

            override fun onLost(network: Network) {
                AlwaysReadyServerState.update {
                    it.copy(localIpAddress = AlwaysReadyServerState.resolveLocalIpv4Address())
                }
                updateNotificationFromState()
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(request, cb) }
    }

    private fun handleNetworkIpCheck() {
        val newIp = AlwaysReadyServerState.resolveLocalIpv4Address()
        val needsRegister = newIp != null &&
            (newIp != lastKnownIp || !AlwaysReadyServerState.status.value.mdnsRegistered)
        if (needsRegister) {
            lastKnownIp = newIp
            AlwaysReadyServerState.update { it.copy(localIpAddress = newIp) }
            val port = ippServer?.boundPort ?: 0
            if (port > 0) {
                registerMdnsAdvertisement(port)
            }
            updateNotificationFromState()
        }
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SamsungPrinter:AlwaysReadyWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm != null) {
            if (wifiLock == null) {
                val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(lockMode, "SamsungPrinter:AlwaysReadyWifiLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("SamsungPrinter:AlwaysReadyMdnsLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        multicastLock = null
    }

    private fun teardownInfrastructure() {
        isInitialized = false
        usbObserverJob?.cancel()
        usbObserverJob = null

        networkCallback?.let { cb ->
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null

        mdnsAdvertiser.unregister()
        ippServer?.stop()
        ippServer = null
        usbPrinterManager.unregister()
        releaseLocks()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(NOTIFICATION_ID_USB_ALERT)
        AlwaysReadyServerState.resetStopped()
    }

    private fun shutdownService() {
        teardownInfrastructure()
        serviceScope.launch {
            prefsRepository.setAlwaysReadyEnabled(false)
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildBrowserStatusHtml(): String {
        val st = AlwaysReadyServerState.status.value
        val stateLabel = if (st.usbConnected) "Ready (USB Connected)" else "Offline (USB Disconnected)"
        return """
            <!doctype html>
            <html>
            <head><meta charset="utf-8"><title>${st.advertisedName} — IPP Bridge</title></head>
            <body style="font-family:sans-serif;padding:24px;background:#faf9f6;color:#141414;">
              <h2>${st.advertisedName}</h2>
              <p><strong>Status:</strong> $stateLabel</p>
              <p><strong>IPP URL:</strong> <code>${st.ippEndpointUrl ?: "Waiting for Wi-Fi IP"}</code></p>
              <p><strong>Supported Formats:</strong> application/pdf, image/urf, image/pwg-raster, image/jpeg, image/png</p>
            </body>
            </html>
        """.trimIndent()
    }
}
