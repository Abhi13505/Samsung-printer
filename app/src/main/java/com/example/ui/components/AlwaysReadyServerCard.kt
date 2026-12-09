package com.example.ui.components

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatterySaver
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.R
import com.example.network.AlwaysReadyRunState
import com.example.network.AlwaysReadyServerState
import com.example.network.AlwaysReadyStatus
import com.example.ui.theme.AmberSoft
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CobaltAccent
import com.example.ui.theme.CobaltSoft
import com.example.ui.theme.CrimsonError
import com.example.ui.theme.EmeraldReady
import com.example.ui.theme.EmeraldSoft
import com.example.ui.theme.GraphiteMuted
import com.example.ui.theme.HairlineStone
import com.example.ui.theme.InkBlack
import com.example.ui.theme.SheetWhite
import com.example.ui.theme.WarmStone

/**
 * Settings and live status card for the Always-Ready background Wi-Fi IPP print server.
 * Includes the toggle, battery optimization rationale dialog, notification permission flow,
 * live status badge, local IP/IPP URL with copy button, and advertised printer name.
 */
@Composable
fun AlwaysReadyServerCard(
    enabled: Boolean,
    serverStatus: AlwaysReadyStatus,
    onSetEnabled: (Boolean) -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var showBatteryDialog by remember { mutableStateOf(false) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Proceed with battery check & starting the service regardless so user isn't blocked
        if (shouldPromptBatteryOptimization(context)) {
            showBatteryDialog = true
        } else {
            onSetEnabled(true)
        }
    }

    fun beginEnableFlow() {
        val needsNotifPerm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        if (needsNotifPerm) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (shouldPromptBatteryOptimization(context)) {
            showBatteryDialog = true
        } else {
            onSetEnabled(true)
        }
    }

    if (showBatteryDialog) {
        AlertDialog(
            onDismissRequest = { showBatteryDialog = false },
            containerColor = SheetWhite,
            icon = {
                Icon(
                    imageVector = Icons.Rounded.BatterySaver,
                    contentDescription = null,
                    tint = CobaltAccent
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.battery_dialog_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = InkBlack
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.battery_dialog_message),
                    style = MaterialTheme.typography.bodyMedium,
                    color = GraphiteMuted
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showBatteryDialog = false
                        onSetEnabled(true)
                        launchIgnoreBatteryOptimizations(context)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = InkBlack,
                        contentColor = SheetWhite
                    ),
                    modifier = Modifier.testTag("battery_dialog_allow_button")
                ) {
                    Text(stringResource(R.string.battery_dialog_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showBatteryDialog = false
                        onSetEnabled(true)
                    },
                    modifier = Modifier.testTag("battery_dialog_skip_button")
                ) {
                    Text(stringResource(R.string.battery_dialog_skip), color = GraphiteMuted)
                }
            }
        )
    }

    val (badgeBg, badgeFg) = when (serverStatus.runState) {
        AlwaysReadyRunState.RUNNING_READY -> EmeraldSoft to EmeraldReady
        AlwaysReadyRunState.PRINTING -> CobaltSoft to CobaltAccent
        AlwaysReadyRunState.RUNNING_OFFLINE,
        AlwaysReadyRunState.STARTING -> AmberSoft to AmberWarn
        AlwaysReadyRunState.STOPPED -> WarmStone to GraphiteMuted
    }

    val displayIp = serverStatus.localIpAddress
        ?: remember(enabled, serverStatus.runState) { AlwaysReadyServerState.resolveLocalIpv4Address() }
        ?: "Not on Wi-Fi"

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = SheetWhite,
        border = BorderStroke(1.dp, HairlineStone),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (serverStatus.isRunning) Icons.Rounded.Wifi else Icons.Rounded.WifiOff,
                        contentDescription = null,
                        tint = if (serverStatus.isRunning) CobaltAccent else GraphiteMuted,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.always_ready_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = InkBlack
                        )
                        Text(
                            text = stringResource(R.string.always_ready_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = GraphiteMuted
                        )
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                Switch(
                    checked = enabled,
                    onCheckedChange = { checked ->
                        if (checked) {
                            beginEnableFlow()
                        } else {
                            onSetEnabled(false)
                        }
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = SheetWhite,
                        checkedTrackColor = CobaltAccent,
                        uncheckedThumbColor = SheetWhite,
                        uncheckedTrackColor = HairlineStone
                    ),
                    modifier = Modifier.testTag("always_ready_toggle")
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Live status pill
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = badgeBg,
                    border = BorderStroke(1.dp, badgeFg.copy(alpha = 0.25f))
                ) {
                    Text(
                        text = serverStatus.runState.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = badgeFg,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }

                if (serverStatus.isRunning && serverStatus.mdnsRegistered) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = CobaltSoft
                    ) {
                        Text(
                            text = "mDNS / AirPrint",
                            style = MaterialTheme.typography.labelSmall,
                            color = CobaltAccent,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                        )
                    }
                }
            }

            HorizontalDivider(
                color = HairlineStone,
                modifier = Modifier.padding(vertical = 12.dp)
            )

            ServerInfoRow(label = "Printer Name", value = serverStatus.advertisedName)
            ServerInfoRow(label = "Local IP", value = displayIp)

            if (serverStatus.isRunning && serverStatus.boundPort > 0) {
                val ippUrl = serverStatus.ippEndpointUrl ?: "ipp://$displayIp:${serverStatus.boundPort}/ipp/print"
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = WarmStone,
                    border = BorderStroke(1.dp, HairlineStone),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "MANUAL IPP ADDRESS",
                                style = MaterialTheme.typography.labelSmall,
                                color = GraphiteMuted
                            )
                            Text(
                                text = ippUrl,
                                style = MaterialTheme.typography.labelMedium,
                                color = InkBlack,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("IPP Printer URL", ippUrl))
                                onShowMessage("Copied $ippUrl")
                            },
                            modifier = Modifier.testTag("copy_ipp_url_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = "Copy IPP printer address",
                                tint = CobaltAccent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            if (!serverStatus.activeJobSummary.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Box(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = serverStatus.activeJobSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = CobaltAccent
                    )
                }
            }

            if (!serverStatus.lastError.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = serverStatus.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = CrimsonError
                )
            }
        }
    }
}

@Composable
private fun ServerInfoRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = GraphiteMuted,
            modifier = Modifier.width(96.dp)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = InkBlack,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

private fun shouldPromptBatteryOptimization(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return !pm.isIgnoringBatteryOptimizations(context.packageName)
}

@SuppressLint("BatteryLife")
private fun launchIgnoreBatteryOptimizations(context: Context) {
    runCatching {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }.onFailure {
        runCatching {
            val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
        }
    }
}
