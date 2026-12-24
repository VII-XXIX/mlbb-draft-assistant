package com.mlbb.draftassistant

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mlbb.draftassistant.ui.MainViewModel
import com.mlbb.draftassistant.ui.screens.DraftScreen
import com.mlbb.draftassistant.ui.screens.HeroPoolScreen
import com.mlbb.draftassistant.ui.screens.MetaScreen
import com.mlbb.draftassistant.ui.screens.SetupScreen
import com.mlbb.draftassistant.ui.theme.MlbbDraftTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MlbbDraftTheme {
                AppRoot()
            }
        }
    }
}

private enum class AppTab(val label: String) {
    DRAFT("Draft"),
    POOL("My Pool"),
    META("Meta"),
    SETUP("Overlay"),
}

@Composable
private fun AppRoot(vm: MainViewModel = viewModel()) {
    val ui by vm.ui.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    var tab by remember { mutableStateOf(AppTab.DRAFT) }

    // If user just enabled "Install unknown apps" and returned, continue launching installer
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                vm.resumePendingInstallIfAllowed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { t ->
                    val icon = when (t) {
                        AppTab.DRAFT -> Icons.Filled.SportsEsports
                        AppTab.POOL -> Icons.Filled.Star
                        AppTab.META -> Icons.Filled.Leaderboard
                        AppTab.SETUP -> Icons.Filled.Settings
                    }
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = { tab = t },
                        icon = { Icon(icon, contentDescription = t.label) },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            val upd = ui.update
            if (!upd.dismissed && upd.available != null) {
                Surface(
                    color = Color(0xFF1E3A5F),
                    tonalElevation = 4.dp,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val title = when {
                            upd.downloading -> "Downloading ${upd.available.tagName}… ${upd.downloadProgress}%"
                            upd.needsInstallPermission -> "Allow 'Install unknown apps' to finish ${upd.available.tagName}"
                            upd.downloadedApkPath != null -> "Verified ${upd.available.tagName} • Ready to install"
                            else -> "Update Available: ${upd.available.tagName}"
                        }
                        Text(title, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        if (upd.downloading) {
                            LinearProgressIndicator(
                                progress = { (upd.downloadProgress / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (upd.error.isNotEmpty()) {
                            Text(upd.error, color = Color(0xFFFCA5A5), fontSize = 12.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !upd.downloading,
                                onClick = { vm.downloadAndInstallUpdate() },
                            ) {
                                Text(if (upd.downloadedApkPath != null) "Install Now" else "Update Now")
                            }
                            TextButton(
                                enabled = !upd.downloading,
                                onClick = { vm.dismissUpdateBanner() },
                            ) {
                                Text("Later", color = Color(0xFFCBD5E1))
                            }
                        }
                    }
                }
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (ui.loading) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                } else {
                    when (tab) {
                        AppTab.DRAFT -> DraftScreen(ui, vm)
                        AppTab.POOL -> HeroPoolScreen(ui, vm)
                        AppTab.META -> MetaScreen(ui, vm)
                        AppTab.SETUP -> SetupScreen(ui, vm)
                    }
                }
            }
        }
    }
}
