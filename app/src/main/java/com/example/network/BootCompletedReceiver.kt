package com.example.network

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R
import com.example.data.PrinterPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Restarts [PrinterReadyService] automatically after device reboot if the user had
 * enabled "Always ready to print (background IPP server)".
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) {
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val prefs = PrinterPreferencesRepository(appContext).alwaysReadyPrefsFlow.first()
                if (!prefs.enabled) return@launch
                runCatching {
                    PrinterReadyService.start(appContext)
                }.onFailure {
                    // On Android 15+ if OS policy blocks direct boot FGS launch, show one-tap resume notification
                    postBootResumeNotification(appContext)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun postBootResumeNotification(context: Context) {
        PrinterReadyService.ensureNotificationChannels(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(PrinterReadyService.EXTRA_OPEN_PRINTER_TAB, true)
        }
        val pending = PendingIntent.getActivity(
            context,
            103,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, PrinterReadyService.CHANNEL_ID_ALERTS)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Resume Always-Ready Print Server")
            .setContentText("Device restarted. Tap to resume Wi-Fi IPP printing.")
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        nm.notify(PrinterReadyService.NOTIFICATION_ID_BOOT_RESUME, notif)
    }
}
