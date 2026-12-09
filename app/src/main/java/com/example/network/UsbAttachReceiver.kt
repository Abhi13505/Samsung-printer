package com.example.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import com.example.data.PrinterPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Listens for USB OTG printer attach/detach events so [PrinterReadyService] can silently
 * reclaim the USB connection when Always-Ready mode is enabled without opening the app.
 */
class UsbAttachReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != UsbManager.ACTION_USB_DEVICE_ATTACHED &&
            action != UsbManager.ACTION_USB_DEVICE_DETACHED
        ) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prefs = PrinterPreferencesRepository(appContext).alwaysReadyPrefsFlow.first()
                if (prefs.enabled || AlwaysReadyServerState.status.value.isRunning) {
                    PrinterReadyService.notifyUsbRefresh(appContext)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
