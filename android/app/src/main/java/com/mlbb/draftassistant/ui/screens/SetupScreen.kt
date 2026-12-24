package com.mlbb.draftassistant.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.mlbb.draftassistant.overlay.DraftWatchService
import com.mlbb.draftassistant.overlay.WatcherBus
import com.mlbb.draftassistant.ui.MainUiState
import com.mlbb.draftassistant.ui.MainViewModel
import com.mlbb.draftassistant.ui.theme.AccentBlue
import com.mlbb.draftassistant.ui.theme.AccentGold
import com.mlbb.draftassistant.ui.theme.AccentGreen
import com.mlbb.draftassistant.ui.theme.AccentRed
import com.mlbb.draftassistant.ui.theme.TextMuted

@Composable
fun SetupScreen(ui: MainUiState, vm: MainViewModel) {
    val context = LocalContext.current
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    val watcher by WatcherBus.status.collectAsState()
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var notifGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        )
    }
    var urlDraft by remember(ui.prefs.syncManifestUrl) { mutableStateOf(ui.prefs.syncManifestUrl) }
    var roiStatus by remember { mutableStateOf("Using default 10-Ban / 6-Ban ROI profiles") }

    // Always refresh permission badges when returning from Settings / App Info
    androidx.compose.runtime.DisposableEffect(lifecycleOwner, context) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                overlayGranted = Settings.canDrawOverlays(context)
                notifGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val overlaySettingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        overlayGranted = Settings.canDrawOverlays(context)
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notifGranted = granted
    }

    val captureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = DraftWatchService.buildStartIntent(context, result.resultCode, result.data!!)
            ContextCompat.startForegroundService(context, svcIntent)
        }
    }

    val roiPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val text = runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            }.getOrDefault("")
            roiStatus = vm.importRoiJson(text).fold(
                onSuccess = { it },
                onFailure = { "Invalid ROI JSON: ${it.message}" },
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Auto Draft Overlay & Sync", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

        // 1. Live Draft Watcher control card
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1. Draft Watcher Service", fontWeight = FontWeight.SemiBold)
                Text(
                    text = if (watcher.running) "ACTIVE • ${watcher.lifecycleLabel}" else "STOPPED • Tap Start before opening Mobile Legends",
                    fontSize = 12.sp,
                    color = if (watcher.running) AccentGreen else TextMuted,
                    fontWeight = FontWeight.Medium,
                )
                if (watcher.running) {
                    Text(
                        "Frame: ${watcher.frameSize} (#${watcher.frameCount}) • Split: ${(watcher.blueRedSplit * 100).toInt()}% • " +
                            "Gate: ${(watcher.gateConfidence * 100).toInt()}% • ${watcher.lastLatencyMs} ms",
                        fontSize = 12.sp,
                        color = AccentBlue,
                    )
                    Text(
                        "Detected: ${watcher.detectedFormat} • Ally ${watcher.allyCount} / Enemy ${watcher.enemyCount} / Bans ${watcher.banCount}",
                        fontSize = 12.sp,
                        color = TextMuted,
                    )
                    if (watcher.uncertainCount > 0) {
                        Text("Uncertain slots: ${watcher.uncertainCount} (skin or animation in progress)", fontSize = 12.sp, color = AccentGold)
                    }
                }
                if (watcher.error.isNotEmpty()) {
                    Text("Error: ${watcher.error}", fontSize = 12.sp, color = AccentRed)
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!watcher.running) {
                        Button(
                            enabled = overlayGranted,
                            onClick = {
                                val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                runCatching { captureLauncher.launch(mpm.createScreenCaptureIntent()) }
                                    .onFailure {
                                        android.widget.Toast.makeText(
                                            context.applicationContext,
                                            "Screen capture unavailable: ${it.message}",
                                            android.widget.Toast.LENGTH_LONG,
                                        ).show()
                                    }
                            },
                        ) {
                            Text("Start Draft Watcher")
                        }
                    } else {
                        Button(
                            colors = ButtonDefaults.buttonColors(containerColor = AccentRed),
                            onClick = {
                                context.startService(DraftWatchService.buildStopIntent(context))
                            },
                        ) {
                            Text("Stop Watcher")
                        }
                    }
                    OutlinedButton(
                        enabled = overlayGranted && ui.report != null,
                        onClick = {
                            val report = ui.report ?: return@OutlinedButton
                            val appCtx = context.applicationContext
                            val testOverlay = com.mlbb.draftassistant.overlay.DraftOverlayView(
                                appCtx,
                                onStopRequested = {},
                                onOverlayError = { err ->
                                    android.widget.Toast.makeText(appCtx, err, android.widget.Toast.LENGTH_LONG).show()
                                },
                            )
                            testOverlay.renderTestPreview(report)
                            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ testOverlay.hide() }, 6000L)
                        },
                    ) {
                        Text("Test Overlay")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Low-Power Mode", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text("960px capture • 1.5s active / 3.0s idle polling (cooler thermals)", fontSize = 11.sp, color = TextMuted)
                    }
                    Switch(checked = ui.prefs.lowPowerMode, onCheckedChange = { vm.toggleLowPowerMode() })
                }

                Text(
                    "Android 14+ lets you pick \"Single App → Mobile Legends\" so only the game is captured. " +
                        "The floating card automatically appears during draft pick and disappears once the match loads.",
                    fontSize = 12.sp,
                    color = TextMuted,
                )
            }
        }

        // 2. Permissions card
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("2. Required Permissions", fontWeight = FontWeight.SemiBold)
                Text(
                    if (overlayGranted) "✓ Display over other apps: Granted" else "• Display over other apps: Missing",
                    fontSize = 12.sp,
                    color = if (overlayGranted) AccentGreen else AccentGold,
                )
                if (!overlayGranted) {
                    OutlinedButton(onClick = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}"),
                        )
                        overlaySettingsLauncher.launch(intent)
                    }) {
                        Text("Grant Overlay Permission")
                    }
                }
                Text(
                    if (notifGranted) "✓ Notification permission: Granted" else "• Notification permission: Recommended for Stop button & Patch Alerts",
                    fontSize = 12.sp,
                    color = if (notifGranted) AccentGreen else TextMuted,
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notifGranted) {
                    OutlinedButton(onClick = { notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }) {
                        Text("Allow Notifications")
                    }
                }
            }
        }

        // 3. Vision pack & ROI Calibration card
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("3. Vision Pack & ROI Calibration", fontWeight = FontWeight.SemiBold)
                Text(ui.visionVectorsInfo, fontSize = 12.sp, color = AccentBlue)
                Text(roiStatus, fontSize = 12.sp, color = TextMuted)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { roiPickerLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }) {
                        Text("Import ROI JSON")
                    }
                    OutlinedButton(onClick = { roiStatus = vm.resetRoiOverrides() }) {
                        Text("Reset Default")
                    }
                }
                Text(
                    "Passive screen capture only — no memory reading, injection, or auto-tapping. Generate custom phone ROI JSONs with scripts/calibrate_roi.py.",
                    fontSize = 12.sp,
                    color = TextMuted,
                )
            }
        }

        // 4. Daily sync URL card
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("4. Daily Patch & Vision Auto-Update", fontWeight = FontWeight.SemiBold)
                Text(ui.syncStatus.ifBlank { "Bundled offline snapshot active" }, fontSize = 12.sp, color = TextMuted)
                OutlinedTextField(
                    value = urlDraft,
                    onValueChange = { urlDraft = it },
                    label = { Text("Remote manifest.json URL") },
                    placeholder = { Text(".../releases/download/latest-data/manifest.json") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { vm.updateSyncUrl(urlDraft) }) { Text("Save URL") }
                    OutlinedButton(onClick = { vm.triggerSyncNow() }) { Text("Sync Now") }
                }
                Text(
                    "Automatically downloads new Patch stats AND updated hero vision embeddings via WorkManager, sending a notification when a new MLBB patch drops.",
                    fontSize = 11.sp,
                    color = TextMuted,
                )
            }
        }

        // 5. App Updates card
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("5. App Updates (Auto-Check on Open)", fontWeight = FontWeight.SemiBold)
                Text(
                    "Installed: v${com.mlbb.draftassistant.BuildConfig.VERSION_NAME} • ${ui.update.statusText}",
                    fontSize = 12.sp,
                    color = if (ui.update.available != null) AccentGold else AccentBlue,
                )
                if (ui.update.error.isNotEmpty()) {
                    Text(ui.update.error, fontSize = 12.sp, color = AccentRed)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !ui.update.checking && !ui.update.downloading,
                        onClick = { vm.checkForAppUpdate(manual = true) },
                    ) {
                        Text(if (ui.update.checking) "Checking…" else "Check for App Update")
                    }
                    if (ui.update.available != null) {
                        Button(
                            enabled = !ui.update.downloading,
                            onClick = { vm.downloadAndInstallUpdate() },
                        ) {
                            Text(if (ui.update.downloadedApkPath != null) "Install Now" else "Update Now")
                        }
                    }
                }
                Text(
                    "Every time you open the app, it automatically syncs daily hero/patch data and checks GitHub Releases for new verified APK builds.",
                    fontSize = 11.sp,
                    color = TextMuted,
                )
            }
        }

        Spacer(Modifier.height(12.dp))
    }
}
